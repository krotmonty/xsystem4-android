"""PC Google Drive save-sync helper for xsystem4-android (pure Python 3 stdlib).

Mirrors save data between a local System 4 ``SaveData`` folder and the shared
Google Drive (GoogleDriveFS) folder ``Dev/GameSaves/xsystem4/<GameKey>/``.

Contract (Wave 2, Option A):
    * Refuse any path containing ``_sync``, ``_tracker``, or ``_bugnet_relay``.
    * Atomic temp-file + ``os.replace`` writes, fsync, and restored ``mtime_ms``.
    * ``sync-manifest.json`` is the remote source of truth and is written LAST.
    * ``.sync-state.json`` is the local 3-way merge baseline.
    * Slot groups (``SaveX.asd`` + ``ScreenX.qnt`` + ``ScreenX.rsm``) are paired;
      partial GoogleDriveFS writes defer the entire unit with zero data loss.
"""

from __future__ import annotations

import argparse
import contextlib
import datetime
import hashlib
import json
import os
import re
import socket
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Sequence

DEFAULT_DRIVE_ROOT = Path(r"G:\Мой диск\Dev\GameSaves")
STATE_FILENAME = ".sync-state.json"
MANIFEST_FILENAME = "sync-manifest.json"
BACKUPS_DIRNAME = ".backups"
MANIFEST_VERSION = 1
MAX_PRE_BACKUPS = 30
MAX_CONFLICT_BACKUPS = 30
SYNC_LOCK_FILENAME = ".sync-lock"

FORBIDDEN_PATH_SEGMENTS = {"_sync", "_tracker", "_bugnet_relay"}
FORBIDDEN_GAME_KEYS = FORBIDDEN_PATH_SEGMENTS | {".backups"}

INCLUDED_EXTENSIONS = {".asd", ".qnt", ".sav", ".rsm", ".json"}
DEFAULT_EXCLUDED_FILENAMES = {
    "volume.sav",
    "drawsetting.cof",
    "config.asd",
    "sync-manifest.json",
    ".sync-state.json",
}

_UNSAFE_CHARS_RE = re.compile(r'[\s\\/:*?"<>|\x00-\x1f\x7f]')
_SLOT_GROUP_RE = re.compile(
    r"^(?:Save|Screen)([A-Za-z0-9_-]+)\.(?:asd|qnt|rsm)$", re.IGNORECASE
)
_DEVICE_SAFE_RE = re.compile(r"[^A-Za-z0-9_-]+")
_PREFERRED_MTIME_EXTENSIONS = {".asd", ".rsm"}


class SyncLockedError(OSError):
    """Raised when another sync process holds ``<local>/.sync-lock``."""


class _UnitDeferredError(Exception):
    """Internal signal to defer a whole unit without leaving torn files."""


@dataclass
class SyncReport:
    game_key: str
    pushed: list[str] = field(default_factory=list)
    pulled: list[str] = field(default_factory=list)
    conflicts: list[str] = field(default_factory=list)
    deferred: list[str] = field(default_factory=list)
    unchanged: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "game_key": self.game_key,
            "pushed": self.pushed,
            "pulled": self.pulled,
            "conflicts": self.conflicts,
            "deferred": self.deferred,
            "unchanged": self.unchanged,
        }


@dataclass
class FileEntry:
    size: int
    sha256: str
    mtime_ms: int
    group: str | None = None
    device: str | None = None

    def to_baseline_dict(self) -> dict[str, Any]:
        return {
            "sha256": self.sha256,
            "size": self.size,
            "mtime_ms": self.mtime_ms,
            "group": self.group,
        }

    def to_manifest_dict(self) -> dict[str, Any]:
        return {
            "size": self.size,
            "sha256": self.sha256,
            "mtime_ms": self.mtime_ms,
            "device": self.device,
            "group": self.group,
        }


# ---------------------------------------------------------------------------
# Path and filename safety
# ---------------------------------------------------------------------------


def validate_safe_dir(path: Path | str) -> Path:
    """Resolve ``path`` and refuse legacy/runtime-reserved directory segments."""
    raw = Path(path)
    for segment in raw.parts:
        if segment.lower() in FORBIDDEN_PATH_SEGMENTS:
            raise ValueError(f"Refusing forbidden path segment: {segment!r}")
    resolved = raw.resolve()
    for segment in resolved.parts:
        if segment.lower() in FORBIDDEN_PATH_SEGMENTS:
            raise ValueError(f"Refusing forbidden path segment: {segment!r}")
    return resolved


def sanitize_game_key(raw: str) -> str:
    """Normalize a game title into a single safe directory name."""
    if not isinstance(raw, str):
        raise ValueError("Game key must be a string")
    cleaned = _UNSAFE_CHARS_RE.sub("", raw.strip()).strip(".")
    if not cleaned or cleaned.lower() in FORBIDDEN_GAME_KEYS or ".." in cleaned:
        raise ValueError(f"Invalid or forbidden game key: {raw!r}")
    return cleaned


def validate_filename(name: str) -> str:
    """Strictly validate a single filename (no separators, ``..``, or dotfiles)."""
    if not isinstance(name, str) or not name:
        raise ValueError("Filename must be a non-empty string")
    if name.startswith(".") or "/" in name or "\\" in name or ".." in name:
        raise ValueError(f"Unsafe filename: {name!r}")
    if _UNSAFE_CHARS_RE.search(name) or name != name.strip():
        raise ValueError(f"Unsafe filename: {name!r}")
    return name


def detect_group(name: str) -> str | None:
    """Return the atomic slot group for a save-pair filename, else ``None``."""
    match = _SLOT_GROUP_RE.match(name)
    return "Save" + match.group(1) if match else None


def _glob_match(name_lower: str, pattern: str) -> bool:
    """Minimal case-insensitive ``*`` / ``?`` glob matcher (stdlib-only)."""
    parts = [re.escape(part) for part in pattern.lower().split("*")]
    regex = "^" + ".*".join(part.replace(r"\?", ".") for part in parts) + "$"
    return re.match(regex, name_lower) is not None


def is_eligible_filename(name: str, extra_excludes: Sequence[str] = ()) -> bool:
    try:
        validate_filename(name)
    except ValueError:
        return False
    low = name.lower()
    if low in DEFAULT_EXCLUDED_FILENAMES or low.endswith(".tmp") or low.startswith("."):
        return False
    if Path(name).suffix.lower() not in INCLUDED_EXTENSIONS:
        return False
    for pattern in extra_excludes:
        if _glob_match(low, str(pattern)):
            return False
    return True


# ---------------------------------------------------------------------------
# Atomic IO and hashing
# ---------------------------------------------------------------------------


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _file_entry(path: Path, group: str | None = None, device: str | None = None) -> FileEntry:
    data = path.read_bytes()
    st = path.stat()
    return FileEntry(
        size=len(data),
        sha256=_sha256_bytes(data),
        mtime_ms=int(round(st.st_mtime * 1000)),
        group=group if group is not None else detect_group(path.name),
        device=device,
    )


def _stage_temp_bytes(parent: Path, name: str, data: bytes) -> Path:
    """Write ``data`` to a sibling temp file, fsync it, and return its path."""
    parent = Path(parent)
    parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{name}.", suffix=".tmp", dir=str(parent)
    )
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise
    return tmp


def _replace_with_retry(tmp: Path, path: Path) -> None:
    last_error: PermissionError | None = None
    for attempt in range(6):
        try:
            os.replace(tmp, path)
            return
        except PermissionError as exc:
            last_error = exc
            time.sleep(0.05 * (attempt + 1))
    if last_error is not None:
        raise last_error


def atomic_write_bytes(path: Path, data: bytes, mtime_ms: int | None = None) -> None:
    """Write ``data`` via a sibling temp file, fsync, and atomic ``os.replace``."""
    path = Path(path)
    tmp = _stage_temp_bytes(path.parent, path.name, data)
    try:
        _replace_with_retry(tmp, path)
        if mtime_ms is not None:
            ts = mtime_ms / 1000.0
            os.utime(path, (ts, ts))
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise


def _stable_read_local(path: Path) -> tuple[bytes, os.stat_result] | None:
    """Read a local save only if two surrounding stats agree (retry once)."""
    for attempt in range(2):
        try:
            st1 = path.stat()
            data = path.read_bytes()
            st2 = path.stat()
        except OSError:
            return None
        if (
            st1.st_size == st2.st_size == len(data)
            and st1.st_mtime_ns == st2.st_mtime_ns
        ):
            return data, st2
        if attempt == 0:
            time.sleep(0.05)
    return None


@contextlib.contextmanager
def _acquire_sync_lock(local_dir: Path | str, lock_timeout_s: float = 2.0):
    """Acquire an inter-process lock on ``<local>/.sync-lock``."""
    raw = Path(local_dir)
    lock_path = raw if raw.name == SYNC_LOCK_FILENAME else raw / SYNC_LOCK_FILENAME
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(lock_path), os.O_CREAT | os.O_RDWR, 0o666)
    try:
        try:
            if os.fstat(fd).st_size == 0:
                os.write(fd, b"\0")
        except OSError:
            pass
        acquired = False
        deadline = time.monotonic() + max(0.0, float(lock_timeout_s))
        while True:
            try:
                if os.name == "nt":
                    import msvcrt

                    os.lseek(fd, 0, os.SEEK_SET)
                    msvcrt.locking(fd, msvcrt.LK_NBLCK, 1)
                else:
                    import fcntl

                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                acquired = True
                break
            except OSError as exc:
                if time.monotonic() >= deadline:
                    raise SyncLockedError(f"sync lock busy: {lock_path}") from exc
                time.sleep(0.05)
        try:
            yield lock_path
        finally:
            if acquired:
                try:
                    if os.name == "nt":
                        import msvcrt

                        os.lseek(fd, 0, os.SEEK_SET)
                        msvcrt.locking(fd, msvcrt.LK_UNLCK, 1)
                    else:
                        import fcntl

                        fcntl.flock(fd, fcntl.LOCK_UN)
                except OSError:
                    pass
    finally:
        os.close(fd)


def atomic_write_json(path: Path, obj: Any) -> None:
    payload = (json.dumps(obj, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    atomic_write_bytes(path, payload)


def _load_json_dict(path: Path) -> dict[str, Any] | None:
    """Return a dict, or ``None`` when the file is missing or unreadable/corrupt."""
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, ValueError):
        return None
    return doc if isinstance(doc, dict) else None


def _parse_entries(
    raw: Any, extra_excludes: Sequence[str] = ()
) -> dict[str, FileEntry]:
    if not isinstance(raw, dict):
        return {}
    entries: dict[str, FileEntry] = {}
    for name, meta in raw.items():
        if not is_eligible_filename(name, extra_excludes) or not isinstance(meta, dict):
            continue
        try:
            size = int(meta.get("size", 0))
            mtime_ms = int(meta.get("mtime_ms", 0))
            sha256 = str(meta["sha256"]).lower()
            if not re.fullmatch(r"[0-9a-f]{64}", sha256):
                continue
        except (KeyError, TypeError, ValueError):
            continue
        group = meta.get("group")
        if group is not None and not isinstance(group, str):
            group = None
        device = meta.get("device")
        if device is not None and not isinstance(device, str):
            device = None
        entries[name] = FileEntry(
            size=size,
            sha256=sha256,
            mtime_ms=mtime_ms,
            group=group if group is not None else detect_group(name),
            device=device,
        )
    return entries


def _utc_timestamp() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")


def _utc_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _sanitize_device_tag(raw: str | None, fallback: str = "remote") -> str:
    if not raw:
        return fallback
    cleaned = _DEVICE_SAFE_RE.sub("-", raw.strip()).strip("-")
    return cleaned or fallback


def _default_device_tag() -> str:
    return _sanitize_device_tag(
        os.environ.get("COMPUTERNAME") or socket.gethostname(), "pc"
    )


def _backup_bytes(backups_dir: Path, filename: str, data: bytes) -> None:
    atomic_write_bytes(backups_dir / filename, data)


def _prune_backups(backups_dir: Path, prefix: str, limit: int) -> None:
    if not backups_dir.is_dir():
        return
    try:
        matching = [
            p
            for p in backups_dir.iterdir()
            if p.is_file() and p.name.startswith(prefix)
        ]
    except OSError:
        return
    try:
        matching.sort(key=lambda p: (p.stat().st_mtime, p.name))
    except OSError:
        return
    excess = len(matching) - max(0, limit)
    if excess <= 0:
        return
    for stale in matching[:excess]:
        try:
            stale.unlink()
        except OSError:
            pass


def _prune_pre_backups(backups_dir: Path, limit: int = MAX_PRE_BACKUPS) -> None:
    _prune_backups(backups_dir, "pre-", limit)


def _prune_conflict_backups(
    backups_dir: Path, limit: int = MAX_CONFLICT_BACKUPS
) -> None:
    _prune_backups(backups_dir, "conflict-", limit)


def _unit_mtime(present: dict[str, FileEntry]) -> int:
    preferred = [
        meta.mtime_ms
        for name, meta in present.items()
        if Path(name).suffix.lower() in _PREFERRED_MTIME_EXTENSIONS
    ]
    if preferred:
        return max(preferred)
    return max((meta.mtime_ms for meta in present.values()), default=0)


def _unit_device(
    present: dict[str, FileEntry], fallback: str = "remote"
) -> str:
    preferred = [
        meta.device
        for name, meta in present.items()
        if Path(name).suffix.lower() in _PREFERRED_MTIME_EXTENSIONS and meta.device
    ]
    candidate = preferred[0] if preferred else next(
        (meta.device for meta in present.values() if meta.device), None
    )
    return _sanitize_device_tag(candidate, fallback)


# ---------------------------------------------------------------------------
# Core 3-way sync
# ---------------------------------------------------------------------------


def sync_game(
    game: str,
    local_dir: Path | str,
    drive_root: Path | str = DEFAULT_DRIVE_ROOT,
    device_id: str | None = None,
    extra_excludes: Sequence[str] = (),
    lock_timeout_s: float = 2.0,
    min_age_ms: int = 0,
) -> SyncReport:
    """Bi-directionally merge a game's save folder with the shared Drive copy."""
    local = validate_safe_dir(local_dir)
    remote_root = validate_safe_dir(drive_root)
    try:
        if local == remote_root or local.is_relative_to(remote_root) or remote_root.is_relative_to(local):
            raise ValueError(
                f"Refusing overlapping local ({local}) and drive_root ({remote_root}) directories"
            )
    except ValueError:
        raise
    game_key = sanitize_game_key(game)
    remote_game = remote_root / "xsystem4" / game_key
    validate_safe_dir(remote_game)

    local.mkdir(parents=True, exist_ok=True)
    remote_game.mkdir(parents=True, exist_ok=True)

    with _acquire_sync_lock(local, lock_timeout_s=lock_timeout_s):
        return _sync_game_locked(
            game_key=game_key,
            local=local,
            remote_game=remote_game,
            device_id=device_id,
            extra_excludes=extra_excludes,
            min_age_ms=min_age_ms,
        )


def _sync_game_locked(
    *,
    game_key: str,
    local: Path,
    remote_game: Path,
    device_id: str | None,
    extra_excludes: Sequence[str],
    min_age_ms: int,
) -> SyncReport:
    excludes = tuple(extra_excludes or ())
    device_tag = _sanitize_device_tag(device_id, _default_device_tag())
    report = SyncReport(game_key=game_key)

    base_doc = _load_json_dict(local / STATE_FILENAME)
    base_files = _parse_entries(base_doc.get("files") if base_doc else None, excludes)

    manifest_path = remote_game / MANIFEST_FILENAME
    manifest_exists = manifest_path.is_file()
    manifest_doc = _load_json_dict(manifest_path)
    manifest_dirty = not manifest_exists
    if manifest_doc is not None and manifest_doc.get("version") == MANIFEST_VERSION:
        remote_manifest = _parse_entries(manifest_doc.get("files"), excludes)
    elif manifest_exists:
        # Never promote potentially partial on-disk files when manifest is unreadable/corrupt;
        # defer cleanly so valid local saves cannot be overwritten by a partial Drive blob.
        report.deferred.append(MANIFEST_FILENAME)
        return report
    else:
        manifest_dirty = True
        remote_manifest = {}

    local_files: dict[str, FileEntry] = {}
    local_bytes: dict[str, bytes] = {}
    local_stats: dict[str, tuple[int, int]] = {}
    unstable_local: set[str] = set()
    recent_local: set[str] = set()
    for child in sorted(local.iterdir(), key=lambda p: p.name):
        if not (child.is_file() and is_eligible_filename(child.name, excludes)):
            continue
        stable = _stable_read_local(child)
        if stable is None:
            unstable_local.add(child.name)
            continue
        data, st = stable
        mtime_ms = int(round(st.st_mtime * 1000))
        local_files[child.name] = FileEntry(
            size=len(data),
            sha256=_sha256_bytes(data),
            mtime_ms=mtime_ms,
            group=detect_group(child.name),
        )
        local_bytes[child.name] = data
        local_stats[child.name] = (st.st_size, st.st_mtime_ns)
        if min_age_ms > 0:
            age_ns = time.time_ns() - st.st_mtime_ns
            if age_ns < int(min_age_ms) * 1_000_000:
                recent_local.add(child.name)

    all_names = sorted(set(local_files) | set(remote_manifest) | unstable_local)
    units: dict[str, list[str]] = {}
    for name in all_names:
        group = detect_group(name)
        key = f"group:{group.lower()}" if group else f"file:{name.lower()}"
        units.setdefault(key, []).append(name)

    by_lower: dict[str, list[str]] = {}
    for name in all_names:
        by_lower.setdefault(name.lower(), []).append(name)
    colliding_names: set[str] = {
        name for same in by_lower.values() if len(same) > 1 for name in same
    }

    local_backups = local / BACKUPS_DIRNAME
    remote_backups = remote_game / BACKUPS_DIRNAME

    def push_unit(names: Sequence[str], backup_existing: bool) -> None:
        ts = _utc_timestamp()
        for name in names:
            lp = local_files.get(name)
            if lp is None:
                continue
            data = local_bytes.get(name)
            if data is None:
                raise _UnitDeferredError(f"missing snapshotted local bytes for {name}")
            dst = remote_game / name
            if backup_existing and dst.is_file():
                try:
                    old = dst.read_bytes()
                except OSError:
                    old = b""
                if old != data:
                    _backup_bytes(remote_backups, f"pre-{ts}-{name}", old)
            atomic_write_bytes(dst, data, mtime_ms=lp.mtime_ms)
            updated = FileEntry(
                size=len(data),
                sha256=_sha256_bytes(data),
                mtime_ms=lp.mtime_ms,
                group=lp.group,
                device=device_tag,
            )
            remote_manifest[name] = updated
            base_files[name] = updated
            report.pushed.append(name)

    def pull_unit(
        names: Sequence[str],
        backup_existing: bool,
        verified_remote: dict[str, bytes],
        unit_names: Sequence[str] | None = None,
    ) -> None:
        ts = _utc_timestamp()
        check_names = sorted(set(unit_names) if unit_names is not None else set(names))
        # a) Re-stat snapshot: never overwrite a locally edited/active save.
        for name in check_names:
            target = local / name
            try:
                st = target.stat()
            except OSError:
                st = None
            snap = local_stats.get(name)
            if snap is None:
                if st is not None:
                    raise _UnitDeferredError(f"{name} appeared locally since scan")
            else:
                if (
                    st is None
                    or not target.is_file()
                    or (st.st_size, st.st_mtime_ns) != snap
                ):
                    raise _UnitDeferredError(f"{name} changed locally since scan")
        # b) Capture original bytes + mtime and write pre-* backups.
        staged_payloads: list[tuple[str, FileEntry]] = []
        originals: dict[str, tuple[bytes, int] | None] = {}
        for name in names:
            rm = remote_manifest.get(name)
            if rm is None:
                continue
            data = verified_remote.get(name)
            if data is None:
                raise _UnitDeferredError(f"missing verified remote bytes for {name}")
            dst = local / name
            if dst.is_file():
                try:
                    old_bytes = dst.read_bytes()
                    st_old = dst.stat()
                except OSError as exc:
                    raise _UnitDeferredError(f"cannot read local {name}") from exc
                old_mtime_ms = int(round(st_old.st_mtime * 1000))
                originals[name] = (old_bytes, old_mtime_ms)
                if backup_existing and old_bytes != data:
                    _backup_bytes(local_backups, f"pre-{ts}-{name}", old_bytes)
            else:
                originals[name] = None
            staged_payloads.append((name, rm))
        # c) Stage EVERY file before replacing ANY target, then d) commit.
        staged: list[tuple[str, Path, FileEntry]] = []
        replaced: list[str] = []
        try:
            for name, rm in staged_payloads:
                tmp = _stage_temp_bytes(local, name, verified_remote[name])
                staged.append((name, tmp, rm))
            try:
                for name, tmp, rm in staged:
                    dst = local / name
                    _replace_with_retry(tmp, dst)
                    replaced.append(name)
                    ts_sec = rm.mtime_ms / 1000.0
                    os.utime(dst, (ts_sec, ts_sec))
            except BaseException as exc:
                rollback_errors: list[OSError] = []
                for name in reversed(replaced):
                    dst = local / name
                    orig = originals.get(name)
                    try:
                        if orig is None:
                            try:
                                dst.unlink()
                            except FileNotFoundError:
                                pass
                        else:
                            atomic_write_bytes(dst, orig[0], mtime_ms=orig[1])
                    except OSError as rb_exc:
                        rollback_errors.append(rb_exc)
                if rollback_errors:
                    raise OSError(
                        f"pull rollback failed for unit ({len(rollback_errors)} error(s)): {rollback_errors[0]}"
                    ) from exc
                if isinstance(
                    exc, (_UnitDeferredError, KeyboardInterrupt, SystemExit)
                ):
                    raise
                raise _UnitDeferredError(f"pull failed for unit: {exc}") from exc
        except BaseException as exc:
            if isinstance(exc, (_UnitDeferredError, KeyboardInterrupt, SystemExit)):
                raise
            raise _UnitDeferredError(f"staging failed for unit: {exc}") from exc
        finally:
            for _, tmp, _ in staged:
                try:
                    tmp.unlink()
                except OSError:
                    pass
        # Success: only now record pulled entries and baseline updates.
        for name, _tmp, rm in staged:
            base_files[name] = FileEntry(
                size=rm.size,
                sha256=rm.sha256,
                mtime_ms=rm.mtime_ms,
                group=rm.group,
                device=rm.device,
            )
            report.pulled.append(name)

    def refresh_baseline(names: Sequence[str]) -> None:
        for name in names:
            local_meta = local_files.get(name)
            if local_meta is not None:
                base_files[name] = FileEntry(
                    size=local_meta.size,
                    sha256=local_meta.sha256,
                    mtime_ms=local_meta.mtime_ms,
                    group=local_meta.group,
                    device=base_files[name].device if name in base_files else None,
                )

    for unit_key in sorted(units):
        names = sorted(units[unit_key])
        if any(name in colliding_names for name in names):
            report.deferred.extend(names)
            continue
        if any(name in unstable_local for name in names):
            report.deferred.extend(names)
            continue
        if any(name in recent_local for name in names):
            report.deferred.extend(names)
            continue
        local_present = {n: local_files[n] for n in names if n in local_files}
        remote_present = {n: remote_manifest[n] for n in names if n in remote_manifest}

        missing_remote_names = sorted(
            n
            for n in local_present
            if n in base_files
            and local_present[n].sha256 == base_files[n].sha256
            and n not in remote_manifest
        )
        local_changed = bool(missing_remote_names) or any(
            n in local_present
            and (n not in base_files or local_present[n].sha256 != base_files[n].sha256)
            for n in names
        )
        remote_changed = any(
            n in remote_present
            and (n not in base_files or remote_present[n].sha256 != base_files[n].sha256)
            for n in names
        )

        # Identical content on both sides (even if baseline was missing an entry).
        both_names = set(local_present) | set(remote_present)
        if all(
            n in local_present
            and n in remote_present
            and local_present[n].sha256 == remote_present[n].sha256
            for n in both_names
        ):
            refresh_baseline(sorted(both_names))
            report.unchanged.extend(names)
            continue

        # Partial-write guard: read each remote file ONCE, verify size/hash,
        # and defer the WHOLE unit if any remote file is incomplete.
        verified_remote: dict[str, bytes] = {}
        if remote_changed:
            partial = False
            for name, rm in remote_present.items():
                remote_file = remote_game / name
                try:
                    if not remote_file.is_file():
                        partial = True
                        break
                    data = remote_file.read_bytes()
                    if len(data) != rm.size or _sha256_bytes(data) != rm.sha256:
                        partial = True
                        break
                    verified_remote[name] = data
                except OSError:
                    partial = True
                    break
            if partial:
                report.deferred.extend(sorted(remote_present))
                continue

        try:
            if local_changed and not remote_changed:
                push_unit(sorted(local_present), backup_existing=True)
                manifest_dirty = True
            elif remote_changed and not local_changed:
                pull_unit(
                    sorted(remote_present),
                    backup_existing=True,
                    verified_remote=verified_remote,
                    unit_names=names,
                )
            elif local_changed and remote_changed:
                local_mtime = _unit_mtime(local_present)
                remote_mtime = _unit_mtime(remote_present)
                ts = _utc_timestamp()
                unit_label = ", ".join(sorted(both_names))
                if local_mtime >= remote_mtime:
                    remote_dev = _unit_device(remote_present, fallback="remote")
                    for name in sorted(remote_present):
                        loser_bytes = verified_remote.get(name)
                        if loser_bytes is None:
                            raise _UnitDeferredError(
                                f"missing verified remote bytes for {name}"
                            )
                        bak_name = f"conflict-{ts}-{remote_dev}-{name}"
                        _backup_bytes(local_backups, bak_name, loser_bytes)
                        _backup_bytes(remote_backups, bak_name, loser_bytes)
                    push_unit(sorted(local_present), backup_existing=False)
                    manifest_dirty = True
                    report.conflicts.append(
                        f"{unit_label}: local won ({device_tag}), remote backed up"
                    )
                else:
                    local_dev = _sanitize_device_tag(device_tag, fallback="pc")
                    for name in sorted(local_present):
                        loser_bytes = local_bytes.get(name)
                        if loser_bytes is None:
                            raise _UnitDeferredError(
                                f"missing snapshotted local bytes for {name}"
                            )
                        bak_name = f"conflict-{ts}-{local_dev}-{name}"
                        _backup_bytes(local_backups, bak_name, loser_bytes)
                        _backup_bytes(remote_backups, bak_name, loser_bytes)
                    pull_unit(
                        sorted(remote_present),
                        backup_existing=False,
                        verified_remote=verified_remote,
                        unit_names=names,
                    )
                    if missing_remote_names:
                        push_unit(missing_remote_names, backup_existing=False)
                        manifest_dirty = True
                    report.conflicts.append(
                        f"{unit_label}: remote won ({_unit_device(remote_present)}), local backed up"
                    )
            else:
                report.unchanged.extend(names)
        except _UnitDeferredError:
            report.deferred.extend(names)
            continue

    # Remote manifest LAST: only after every remote payload & backup is durable,
    # and merge against the latest on-disk manifest so concurrent pushes from another
    # device for unrelated slots are never dropped.
    if manifest_dirty:
        pushed_set = set(report.pushed)
        latest_doc = _load_json_dict(manifest_path)
        merged_files: dict[str, FileEntry] = {}
        if latest_doc is not None and latest_doc.get("version") == MANIFEST_VERSION:
            merged_files.update(_parse_entries(latest_doc.get("files"), excludes))
        for name, entry in remote_manifest.items():
            if name in pushed_set:
                merged_files[name] = entry
            elif name not in merged_files:
                merged_files[name] = entry
        for name in pushed_set:
            entry = remote_manifest.get(name)
            if entry is not None:
                merged_files[name] = entry
        manifest_doc_out = {
            "version": MANIFEST_VERSION,
            "game": game_key,
            "updated_at": _utc_iso(),
            "files": {
                name: merged_files[name].to_manifest_dict()
                for name in sorted(merged_files)
            },
        }
        atomic_write_json(manifest_path, manifest_doc_out)

    state_doc_out = {
        "version": MANIFEST_VERSION,
        "files": {
            name: base_files[name].to_baseline_dict() for name in sorted(base_files)
        },
    }
    state_path = local / STATE_FILENAME
    if base_doc != state_doc_out or not state_path.is_file():
        atomic_write_json(state_path, state_doc_out)

    _prune_pre_backups(local_backups)
    _prune_pre_backups(remote_backups)
    _prune_conflict_backups(local_backups)
    _prune_conflict_backups(remote_backups)
    return report


# ---------------------------------------------------------------------------
# Status and CLI
# ---------------------------------------------------------------------------


def _status(game: str, local_dir: Path | str, drive_root: Path | str) -> dict[str, Any]:
    local = validate_safe_dir(local_dir)
    remote_root = validate_safe_dir(drive_root)
    try:
        if local == remote_root or local.is_relative_to(remote_root) or remote_root.is_relative_to(local):
            raise ValueError(
                f"Refusing overlapping local ({local}) and drive_root ({remote_root}) directories"
            )
    except ValueError:
        raise
    game_key = sanitize_game_key(game)
    remote_game = remote_root / "xsystem4" / game_key
    validate_safe_dir(remote_game)

    state_doc = _load_json_dict(local / STATE_FILENAME)
    manifest_doc = _load_json_dict(remote_game / MANIFEST_FILENAME)
    local_files = (
        sorted(
            p.name
            for p in local.iterdir()
            if p.is_file() and is_eligible_filename(p.name)
        )
        if local.is_dir()
        else []
    )
    baseline_files = (state_doc or {}).get("files")
    manifest_files = (manifest_doc or {}).get("files")
    return {
        "game_key": game_key,
        "local_dir": str(local),
        "remote_dir": str(remote_game),
        "local_files": local_files,
        "baseline_files": sorted(baseline_files) if isinstance(baseline_files, dict) else [],
        "manifest_files": sorted(manifest_files) if isinstance(manifest_files, dict) else [],
        "manifest_present": manifest_doc is not None,
        "updated_at": (manifest_doc or {}).get("updated_at"),
    }


def _configure_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, OSError, ValueError):
            pass


def _add_common_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--game", required=True, help="Game name (e.g. Rance6)")
    parser.add_argument("--local", required=True, help="Local SaveData directory")
    parser.add_argument(
        "--drive-root", default=str(DEFAULT_DRIVE_ROOT), help="GameSaves root directory"
    )


def _add_exclude_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--exclude",
        action="append",
        default=[],
        help="Extra filename (or glob) to exclude; repeatable",
    )


def main(argv: list[str] | None = None) -> int:
    _configure_stdio()
    parser = argparse.ArgumentParser(
        prog="sync-saves.py",
        description="Bidirectional save-sync between PC and Google Drive (xsystem4-android)",
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    sync_parser = subparsers.add_parser("sync", help="Run one 3-way merge cycle")
    _add_common_args(sync_parser)
    sync_parser.add_argument("--device", default=None, help="Device identifier")
    _add_exclude_args(sync_parser)

    watch_parser = subparsers.add_parser("watch", help="Repeatedly merge while playing")
    _add_common_args(watch_parser)
    watch_parser.add_argument("--device", default=None, help="Device identifier")
    watch_parser.add_argument("--interval", type=float, default=5.0, help="Seconds between cycles")
    watch_parser.add_argument(
        "--max-cycles", type=int, default=None, help="Stop after N cycles"
    )
    _add_exclude_args(watch_parser)

    status_parser = subparsers.add_parser("status", help="Print concise sync status")
    _add_common_args(status_parser)

    args = parser.parse_args(argv)
    try:
        if args.command == "sync":
            report = sync_game(
                game=args.game,
                local_dir=args.local,
                drive_root=args.drive_root,
                device_id=args.device,
                extra_excludes=args.exclude,
            )
            print(json.dumps(report.to_dict(), ensure_ascii=False, indent=2))
            return 0

        if args.command == "watch":
            cycles = 0
            max_cycles = args.max_cycles
            try:
                while max_cycles is None or cycles < max_cycles:
                    try:
                        report = sync_game(
                            game=args.game,
                            local_dir=args.local,
                            drive_root=args.drive_root,
                            device_id=args.device,
                            extra_excludes=args.exclude,
                            min_age_ms=500,
                        )
                        print(json.dumps(report.to_dict(), ensure_ascii=False))
                    except SyncLockedError as exc:
                        print(
                            f"sync-saves (watch lock busy, skipping cycle): {exc}",
                            file=sys.stderr,
                        )
                    except OSError as exc:
                        print(f"sync-saves (watch transient error): {exc}", file=sys.stderr)
                    cycles += 1
                    if max_cycles is not None and cycles >= max_cycles:
                        break
                    time.sleep(max(0.0, args.interval))
            except KeyboardInterrupt:
                return 0
            return 0

        if args.command == "status":
            print(
                json.dumps(
                    _status(args.game, args.local, args.drive_root),
                    ensure_ascii=False,
                    indent=2,
                )
            )
            return 0
    except ValueError as exc:
        print(f"sync-saves: {exc}", file=sys.stderr)
        return 2
    except SyncLockedError as exc:
        print(f"sync-saves (locked): {exc}", file=sys.stderr)
        return 3
    except OSError as exc:
        print(f"sync-saves (I/O error, drive offline?): {exc}", file=sys.stderr)
        return 3
    return 1


if __name__ == "__main__":
    raise SystemExit(main())

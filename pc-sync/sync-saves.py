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


def atomic_write_bytes(path: Path, data: bytes, mtime_ms: int | None = None) -> None:
    """Write ``data`` via a sibling temp file, fsync, and atomic ``os.replace``."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent)
    )
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        last_error: PermissionError | None = None
        for attempt in range(6):
            try:
                os.replace(tmp, path)
                last_error = None
                break
            except PermissionError as exc:
                last_error = exc
                time.sleep(0.05 * (attempt + 1))
        if last_error is not None:
            raise last_error
        if mtime_ms is not None:
            ts = mtime_ms / 1000.0
            os.utime(path, (ts, ts))
    except BaseException:
        try:
            tmp.unlink()
        except OSError:
            pass
        raise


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


def _prune_pre_backups(backups_dir: Path, limit: int = MAX_PRE_BACKUPS) -> None:
    if not backups_dir.is_dir():
        return
    try:
        pre_files = [
            p
            for p in backups_dir.iterdir()
            if p.is_file() and p.name.startswith("pre-")
        ]
    except OSError:
        return
    pre_files.sort(key=lambda p: (p.stat().st_mtime, p.name))
    for stale in pre_files[:-limit]:
        try:
            stale.unlink()
        except OSError:
            pass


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
    for child in sorted(local.iterdir(), key=lambda p: p.name):
        if child.is_file() and is_eligible_filename(child.name, excludes):
            local_files[child.name] = _file_entry(child)

    units: dict[str, list[str]] = {}
    for name in sorted(set(local_files) | set(remote_manifest)):
        group = detect_group(name)
        key = f"group:{group}" if group else f"file:{name}"
        units.setdefault(key, []).append(name)

    local_backups = local / BACKUPS_DIRNAME
    remote_backups = remote_game / BACKUPS_DIRNAME

    def push_unit(names: Sequence[str], backup_existing: bool) -> None:
        ts = _utc_timestamp()
        for name in names:
            lp = local_files.get(name)
            if lp is None:
                continue
            src = local / name
            dst = remote_game / name
            data = src.read_bytes()
            if backup_existing and dst.is_file():
                try:
                    old = dst.read_bytes()
                except OSError:
                    old = b""
                if old != data:
                    _backup_bytes(remote_backups, f"pre-{ts}-{name}", old)
            atomic_write_bytes(dst, data, mtime_ms=lp.mtime_ms)
            updated = FileEntry(
                size=lp.size,
                sha256=lp.sha256,
                mtime_ms=lp.mtime_ms,
                group=lp.group,
                device=device_tag,
            )
            remote_manifest[name] = updated
            base_files[name] = updated
            report.pushed.append(name)

    def pull_unit(names: Sequence[str], backup_existing: bool) -> None:
        ts = _utc_timestamp()
        for name in names:
            rm = remote_manifest.get(name)
            if rm is None:
                continue
            src = remote_game / name
            dst = local / name
            data = src.read_bytes()
            if backup_existing and dst.is_file():
                try:
                    old = dst.read_bytes()
                except OSError:
                    old = b""
                if old != data:
                    _backup_bytes(local_backups, f"pre-{ts}-{name}", old)
            atomic_write_bytes(dst, data, mtime_ms=rm.mtime_ms)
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
        local_present = {n: local_files[n] for n in names if n in local_files}
        remote_present = {n: remote_manifest[n] for n in names if n in remote_manifest}

        local_changed = any(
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

        # Partial-write guard: defer the WHOLE unit if any remote file is incomplete.
        if remote_changed:
            partial = False
            for name, rm in remote_present.items():
                remote_file = remote_game / name
                try:
                    if not remote_file.is_file():
                        partial = True
                        break
                    actual = _file_entry(remote_file, group=rm.group, device=rm.device)
                    if actual.size != rm.size or actual.sha256 != rm.sha256:
                        partial = True
                        break
                except OSError:
                    partial = True
                    break
            if partial:
                report.deferred.extend(sorted(remote_present))
                continue

        if local_changed and not remote_changed:
            push_unit(sorted(local_present), backup_existing=True)
            manifest_dirty = True
        elif remote_changed and not local_changed:
            pull_unit(sorted(remote_present), backup_existing=True)
        elif local_changed and remote_changed:
            local_mtime = _unit_mtime(local_present)
            remote_mtime = _unit_mtime(remote_present)
            ts = _utc_timestamp()
            unit_label = ", ".join(sorted(both_names))
            if local_mtime >= remote_mtime:
                remote_dev = _unit_device(remote_present, fallback="remote")
                for name in sorted(remote_present):
                    try:
                        loser_bytes = (remote_game / name).read_bytes()
                    except OSError:
                        continue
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
                    try:
                        loser_bytes = (local / name).read_bytes()
                    except OSError:
                        continue
                    bak_name = f"conflict-{ts}-{local_dev}-{name}"
                    _backup_bytes(local_backups, bak_name, loser_bytes)
                    _backup_bytes(remote_backups, bak_name, loser_bytes)
                pull_unit(sorted(remote_present), backup_existing=False)
                report.conflicts.append(
                    f"{unit_label}: remote won ({_unit_device(remote_present)}), local backed up"
                )
        else:
            report.unchanged.extend(names)

    # Remote manifest LAST: only after every remote payload & backup is durable,
    # and merge against the latest on-disk manifest so concurrent pushes from another
    # device for unrelated slots are never dropped.
    if manifest_dirty:
        pushed_set = set(report.pushed)
        latest_doc = _load_json_dict(manifest_path)
        merged_files: dict[str, FileEntry] = {}
        if latest_doc is not None and latest_doc.get("version") == MANIFEST_VERSION:
            merged_files.update(_parse_entries(latest_doc.get("files"), ()))
        for name, entry in remote_manifest.items():
            if name in pushed_set or name not in merged_files:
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
                        )
                        print(json.dumps(report.to_dict(), ensure_ascii=False))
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
    except OSError as exc:
        print(f"sync-saves (I/O error, drive offline?): {exc}", file=sys.stderr)
        return 3
    return 1


if __name__ == "__main__":
    raise SystemExit(main())

"""Unit tests for PC Google Drive save-sync helper (`sync-saves.py`)."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import sys
from pathlib import Path
from typing import Any

import pytest

SCRIPT_PATH = Path(__file__).resolve().parent / "sync-saves.py"


def _load_sync_module():
    if not SCRIPT_PATH.is_file():
        raise FileNotFoundError(f"sync-saves.py not found at {SCRIPT_PATH}")
    spec = importlib.util.spec_from_file_location("sync_saves", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules["sync_saves"] = mod
    spec.loader.exec_module(mod)
    return mod


def _write_file(path: Path, data: bytes, mtime_ms: int) -> dict[str, Any]:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    ts = mtime_ms / 1000.0
    os.utime(path, (ts, ts))
    return {
        "size": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
        "mtime_ms": mtime_ms,
    }


def _read_manifest(remote_game_dir: Path) -> dict[str, Any]:
    return json.loads((remote_game_dir / "sync-manifest.json").read_text(encoding="utf-8"))


def _write_remote_manifest(
    remote_game_dir: Path,
    game: str,
    files: dict[str, dict[str, Any]],
) -> None:
    remote_game_dir.mkdir(parents=True, exist_ok=True)
    doc = {
        "version": 1,
        "game": game,
        "updated_at": "2026-12-29T18:00:00Z",
        "files": files,
    }
    (remote_game_dir / "sync-manifest.json").write_text(
        json.dumps(doc, indent=2) + "\n", encoding="utf-8"
    )


def test_path_refusal_guard_blocks_sync_tracker_and_bugnet_relay(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "Rance6" / "SaveData"
    local_dir.mkdir(parents=True)

    forbidden_remotes = [
        tmp_path / "_sync" / "xsystem4-android",
        tmp_path / "projects" / "_SYNC" / "GameSaves",
        tmp_path / "_tracker" / "GameSaves",
        tmp_path / "Dev" / "_bugnet_relay" / "GameSaves",
    ]
    for bad_root in forbidden_remotes:
        with pytest.raises(ValueError):
            mod.sync_game(
                game="Rance6",
                local_dir=local_dir,
                drive_root=bad_root,
                device_id="pc-win11",
            )

    with pytest.raises(ValueError):
        mod.sync_game(
            game="Rance6",
            local_dir=tmp_path / "_sync" / "SaveData",
            drive_root=tmp_path / "Dev" / "GameSaves",
            device_id="pc-win11",
        )

    for bad_game in ("", "..", "../_sync", "_sync", "_tracker", "_bugnet_relay"):
        with pytest.raises(ValueError):
            mod.sanitize_game_key(bad_game)


def test_sanitize_game_key_normalizes_rance6_and_sengoku_rance() -> None:
    mod = _load_sync_module()
    assert mod.sanitize_game_key("Rance6") == "Rance6"
    assert mod.sanitize_game_key("Sengoku Rance") == "SengokuRance"
    assert mod.sanitize_game_key("SengokuRance") == "SengokuRance"
    assert mod.sanitize_game_key("  Rance 6: Zeth  ") == "Rance6Zeth"


def test_exclusions_skip_device_prefs_and_include_msgskip_and_rsm(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"

    _write_file(local_dir / "Volume.sav", b"vol-pc", 1_700_000_000_000)
    _write_file(local_dir / "DrawSetting.cof", b"draw-pc", 1_700_000_000_000)
    _write_file(local_dir / "Config.asd", b"cfg-pc", 1_700_000_000_000)
    _write_file(local_dir / "scratch.tmp", b"tmp-data", 1_700_000_000_000)
    _write_file(local_dir / ".hidden.asd", b"hidden", 1_700_000_000_000)

    _write_file(local_dir / "MsgSkip.asd", b"skip-data", 1_700_000_001_000)
    _write_file(local_dir / "MsgSkipFlag.sav", b"skip-flag", 1_700_000_001_000)
    _write_file(local_dir / "Progress.asd", b"progress", 1_700_000_001_000)
    _write_file(local_dir / "SaveA.asd", b"save-a", 1_700_000_002_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a", 1_700_000_002_000)
    _write_file(local_dir / "Quick.rsm", b"resume-rsm", 1_700_000_003_000)

    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    remote_game = drive_root / "xsystem4" / "Rance6"
    manifest = _read_manifest(remote_game)
    assert set(manifest["files"].keys()) == {
        "MsgSkip.asd",
        "MsgSkipFlag.sav",
        "Progress.asd",
        "SaveA.asd",
        "ScreenA.qnt",
        "Quick.rsm",
    }
    for excluded in ("Volume.sav", "DrawSetting.cof", "Config.asd", "scratch.tmp", ".hidden.asd"):
        assert not (remote_game / excluded).exists()
        assert excluded not in manifest["files"]

    assert manifest["files"]["SaveA.asd"]["group"] == "SaveA"
    assert manifest["files"]["ScreenA.qnt"]["group"] == "SaveA"
    assert manifest["files"]["MsgSkip.asd"]["group"] is None
    assert len(report.pushed) == 6
    assert report.conflicts == []


def test_distinct_slot_edits_merge_cleanly_zero_conflict(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    # Initial sync establishes baseline for Slot A + Progress
    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_010_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_010_000)
    _write_file(local_dir / "Progress.asd", b"prog-v1", 1_700_000_010_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # Phone updates Slot A on remote
    manifest = _read_manifest(remote_game)
    meta_a = _write_file(remote_game / "SaveA.asd", b"save-a-phone-v2", 1_700_000_050_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"screen-a-phone-v2", 1_700_000_050_000)
    manifest["files"]["SaveA.asd"] = {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"}
    manifest["files"]["ScreenA.qnt"] = {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"}
    _write_remote_manifest(remote_game, "Rance6", manifest["files"])

    # PC creates Slot B locally
    _write_file(local_dir / "SaveB.asd", b"save-b-pc-v1", 1_700_000_060_000)
    _write_file(local_dir / "ScreenB.qnt", b"screen-b-pc-v1", 1_700_000_060_000)

    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    assert report.conflicts == []
    assert set(report.pulled) == {"SaveA.asd", "ScreenA.qnt"}
    assert set(report.pushed) == {"SaveB.asd", "ScreenB.qnt"}

    assert (local_dir / "SaveA.asd").read_bytes() == b"save-a-phone-v2"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"screen-a-phone-v2"
    assert abs((local_dir / "SaveA.asd").stat().st_mtime - 1_700_000_050.0) < 1.0
    assert (remote_game / "SaveB.asd").read_bytes() == b"save-b-pc-v1"
    assert (remote_game / "ScreenB.qnt").read_bytes() == b"screen-b-pc-v1"

    updated_manifest = _read_manifest(remote_game)
    assert set(updated_manifest["files"].keys()) == {
        "SaveA.asd",
        "ScreenA.qnt",
        "SaveB.asd",
        "ScreenB.qnt",
        "Progress.asd",
    }


def test_solo_screen_and_solo_save_slot_sync_and_preserve_mtime(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    meta_e = _write_file(remote_game / "ScreenE.qnt", b"orphan-screen-e", 1_700_000_123_000)
    meta_k = _write_file(remote_game / "SaveK.asd", b"solo-save-k", 1_700_000_456_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "ScreenE.qnt": {**meta_e, "device": "poco-f8-ultra", "group": "SaveE"},
            "SaveK.asd": {**meta_k, "device": "poco-f8-ultra", "group": "SaveK"},
        },
    )

    local_dir.mkdir(parents=True)
    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    assert set(report.pulled) == {"ScreenE.qnt", "SaveK.asd"}
    assert (local_dir / "ScreenE.qnt").read_bytes() == b"orphan-screen-e"
    assert (local_dir / "SaveK.asd").read_bytes() == b"solo-save-k"
    assert abs((local_dir / "ScreenE.qnt").stat().st_mtime - 1_700_000_123.0) < 1.0
    assert abs((local_dir / "SaveK.asd").stat().st_mtime - 1_700_000_456.0) < 1.0


def test_same_slot_dual_edit_conflict_backs_up_loser_on_both_sides(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    # Establish baseline
    _write_file(local_dir / "SaveA.asd", b"base-save-a", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"base-screen-a", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # Case 1: Remote (phone) is newer -> phone wins, PC loser backed up on BOTH sides
    _write_file(local_dir / "SaveA.asd", b"pc-older-save-a", 1_700_000_100_000)
    _write_file(local_dir / "ScreenA.qnt", b"pc-older-screen-a", 1_700_000_100_000)

    meta_a = _write_file(remote_game / "SaveA.asd", b"phone-newer-save-a", 1_700_000_200_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"phone-newer-screen-a", 1_700_000_200_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"},
        },
    )

    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    assert len(report.conflicts) >= 1
    assert (local_dir / "SaveA.asd").read_bytes() == b"phone-newer-save-a"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"phone-newer-screen-a"

    local_conflicts = list((local_dir / ".backups").glob("conflict-*-pc-win11-SaveA.asd"))
    remote_conflicts = list((remote_game / ".backups").glob("conflict-*-pc-win11-SaveA.asd"))
    assert len(local_conflicts) == 1
    assert len(remote_conflicts) == 1
    assert local_conflicts[0].read_bytes() == b"pc-older-save-a"
    assert remote_conflicts[0].read_bytes() == b"pc-older-save-a"

    # Case 2: PC is newer -> PC wins, phone loser backed up on BOTH sides
    _write_file(local_dir / "SaveA.asd", b"pc-newest-save-a", 1_700_000_400_000)
    _write_file(local_dir / "ScreenA.qnt", b"pc-newest-screen-a", 1_700_000_400_000)

    meta_a2 = _write_file(remote_game / "SaveA.asd", b"phone-mid-save-a", 1_700_000_300_000)
    meta_sa2 = _write_file(remote_game / "ScreenA.qnt", b"phone-mid-screen-a", 1_700_000_300_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a2, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa2, "device": "poco-f8-ultra", "group": "SaveA"},
        },
    )

    report2 = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    assert len(report2.conflicts) >= 1
    assert (remote_game / "SaveA.asd").read_bytes() == b"pc-newest-save-a"
    assert (local_dir / "SaveA.asd").read_bytes() == b"pc-newest-save-a"
    local_phone_bak = list((local_dir / ".backups").glob("conflict-*-poco-f8-ultra-SaveA.asd"))
    remote_phone_bak = list((remote_game / ".backups").glob("conflict-*-poco-f8-ultra-SaveA.asd"))
    assert len(local_phone_bak) == 1
    assert len(remote_phone_bak) == 1
    assert local_phone_bak[0].read_bytes() == b"phone-mid-save-a"
    assert remote_phone_bak[0].read_bytes() == b"phone-mid-save-a"


def test_partial_write_guard_defers_mismatched_remote_slot_group(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"local-intact-save-a", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"local-intact-screen-a", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # Remote manifest claims new SaveA + ScreenA + Progress, but ScreenA is still partial on disk
    meta_a = _write_file(remote_game / "SaveA.asd", b"remote-v2-save-a", 1_700_000_050_000)
    full_screen = b"remote-v2-screen-a-full-payload"
    (remote_game / "ScreenA.qnt").write_bytes(b"partial")  # Wrong size & sha256!
    meta_prog = _write_file(remote_game / "Progress.asd", b"remote-prog-v2", 1_700_000_050_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {
                "size": len(full_screen),
                "sha256": hashlib.sha256(full_screen).hexdigest(),
                "mtime_ms": 1_700_000_050_000,
                "device": "poco-f8-ultra",
                "group": "SaveA",
            },
            "Progress.asd": {**meta_prog, "device": "poco-f8-ultra", "group": None},
        },
    )

    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )

    # Entire SaveA group deferred; local SaveA untouched; valid Progress.asd pulled cleanly
    assert "SaveA.asd" in report.deferred or "ScreenA.qnt" in report.deferred
    assert (local_dir / "SaveA.asd").read_bytes() == b"local-intact-save-a"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"local-intact-screen-a"
    assert (local_dir / "Progress.asd").read_bytes() == b"remote-prog-v2"

    # Now GoogleDriveFS finishes syncing ScreenA.qnt -> next sync pulls whole group
    _write_file(remote_game / "ScreenA.qnt", full_screen, 1_700_000_050_000)
    report2 = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )
    assert report2.deferred == []
    assert (local_dir / "SaveA.asd").read_bytes() == b"remote-v2-save-a"
    assert (local_dir / "ScreenA.qnt").read_bytes() == full_screen


def test_cyrillic_drive_path_and_cli_commands(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "Rance6" / "SaveData"
    cyrillic_root = tmp_path / "Мой диск" / "Dev" / "GameSaves"
    _write_file(local_dir / "MsgSkip.asd", b"msgskip-cyrillic", 1_700_000_010_000)

    rc = mod.main(
        [
            "sync",
            "--game",
            "Sengoku Rance",
            "--local",
            str(local_dir),
            "--drive-root",
            str(cyrillic_root),
            "--device",
            "pc-win11",
        ]
    )
    assert rc == 0
    remote_game = cyrillic_root / "xsystem4" / "SengokuRance"
    assert (remote_game / "MsgSkip.asd").read_bytes() == b"msgskip-cyrillic"
    assert list(remote_game.glob("*.tmp")) == []

    rc_status = mod.main(
        [
            "status",
            "--game",
            "Sengoku Rance",
            "--local",
            str(local_dir),
            "--drive-root",
            str(cyrillic_root),
        ]
    )
    assert rc_status == 0

    rc_watch = mod.main(
        [
            "watch",
            "--game",
            "Sengoku Rance",
            "--local",
            str(local_dir),
            "--drive-root",
            str(cyrillic_root),
            "--interval",
            "0.05",
            "--max-cycles",
            "2",
        ]
    )
    assert rc_watch == 0


def test_overlapping_local_and_drive_root_is_refused(tmp_path: Path) -> None:
    mod = _load_sync_module()
    drive_root = tmp_path / "Dev" / "GameSaves"
    nested_local = drive_root / "xsystem4" / "Rance6"
    nested_local.mkdir(parents=True)
    with pytest.raises(ValueError):
        mod.sync_game(
            game="Rance6",
            local_dir=nested_local,
            drive_root=drive_root,
            device_id="pc-win11",
        )


def test_corrupt_remote_manifest_defers_without_clobbering_local(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"valid-local-save", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # Simulate corrupt/partial manifest and truncated remote blob
    (remote_game / "SaveA.asd").write_bytes(b"truncated")
    manifest_file = remote_game / "sync-manifest.json"
    manifest_file.write_text("{truncated-json", encoding="utf-8")
    os.utime(manifest_file, (1_600_000_000, 1_600_000_000))

    report = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
    )
    assert "sync-manifest.json" in report.deferred
    assert (local_dir / "SaveA.asd").read_bytes() == b"valid-local-save"


# ---------------------------------------------------------------------------
# Pass A (Wave 2 save-sync reliability) regression tests
# ---------------------------------------------------------------------------


def test_pull_defers_unit_when_local_file_changed_after_scan(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    manifest = _read_manifest(remote_game)
    meta_a = _write_file(remote_game / "SaveA.asd", b"phone-save-a-v2", 1_700_000_050_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"phone-screen-a-v2", 1_700_000_050_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"},
            **{
                k: v
                for k, v in manifest["files"].items()
                if k not in {"SaveA.asd", "ScreenA.qnt"}
            },
        },
    )

    # Simulate the game writing SaveA.asd right after the scan snapshot.
    real_sha256 = mod._sha256_bytes
    mutated = {"done": False}

    def mutating_sha256(data: bytes) -> str:
        digest = real_sha256(data)
        if not mutated["done"]:
            mutated["done"] = True
            (local_dir / "SaveA.asd").write_bytes(b"active-game-save")
            os.utime(local_dir / "SaveA.asd", (1_700_000_900.0, 1_700_000_900.0))
        return digest

    monkeypatch.setattr(mod, "_sha256_bytes", mutating_sha256)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.deferred
    assert "ScreenA.qnt" in report.deferred
    assert report.pulled == []
    assert (local_dir / "SaveA.asd").read_bytes() == b"active-game-save"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"screen-a-v1"
    assert (remote_game / "SaveA.asd").read_bytes() == b"phone-save-a-v2"


def test_pull_rolls_back_entire_unit_on_mid_unit_replace_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    meta_a = _write_file(remote_game / "SaveA.asd", b"save-a-v2", 1_700_000_050_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"screen-a-v2", 1_700_000_050_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"},
        },
    )

    real_replace = os.replace

    def failing_replace(src: Any, dst: Any) -> None:
        if Path(dst).name == "ScreenA.qnt":
            raise OSError("simulated replace failure")
        real_replace(src, dst)

    monkeypatch.setattr(mod.os, "replace", failing_replace)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.deferred
    assert "ScreenA.qnt" in report.deferred
    assert report.pulled == []
    assert (local_dir / "SaveA.asd").read_bytes() == b"save-a-v1"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"screen-a-v1"
    assert abs((local_dir / "SaveA.asd").stat().st_mtime - 1_700_000_000.0) < 1.0
    assert [p.name for p in local_dir.iterdir() if p.name.endswith(".tmp")] == []


def test_pull_rolls_back_when_utime_fails_mid_unit(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    meta_a = _write_file(remote_game / "SaveA.asd", b"save-a-v2", 1_700_000_050_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"screen-a-v2", 1_700_000_050_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"},
        },
    )

    real_utime = os.utime
    failed = {"done": False}

    def failing_utime(target: Any, times: Any) -> None:
        if Path(target).name == "ScreenA.qnt" and not failed["done"]:
            failed["done"] = True
            raise OSError("simulated utime failure")
        real_utime(target, times)

    monkeypatch.setattr(mod.os, "utime", failing_utime)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.deferred
    assert "ScreenA.qnt" in report.deferred
    assert report.pulled == []
    assert (local_dir / "SaveA.asd").read_bytes() == b"save-a-v1"
    assert (local_dir / "ScreenA.qnt").read_bytes() == b"screen-a-v1"
    assert abs((local_dir / "SaveA.asd").stat().st_mtime - 1_700_000_000.0) < 1.0
    assert [p.name for p in local_dir.iterdir() if p.name.endswith(".tmp")] == []


def test_baseline_entry_dropped_from_remote_manifest_is_self_healed(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "Progress.asd", b"progress-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # Stale GoogleDriveFS manifest overwrite dropped SaveA.asd from the manifest.
    manifest = _read_manifest(remote_game)
    dropped = dict(manifest["files"])
    dropped.pop("SaveA.asd")
    _write_remote_manifest(remote_game, "Rance6", dropped)
    (remote_game / "SaveA.asd").unlink()

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.pushed
    assert (remote_game / "SaveA.asd").read_bytes() == b"save-a-v1"
    healed = _read_manifest(remote_game)
    assert "SaveA.asd" in healed["files"]
    assert healed["files"]["SaveA.asd"]["sha256"] == hashlib.sha256(b"save-a-v1").hexdigest()


def test_manifest_write_rereads_and_merges_latest_non_pushed_entries(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "Progress.asd", b"progress-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    _write_file(local_dir / "SaveB.asd", b"save-b-v1", 1_700_000_010_000)

    real_atomic_write = mod.atomic_write_bytes
    injected = {"done": False}

    def injecting_atomic_write(path: Path, data: bytes, mtime_ms: int | None = None) -> None:
        real_atomic_write(path, data, mtime_ms=mtime_ms)
        if not injected["done"] and Path(path).name == "SaveB.asd":
            injected["done"] = True
            manifest_path = remote_game / "sync-manifest.json"
            doc = json.loads(manifest_path.read_text(encoding="utf-8"))
            extra = {
                "size": len(b"extra-other-device"),
                "sha256": hashlib.sha256(b"extra-other-device").hexdigest(),
                "mtime_ms": 1_700_000_020_000,
                "device": "other-device",
                "group": None,
            }
            doc["files"]["Extra.asd"] = extra
            manifest_path.write_text(json.dumps(doc, indent=2) + "\n", encoding="utf-8")

    monkeypatch.setattr(mod, "atomic_write_bytes", injecting_atomic_write)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveB.asd" in report.pushed
    merged = _read_manifest(remote_game)
    assert "Extra.asd" in merged["files"]
    assert "SaveB.asd" in merged["files"]
    assert "Progress.asd" in merged["files"]


def test_sync_lock_blocks_concurrent_sync_and_watch_skips_locked(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    local_dir.mkdir(parents=True)

    with mod._acquire_sync_lock(local_dir, lock_timeout_s=0.0):
        assert (local_dir / ".sync-lock").is_file()
        with pytest.raises(mod.SyncLockedError):
            mod.sync_game(
                game="Rance6",
                local_dir=local_dir,
                drive_root=drive_root,
                device_id="pc-win11",
                lock_timeout_s=0.0,
            )

    def locked_sync(*args: Any, **kwargs: Any) -> Any:
        raise mod.SyncLockedError("busy")

    monkeypatch.setattr(mod, "sync_game", locked_sync)
    rc = mod.main(
        [
            "watch",
            "--game",
            "Rance6",
            "--local",
            str(local_dir),
            "--drive-root",
            str(drive_root),
            "--interval",
            "0",
            "--max-cycles",
            "1",
        ]
    )
    captured = capsys.readouterr()
    assert rc == 0
    assert "lock busy" in captured.err


def test_unstable_local_snapshot_defers_instead_of_uploading_partial_bytes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"
    local_dir.mkdir(parents=True)
    target = local_dir / "SaveA.asd"
    target.write_bytes(b"unstable-save-v1")

    real_read_bytes = Path.read_bytes

    def mutating_read_bytes(self: Path) -> bytes:
        data = real_read_bytes(self)
        if self == target:
            target.write_bytes(data + b"x")
        return data

    monkeypatch.setattr(Path, "read_bytes", mutating_read_bytes)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.deferred
    assert report.pushed == []
    assert not (remote_game / "SaveA.asd").exists()


def test_min_age_ms_defers_recently_modified_save_until_settled(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"
    save = local_dir / "SaveA.asd"
    local_dir.mkdir(parents=True)
    save.write_bytes(b"fresh-save")

    first = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
        min_age_ms=500,
    )
    assert "SaveA.asd" in first.deferred
    assert not (remote_game / "SaveA.asd").exists()

    os.utime(save, (1_700_000_000.0, 1_700_000_000.0))
    second = mod.sync_game(
        game="Rance6",
        local_dir=local_dir,
        drive_root=drive_root,
        device_id="pc-win11",
        min_age_ms=500,
    )
    assert "SaveA.asd" in second.pushed
    assert (remote_game / "SaveA.asd").read_bytes() == b"fresh-save"


def test_push_unit_uploads_snapshotted_bytes_not_reread_disk(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"
    local_dir.mkdir(parents=True)
    save = local_dir / "SaveA.asd"
    save.write_bytes(b"snapshot-v1")
    os.utime(save, (1_700_000_000.0, 1_700_000_000.0))

    real_stable_read = mod._stable_read_local
    mutated = {"done": False}

    def mutating_stable_read(path: Path):
        result = real_stable_read(path)
        if result is not None and path.name == "SaveA.asd" and not mutated["done"]:
            mutated["done"] = True
            path.write_bytes(b"changed-after-scan")
        return result

    monkeypatch.setattr(mod, "_stable_read_local", mutating_stable_read)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.pushed
    assert (remote_game / "SaveA.asd").read_bytes() == b"snapshot-v1"
    manifest = _read_manifest(remote_game)
    assert manifest["files"]["SaveA.asd"]["sha256"] == hashlib.sha256(b"snapshot-v1").hexdigest()
    assert manifest["files"]["SaveA.asd"]["size"] == len(b"snapshot-v1")


def test_pull_reads_each_remote_file_once_and_conflict_uses_verified_bytes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    # PC is newer -> local wins; remote loser backup must reuse verified bytes.
    _write_file(local_dir / "SaveA.asd", b"save-a-pc-v3", 1_700_000_300_000)
    _write_file(local_dir / "ScreenA.qnt", b"screen-a-pc-v3", 1_700_000_300_000)
    meta_a = _write_file(remote_game / "SaveA.asd", b"save-a-phone-v2", 1_700_000_200_000)
    meta_sa = _write_file(remote_game / "ScreenA.qnt", b"screen-a-phone-v2", 1_700_000_200_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "ScreenA.qnt": {**meta_sa, "device": "poco-f8-ultra", "group": "SaveA"},
        },
    )

    real_read_bytes = Path.read_bytes
    remote_reads = {"SaveA.asd": 0, "ScreenA.qnt": 0}

    def counting_read_bytes(self: Path) -> bytes:
        if self.parent == remote_game and self.name in remote_reads:
            remote_reads[self.name] += 1
        return real_read_bytes(self)

    monkeypatch.setattr(Path, "read_bytes", counting_read_bytes)

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert len(report.conflicts) >= 1
    assert remote_reads == {"SaveA.asd": 1, "ScreenA.qnt": 1}
    remote_losers = list((remote_game / ".backups").glob("conflict-*-poco-f8-ultra-SaveA.asd"))
    assert len(remote_losers) == 1
    assert remote_losers[0].read_bytes() == b"save-a-phone-v2"


def test_casefolded_slot_groups_are_one_atomic_unit_with_conserved_detect_group(
    tmp_path: Path,
) -> None:
    mod = _load_sync_module()
    assert mod.detect_group("SaveA.asd") == "SaveA"
    assert mod.detect_group("screena.qnt").lower() == "savea"

    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    meta_a = _write_file(remote_game / "SaveA.asd", b"remote-save-a", 1_700_000_050_000)
    full_screen = b"remote-screena-full"
    (remote_game / "screena.qnt").write_bytes(b"partial-screen")
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_a, "device": "poco-f8-ultra", "group": "SaveA"},
            "screena.qnt": {
                "size": len(full_screen),
                "sha256": hashlib.sha256(full_screen).hexdigest(),
                "mtime_ms": 1_700_000_050_000,
                "device": "poco-f8-ultra",
                "group": "Savea",
            },
        },
    )

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )
    assert set(report.deferred) >= {"SaveA.asd", "screena.qnt"}
    assert not (local_dir / "SaveA.asd").exists()
    assert not (local_dir / "screena.qnt").exists()

    _write_file(remote_game / "screena.qnt", full_screen, 1_700_000_050_000)
    report2 = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )
    assert report2.deferred == []
    assert (local_dir / "SaveA.asd").read_bytes() == b"remote-save-a"
    assert (local_dir / "screena.qnt").read_bytes() == full_screen


def test_case_insensitive_filename_collision_defers_cleanly(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    remote_game = drive_root / "xsystem4" / "Rance6"

    meta_upper = _write_file(remote_game / "SaveA.asd", b"upper", 1_700_000_050_000)
    _write_remote_manifest(
        remote_game,
        "Rance6",
        {
            "SaveA.asd": {**meta_upper, "device": "poco-f8-ultra", "group": "SaveA"},
            "savea.asd": {
                "size": len(b"lower"),
                "sha256": hashlib.sha256(b"lower").hexdigest(),
                "mtime_ms": 1_700_000_050_000,
                "device": "poco-f8-ultra",
                "group": "Savea",
            },
        },
    )

    report = mod.sync_game(
        game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11"
    )

    assert "SaveA.asd" in report.deferred
    assert "savea.asd" in report.deferred
    assert report.pulled == []
    assert report.pushed == []
    assert not (local_dir / "SaveA.asd").exists()
    assert not (local_dir / "savea.asd").exists()


def test_pre_and_conflict_backups_prune_independently(tmp_path: Path) -> None:
    mod = _load_sync_module()
    local_dir = tmp_path / "SaveData"
    drive_root = tmp_path / "Dev" / "GameSaves"
    local_backups = local_dir / ".backups"
    local_backups.mkdir(parents=True)

    for index in range(40):
        ts = 1_700_000_000.0 + index
        pre = local_backups / f"pre-old-{index:02d}-SaveA.asd"
        pre.write_bytes(b"pre")
        os.utime(pre, (ts, ts))
        conflict = local_backups / f"conflict-old-{index:02d}-pc-SaveA.asd"
        conflict.write_bytes(b"conflict")
        os.utime(conflict, (ts + 0.5, ts + 0.5))

    _write_file(local_dir / "SaveA.asd", b"save-a-v1", 1_700_000_000_000)
    mod.sync_game(game="Rance6", local_dir=local_dir, drive_root=drive_root, device_id="pc-win11")

    pre_left = sorted(p.name for p in local_backups.glob("pre-*"))
    conflict_left = sorted(p.name for p in local_backups.glob("conflict-*"))
    assert len(pre_left) == mod.MAX_PRE_BACKUPS == 30
    assert len(conflict_left) == mod.MAX_CONFLICT_BACKUPS == 30
    assert pre_left[0] == "pre-old-10-SaveA.asd"
    assert conflict_left[0] == "conflict-old-10-pc-SaveA.asd"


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


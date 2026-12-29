# xsystem4-android — Agent Guide

- **Canonical docs:** `C:\dev\projects\_sync\xsystem4-android\` (read first)
- **Start here:** `design.md` → `current-state.md` (`RESUME HERE`) → `briefs/mobile-xsystem4-fork-controls-spatial-drive-sync-2026-12-29.md`
- **Repo:** `C:\dev\projects\xsystem4-android\` (upstream `kichikuou/xsystem4-android`, fork `krotmonty/xsystem4-android`; submodule `xsystem4` → `krotmonty/xsystem4` branch `android-fork`)
- **Run / verify (local Windows):**
  - Unit tests: `Set-Location C:\dev\projects\xsystem4-android\project; .\gradlew.bat testDebugUnitTest`
  - Lint + Debug APK (with cached `jniLibs/arm64-v8a/*.so`): `.\gradlew.bat lintDebug assembleDebug`
  - Native `arm64-v8a` `.so` build: GitHub Actions (`.github/workflows/build.yml`), download via `gh run download`
- **Hard rules:**
  - Never change `applicationId` to upstream `io.github.kichikuou.xsystem4`; keep `io.github.krotmonty.xsystem4` (`xsystem4+`).
  - Keep `namespace "io.github.kichikuou.xsystem4"` so JNI bindings and upstream Kotlin imports stay clean.
  - Never commit OAuth secrets, refresh tokens, or keystores; never write runtime data to `_sync/` or `_tracker/`.
  - All Wave 2 Drive network sync runs in the main process (`WorkManager`), never inside `:game`.

# Android ARM64 Codex probe

Opt-in debug build for a physical ARM64 Android phone. The probe has a
separate package and no dependency on either hub. Only a caller with
Android's DUMP permission, such as the ADB shell, can launch the activity.
It launches an unmodified Linux musl executable in its own application
sandbox over stdio. Android compatibility is experimental. The process uses
the app's own files directory for both HOME and CODEX_HOME. It cannot inherit
the Assistant plugin's credentials. The activity ignores intent extras.
The default build requests no permissions. It initializes the server,
creates an empty read-only thread and reads its status.

The optional `-PcodexLoopback=true` build adds the Android INTERNET
permission for a test HTTP listener bound to 127.0.0.1. It configures
a fixed local model provider in an isolated Codex home. The shared test
fixture submits one canned prompt, checks its answer, stops the server,
opens a new process and verifies the recovered answer and session listing.
The fixture must receive just one request. It uses no real model account.
The APK has network permission in this mode. Keep it on a test device.

## Build from the repository root

Use the [Codex 0.179.0 release](https://github.com/openai/codex/releases/tag/rust-v0.179.0).
The build verifies the pinned archive digest before extracting its one
executable as a packaged native file. The executable adds about 309 MB
uncompressed. Keep both the archive and the APK local to the test.

```powershell
New-Item -ItemType Directory -Force build/codex-check
curl.exe --fail -L -o build/codex-check/arm.tar.gz https://github.com/openai/codex/releases/download/rust-v0.179.0/codex-aarch64-unknown-linux-musl.tar.gz
.\gradlew.bat :codex-probe:assembleDebug -PcodexProbe=true -PskipCxrGlobal=true
```

With a dedicated test phone selected, install the resulting debug APK and
launch the fixed probe activity. Use the actual phone serial for PHONE.

```powershell
adb -s PHONE install codex-probe/build/outputs/apk/debug/codex-probe-debug.apk
adb -s PHONE shell am start -W -n com.anezium.rokidbus.codexprobe/.ProbeActivity
adb -s PHONE logcat -d -s NexusCodexProbe:I
```

Remove the dedicated probe package after testing. The screen reports the completed RPCs and elapsed time, or the failing stage
and child exit code if available. A passing result establishes local process
and protocol startup on that device only. It says nothing about network
inference, command execution, sustained battery cost or background delivery.
The prototype has no release variant and is excluded from normal builds.

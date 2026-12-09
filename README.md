# unified-desktop

Working codename only; there is no product name yet. An Android phone runs a separate desktop
that a Windows PC shows full screen and locked, with one Exit button, over a USB cable first and
Wi-Fi second. The PC's screen, keyboard and mouse drive the desktop, while the phone stays free
for its own use. The goal is Windows programs and Android apps inside that desktop, with every
native executable shipped inside the APK and only data crossing the cable.

## Status (2026-12-09)

"Built" means the code is present in this repository and the checks pass: the Android unit tests,
lint and `assembleDebug`, and the PC receiver's `cargo build` and `cargo test`. No phone test was
run during the 2026-12-09 cleanup, so nothing below is phone-checked since that cleanup; the last
phone runs are named where they are older.

| Area | State |
|---|---|
| The shell | built: windows, title bars, start menu, taskbar |
| The link | built: pairing, TLS session, reconnect, foreground service |
| Video | built: H.264 capture and stream, PC-side D3D11 decode and present |
| The PC lock | built: full-screen lock desktop, Exit button, crash guard and journal recovery |
| The browser | built: GeckoView window with its own desktop |
| Clipboard, files, audio, camera | built: both directions, plus "Send file to phone" on the PC |
| The App Center | built: lists two web apps only (Excalidraw, Photopea) |
| The Android engine | code kept; no Android app is offered in the App Center until the engine is rebuilt |
| Windows programs | removed 2026-12-09 (the x86-64 Wine under Box64 runtime); to be rebuilt |
| Direct USB | not built: the PC can switch the phone into accessory mode, but no data flows yet |
| Linux and VS Code | removed 2026-12-09 |

## Next (planned order, may change)

1. Measure latency end to end, then fix the stream. Target: the cable path adds under 20 ms.
2. Direct USB: the accessory data path, replacing the tethering requirement.
3. Windows programs on ARM64 Wine, with FEX for 64-bit programs and WowBox64 for 32-bit
   programs, after a proof test on the phone. The removed x86-64 Wine under Box64 stays removed.
4. Import, installers and browser downloads.
5. Android apps from a separate store, with the phone screen left free while they run.

## Layout

| Path | What it is |
|---|---|
| `android/app` | the Android app: shell, link, video host, files, audio, camera, GeckoView browser, App Center |
| `android/engine` | the hidden-app engine (app virtualization), built from pinned vendor sources by `fetch-source.sh` |
| `pc/udreceiver` | the Windows PC receiver, in Rust: link, decode, lock desktop, GUI |

## Build

Prerequisites, as the build files and this cleanup's own build required them:

- a JDK 17 or newer (`JAVA_HOME`; Android Studio's JBR works);
- the Android SDK with platform android-37.2 (compileSdk 37, from `android/app/build.gradle.kts`);
- NDK `26.1.10909125` (from `android/engine/build.gradle.kts`);
- CMake (the engine's native build);
- Rust and cargo (the PC receiver);
- Git Bash or WSL with `curl`, `sha256sum`, `tar` and `python3` for `android/gradlew` and
  `android/engine/fetch-source.sh`.

A fresh clone needs the vendor sources once, because `android/engine/vendor/source` and
`android/engine/vendor/dobby` are not committed:

```bash
cd android/engine && ./fetch-source.sh    # once per clone; Git Bash or WSL
```

It downloads pinned archives and checks their SHA-256: Blacks-BlackBox
`40282a7bf4500948cfd598fc67e6e63114b26dd9`, Dobby
`e9fe7fbecae47a2287e761080f8b1133cc22e8fa`. It was not re-run during the 2026-12-09 cleanup.

Android app (run in Git Bash or WSL, from `android/`):

```bash
./gradlew :app:assembleDebug
```

Run during the 2026-12-09 cleanup: BUILD SUCCESSFUL. The APKs are written to
`android/app/build/outputs/apk/debug/`: `app-arm64-v8a-debug.apk`, `app-x86_64-debug.apk` and
`app-universal-debug.apk`.

PC receiver (PowerShell, from `pc/`; stop a running receiver first):

```powershell
Get-Process udreceiver -ErrorAction SilentlyContinue | Stop-Process -Force
cargo build --release
```

Run during the 2026-12-09 cleanup: finished in 8.51 s. The exe is
`pc\target\release\udreceiver.exe`.

`./gradlew :app:testDebugUnitTest` and `cd pc && cargo test` pass (225 Android tests, 0 failures;
103 PC tests). Release signing reads `android/keystore.properties`, which is git-ignored: without
it the release build stays unsigned.

## Run

1. Install the APK on the phone: `adb install -r android/app/build/outputs/apk/debug/app-universal-debug.apk`
   (uninstall first when a native library changed), then open the app and keep the screen on.
2. Start the receiver on the PC and pair. The CLI, as `pc/udreceiver/src/main.rs` documents it:

   ```powershell
   pc\target\release\udreceiver.exe discover
   pc\target\release\udreceiver.exe pair --addr <ip:port|auto> [--label <label>]
   pc\target\release\udreceiver.exe view --addr <ip:port|auto> [--lock|--no-lock] [--seconds <s>]
   ```

   `pair` prints the 6-digit code to compare with the phone; after pairing, `view` opens the
   locked desktop. `view --no-lock` shows the desktop unlocked for debugging. The Exit button on
   the locked desktop ends the session.

## Old data on phones

A phone that ran an older build still holds the removed Wine, Linux and VS Code files in the
app's private storage; they can exceed 1 GB. No code in this repository deletes them. To free the
space, clear the app's storage in Android Settings (Apps > the app > Storage > Clear storage), or
uninstall and reinstall the app. Pairing must be done again afterwards.

## Known problems

Open bugs, with what is wrong, where in the code, how they were found and how bad they are, are in
[BUGS.md](BUGS.md). Third-party components and their licenses are in
[THIRD_PARTY.md](THIRD_PARTY.md); rules for coding agents are in [AGENTS.md](AGENTS.md).

# AGENTS.md: rules for coding agents

Working codename `unified-desktop`. There is no product name yet; never invent one.

## Goal

An Android phone runs a separate desktop. A Windows PC shows it full screen and locked, with one
Exit button, over a USB cable first and Wi-Fi second. Windows programs and Android apps will run
on the phone, and the phone stays fully usable while the PC shows the desktop.

## Read first

1. Your task prompt.
2. README.md: layout, build commands, current status.
3. BUGS.md: known open bugs.
4. THIRD_PARTY.md: before you add any dependency.

Old code comments cite IDs such as B-123, D8 or T15-3 from documents deleted on 2026-12-09.
Treat them as history, not as proof. The code and fresh measurements are the truth.

## Never break these

- Two builds (owner decision, 2026-12-09). Only the Play build exists so far.
  - Play build: targetSdk 36. Native code runs only from lib*.so files shipped in the APK.
    Downloaded programs run only as data, through a translator or interpreter shipped in the APK.
    No self-update. Nothing that downloads or installs apps from outside Google Play, and no
    link to the direct build.
  - Direct build (an APK from our own site, not created yet): may add features Play forbids,
    only inside its own build flavor. It must be registered for Android developer verification.
- Users never need developer mode, root or ADB. ADB is fine for you while testing.
- No full-system virtual machine.
- No system-only or signature permissions. No Accessibility-service input.
- The phone stays usable during a session. The PC lock always exits through the Exit button,
  also after a crash.
- Licenses first: add every component to THIRD_PARTY.md, with its license, before using it.
  GPL, LGPL and AGPL components need the owner's written OK, noted in THIRD_PARTY.md.
- Never commit binaries (APKs, .so files, Wine or FEX builds, installers, images, keystores).
  Commit the fetch or build script, with pinned versions and SHA-256.
- Never copy code from GPL projects (for example Winlator or GameNative) or from the old
  AndroidDex project. Learning from their design is fine.
- Do not bring back the removed x86-64 Wine under Box64 stack, Linux support or VS Code.

## How to work

1. Verify before you change anything. Open the real file and check every claim, including
   claims in your prompt. Report wrong claims with evidence.
2. Small steps: each change builds and has tests before the next one starts.
3. Measure, never assume. Claims about speed, latency, RAM, CPU or battery need numbers from a
   real run, before and after the change.
4. No stubs, fake data or UI that pretends to work. If something cannot work yet, leave the
   button out and say so.
5. Fix the root cause with the smallest change. No new framework without the owner's OK.
6. Watch your own runs. A process that exists is not a process that works: check that its CPU
   time advances.
7. Clean up temporary files and logs, and leave the phone as you found it.
8. A bug outside your task: do not fix it. Add a row to BUGS.md and name it in your report.
9. Respect your time box. At the limit, stop and write down exactly where it failed.

## Done means

- Android, from android/: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`
  passes.
- PC, from pc/: `cargo build` and `cargo test` pass.
- New behaviour has tests.
- Every result is labelled `phone`, `emulator` or `code-only`. An emulator result is never
  phone-verified.
- Performance work reports fps, latency, RAM and CPU numbers.

## Report (end of every task)

A table: item | what you did | files | test | verified on | numbers. Then list what failed,
what was skipped, the BUGS.md rows you added, and what is still unknown.

## Git

Do not commit or push unless your task says so. Never force-push, rewrite published history or
skip hooks.

## Practical facts (measured on the test devices)

- Test phone (checked 2026-12-09): OnePlus Nord CE4 Lite, model CPH2619, Android 16 (SDK 36),
  MemTotal 7,538,692 kB, 4 KB pages, SoC platform `blair`, OPlus ROM (oplusrom V16.0.0),
  adb serial 2c0f6edc. It has a PIN: keep the screen on during runs
  (`adb shell svc power stayon usb`) and restore the setting afterwards.
- After every `adb install`, the OEM security dialog (com.oplus.phonemanager) appears within
  3-10 s. Tap Ignore, never "Fix now".
- `adb install -r` can keep old lib*.so files. Uninstall first when a native library changes.
- ColorOS freezes the app about 30 s after the screen turns off, unless Settings > Apps > (app) >
  Battery usage > Allow background activity is on.
- Android allows about 32 child processes across all apps (the phantom process killer).
- An app cannot start activities on a virtual display it created; it can show a Presentation
  there.
- Kill all our processes: `adb shell "run-as dev.unifieddesktop.app sh -c 'kill -9 -1'"`, then
  `adb shell am force-stop dev.unifieddesktop.app`.
- Never take a phone screenshot unless our app is in front
  (`adb shell dumpsys window | grep mCurrentFocus`).
- USB tethering: switch it on in the phone's Settings. `svc usb setFunctions rndis` drops adb.
- Laptop (checked 2026-12-09): Windows 11 Home, 15.6 GB RAM, 125 % display scaling, so test
  tools must be DPI aware.
- PowerShell 5.1 strips embedded double quotes from arguments passed to adb.
- In Git Bash, set `MSYS_NO_PATHCONV=1` before adb commands with device paths.
- `android/gradlew` and `android/engine/fetch-source.sh` are bash scripts: run them in Git Bash
  or WSL. `android/gradlew` is a plain script that downloads Gradle 9.8.1 (no wrapper jar, no
  `gradlew.bat`). Run `./gradlew --stop` when idle; the daemons hold RAM.
- Stop every udreceiver process before `cargo test`; the lock test needs the lock mutex free.
- Emulator: AVD Pixel_8_Pro (x86_64). Its UDP port redirect drops replies, so test UDP on the
  phone.

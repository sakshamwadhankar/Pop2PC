# BUGS

Only open bugs in code that exists in this repository are listed here. A bug is wrong behaviour
in code that already exists; the coding agent logs it and reports it, and the owner decides.

- **Found on** is `phone`, `emulator` or `code-only` (`code-only` means read in the code, not
  run on a device).
- **Severity** is `blocker` (stops a gate), `major` (wrong behaviour a user would hit) or
  `minor` (cosmetic or rare).
- IDs continue the old numbering. Code comments that cite an old ID still point at the right
  row. New IDs start at B-152.

B-168 fixed 2026-12-09, code-only (not checked on a phone).

B-170, B-171 and B-172 fixed 2026-12-10, code-only (PC-side harness, tools/latency-run.ps1; the
phone baseline they enable was measured on the phone: p50 90.8 ms over USB tethering). B-170:
`function Adb` shadowed adb.exe (PowerShell resolves functions before PATH executables,
case-insensitively) and recursed into itself - CallDepthOverflow on the first adb call. B-171:
the link-start broadcast reached HarnessReceiver, but its startForegroundService() threw
ForegroundServiceStartNotAllowedException on the freshly force-stopped (background) app and the
app crashed, so port 47600 never opened; the shell cannot start the non-exported service
directly either, so the harness now brings the exported launcher activity up for a moment
first. B-172: with $ErrorActionPreference = 'Stop', PowerShell 5.1 turns the first stderr line
of a native command under 2>&1 into a terminating error (monkey writes stderr).

B-152 fixed 2026-12-10, phone, p50 90.8 -> 86.3 ms (USB tethering, median of 3 x 50 keys;
the return path encoded>pc_rx went 6.1 -> 4.3 ms - Nagle held the phone's small writes).

B-153 fixed 2026-12-10, phone, p50 86.3 -> 87.4 ms reported - the input timestamp now includes
the up-to-10 ms queue wait the old code hid, so the reported number is honest while the real
latency drops; under matched phone conditions (the same binary re-measured at 97.9 ms after the
phone drifted) the fix measured 84.2-88.0 ms. Kept: same or better, nothing broke.

| ID | What is wrong | Where (file and function) | Found on | Severity |
|---|---|---|---|---|
| B-003 | The engine's `getLaunchIntentForPackage` returns null for Chrome although Android resolves `com.google.android.apps.chrome.Main`, so Chrome starts blank or not at all. | `android/engine/vendor/source/Bcore`: `IPackageManagerProxy.java`, `ActivityStack.startActivity` | phone, emulator | major |
| B-008 | While a guest runs hidden, the real phone screen goes black instead of showing the phone's own UI; the B-150 fix (translucent guest window) is in the code but untested on a phone or an emulator. | `GuestPresentationHost.beforeMainActivityOnCreate` (attempt (c) in `B008Policy`) | phone | major |
| B-009 | Inside the engine the Play Store's background processes (`com.android.vending:background`, `:quick_launch`) crash and restart in a loop and Play services ANR, costing CPU, still with `SecurityException: Package com.android.vending does not belong to <uid>` on remaining paths. | engine `Bcore` host-uid checks and Play service start-up | phone | major |
| B-027 | With the screen off, Android's app freezer freezes the whole app cgroup (app plus its guests), so a guest boot deadlocks in IPC until the screen is on; the ColorOS setting "Allow background activity" is required and onboarding does not guide the user there yet. | `Phase10Onboarding.kt`, the link foreground service in `Phase4LinkService.kt` | phone | minor |
| B-033 | The OS low-memory killer can kill the whole runtime set mid-run even with an activity in front and `svc power stayon true`; the memory governor does not handle the kill itself. | `Phase10Governor.kt`, `Phase10Runtime.kt` | phone | major |
| B-043 | AOA is not proven: the accessory leg was only probed in the dev USB state (debugging on), with debugging off nothing was probed, and the accessory data path is not implemented, so USB works only through tethering. | `pc/udreceiver/src/aoa.rs` (`probe`, `start`); `android/app/.../Phase4Aoa.kt`, `Phase4AccessoryActivity.kt` | phone (dev USB state), code-only | major |
| B-046 | A dead session ended about 23.5 s after the link died, not within the 15 s rule, and the watchdog logged no force-close; the close came from the session pump's read tick. | `Phase4LinkService.kt` session pump (`SESSION dead-timeout`), `Phase5Session.kt` | phone | minor |
| B-068 | The shell's Android window goes black when the presented guest starts a second activity: only the first moved decor is presented, so the new activity never reaches the window's display. | `GuestPresentationHost.java` (`moveAfterResume`, `showPresentation`), `AndroidWindowContent.kt` | phone | major |
| B-072 | After about 61 min of streaming the receiver exits with `VIEW FAILED: read: cannot decrypt peer's message`; suspected cause is the 2 ms `SO_RCVTIMEO` receive timeout leaving the socket state indeterminate. | `pc/udreceiver/src/view.rs` (`pipeline_loop` read path) | phone | major |
| B-073 | The guest input bridge falls back to the virtual uid (`Process.myUid()`, 10009, another real app's uid on the phone) when `/proc/self/status` cannot be read, so a foreign app could be accepted. | `GuestPresentationHost.java` (`inputLoop`) | code-only | major |
| B-111 | Chrome starts but never renders a page: the renderer service class `NativeOnlySandboxedProcessService0` is missing from the imported split set, so the tab activity is created and then destroyed. | engine `Bcore` process-service resolution (vendor source), imported Chrome APKs | emulator | major |
| B-112 | The receiver GUI's `--window` lock child fails after a forced kill with `could not start the desktop window: The request is not supported.`, so no lock desktop appears on the next start. | `pc/udreceiver/src/lock.rs` (`start_guard`, journal recovery), `gui.rs` window start | phone | major |
| B-115 | Desktop video and the desktop display can reach a PC the user has not approved: with no trusted PC, the phone still answered `video-on` and `display` while the pairing code was on screen. The gate fix is in the code; the full live proof (deny path, 300 s with no frames) is still owed. | `Phase4LinkService.kt` (control gate), `Phase5Session.kt` (`onControlMessage(gateOpen)`), `Phase4Protocol.kt` (`mayProcessChannel`) | phone | blocker |
| B-118 | Files > Delete froze the whole desktop: the confirmation dialog used the private display's view context (no window token), the `BadTokenException` killed the UI thread and the PC could not dismiss the ANR. The modal panel replacement is unverified on a device. | `ShellRoot` confirm panel in `Phase6Shell.kt`, delete path in `Phase11Files.kt` | phone | blocker |
| B-123 | The B-115 proof needs an unattended phone; on an attended phone the owner tapped Yes during the run, so the deny path and the 300 s "no video before Yes" proof stay unproven. | test condition for `Phase4LinkService.kt` pairing gate | phone | minor |
| B-154 | One PC thread flushes input, decodes and presents with vsync, so input waits behind decoding and Present. | `pc/udreceiver/src/view.rs` `pipeline_loop` | code-only | major |
| B-155 | `SetMaximumFrameLatency(1)` is called on a swap chain created without `DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT` (documented to fail with `DXGI_ERROR_INVALID_CALL`); the result is ignored and the log still says max-frame-latency=1. | `pc/udreceiver/src/view.rs` `create_swap_chain`, `swap_chain_flags` | code-only | major |
| B-156 | The decoder input type is fixed at 30 fps and 1920x1080 and every sample gets a 333,333 (100 ns) duration, whatever the stream. | `pc/udreceiver/src/view.rs` `set_input_type`, `feed` | code-only | minor |
| B-157 | Adaptive bitrate reads a still desktop (about 1 fps of keep-alive frames) as network pressure: it steps the bitrate down and asks for a keyframe exactly when motion starts. | `Phase5Abr.kt` `step` | code-only | major |
| B-158 | `governorRestoreResolution` calls `setTargetFps` on the encoder that `swapEncoder` just stopped. | `Phase5Session.kt` `governorRestoreResolution`, `swapEncoder` | code-only | minor |
| B-159 | `KEY_LEVEL 0x2001` is not H.264 level 5.1 (`AVCLevel51` is `0x8000`); it is set only above 8192 macroblocks. | `Phase5Encoder.kt` `baseFormat` | code-only | minor |
| B-160 | `KEY_INTRA_REFRESH_PERIOD` is always set, because `prepare` passes `includeIntraRefresh = true`, unlike what its comment says. | `Phase5Encoder.kt` `prepare`, `optionalKeysFor` | code-only | minor |
| B-161 | If the encoder rejects one optional key, all optional keys are dropped, including `KEY_LOW_LATENCY`. | `Phase5Encoder.kt` `prepare` | code-only | major |
| B-162 | Guest input opens a new LocalSocket for every event on the host UI thread, and the guest side can wait up to 500 ms for it. | `AndroidWindowContent.kt` `guestInput`, `GuestPresentationHost.java` `handleInput` | code-only | major |
| B-163 | The mouse wheel, right and middle clicks and Unicode text never reach guest apps; the Android window forwards a single touch stream and keys only. | `Phase6Window.kt` `wheel`, `AndroidWindowContent.kt` `onTouchEvent`/`key`, `GuestPresentationHost.dispatchGuestTouch` | code-only | major |
| B-164 | A refused display-first launch leaves an engine activity record behind: the record is created before `startActivity`, which then throws and returns -1. | `ActivityStack.newActivityRecord` (patch applied by `android/engine/fetch-source.sh`) | code-only | minor |
| B-165 | The audio path buffers by design: a 60 ms jitter target plus a 60 ms device top-up (a median delay of 128 ms was measured in an earlier round, not re-measured). | `pc/udreceiver/src/audio.rs` (`JITTER_TARGET_PACKETS`, device top-up) | code-only | minor |
| B-166 | If both the receiver and its lock-guard are killed, the PC stays on the lock desktop until the next `view` or `lock-recover`. | `pc/udreceiver/src/lock.rs` (`start_guard`, `cmd_guard`, journal recovery) | code-only | major |
| B-167 | Release builds run debug work: `probeGuestSignatures` runs on every moved guest activity and the engine logs `B1_SERVICE_*` lines on every service call. | `GuestPresentationHost.java` `moveAfterResume`, `B1_SERVICE` patches in `android/engine/fetch-source.sh` | code-only | minor |
| B-169 | `android/gradlew` is a custom bash script with no `gradlew.bat` and no Gradle wrapper jar, so Windows builds need Git Bash or WSL. | `android/gradlew` | code-only | minor |

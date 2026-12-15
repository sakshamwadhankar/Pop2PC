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

B-155 tried 2026-12-10, phone: tried, no gain. The waitable-object swap chain was built, the
HRESULT checked (the max-frame-latency=1 log now only prints on real success), and each frame
waited on the handle - but the interleaved A/B on the phone (p50 92.2/94.0 without vs 94.0 with)
showed no difference on a mostly-still desktop, which never queues frames ahead. Reverted; the
row stays open.

B-161 fixed 2026-12-10, phone, p50 91.6 -> 89.6 ms (within noise; this phone's encoder accepts
all keys, so the ladder is a no-op here - the win is the tested robustness on picky codecs).

B-157 fixed 2026-12-10, phone, p50 89.6 -> 91.0 ms (within noise; the still desktop no longer
reads as ABR pressure).

B-160 fixed 2026-12-10, phone, p50 91.0 -> 89.4 ms (no latency change).

B-159 fixed 2026-12-10, phone, p50 89.4 -> 90.2 ms (no latency change).

B-156 fixed 2026-12-10, phone, p50 89.7 -> 91.7 ms (no latency change).

B-158 fixed 2026-12-10, phone, p50 90.2 -> 89.7 ms (no latency change).

B-173 probed 2026-12-11, phone (2c0f6edc, USB tethering, median of 3 x 50 keys): the
`drawn>encoded` stage is the largest single stage (54.5 ms p50 of a 91.2 ms total) and now
splits into `drawn>avail` 21.3, `avail>gl` 0.3 and `gl>encoded` 33.0 ms, so the encoder's own
draw-to-output path (gl>encoded) and the composer hand-off (drawn>avail) are the targets. The
split rides the `lat` control line as two extra fields (availUs, ptsUs) taken from
System.nanoTime(); a PC that predates them still parses the six-field line. Both ends were
changed in one commit.

B-173 C1 tried 2026-12-11, phone, interleaved A/B A B A B A B (50 keys per run): a second draw
1 ms after the urgent frame (flag `flushframe`). A p50 median 96.6 ms, B p50 median 94.9 ms
(-1.7 ms, under the 3 ms bar) and gl>encoded A 34.9 vs B 34.6 ms, so it was removed; the flag
is not in the code.

B-173 C2 kept 2026-12-11, phone, interleaved A/B: `KEY_OPERATING_RATE = Short.MAX_VALUE`
(`oprate`). A p50 97.3 / 99.3 / 101.2 (median 99.3), B 86.9 / 86.6 / 89.0 (median 86.9),
-12.4 ms; gl>encoded 36.6 -> 26.3 ms. ON by default since commit `bcd559b`, `p12:oprate:0`
restores the old behaviour for a BEFORE run.

B-173 C3 and C4 skipped: avail>gl is only 0.3 ms, so neither the pacing path nor rendering
straight into the codec's input surface can win anything (removing the GL hop removes a stage
that costs 0.3 ms). Next target inside this row: `drawn>avail` ~21 ms, which is VirtualDisplay
composition - no public API shortens it; only a different capture path does.

Three confirmation runs after C2 shipped ON (phone, USB tethering, 50 keys, 3 min cooldown):
p50 80.3, 82.5 and 85.6 ms; gl>encoded 23.8, 25.6 and 27.5 ms (medians 82.5 and 25.6).

B-173 C5 tried 2026-12-11, phone, interleaved A/B A B A B A B (50 keys per run): flag `vdhz`
requests a 90 Hz VirtualDisplay (VirtualDisplayConfig.Builder.setRequestedRefreshRate(90f),
API 34+) and runs the encoder plan at 90 fps. The display really reported renderFrameRate 90.0
(dumpsys display, modeId 88) and the desktop rendered with dropped=0, but the refresh-bound
stages did not move: drawn>avail A 20.1/20.4/20.3 (median 20.3) vs B 20.9/20.3/20.7 (20.7),
dispatch>drawn A 13.6/13.4/12.3 (13.4) vs B 14.0/14.8/14.2 (14.2), gl>encoded A 26.3/27.3/24.7
(26.3) vs B 26.3/26.6/26.9 (26.6); total p50 A median 81.7 vs B median 83.9 (+2.2 ms). No gain,
so the flag stays OFF by default (`p12:vdhz:0|1` stays available for re-tests). Drag check
during a B session: the phone encoded every drawn frame (sent==draws, dropped=0) and the PC
presented every frame (decoded==presented); the fps the PC receives during a synthetic
drag peaked at ~6 fps in the VSTAT second with the drag, limited by the injected input rate,
not by the encoder.

B-175 probed 2026-12-11, phone (2c0f6edc, USB tethering), proof only, flag `directdraw` debug and
OFF. Q1: the phone draws the desktop itself with public `android.graphics.HardwareRenderer`
straight into `MediaCodec.createInputSurface()`, with no VirtualDisplay and no GL thread, and
redraws at once on a key down. Interleaved A/B A B A B A B (50 keys each; A = normal shell with
the Test window, B = directdraw): p50 A 79.9 / 78.2 / 81.4 (median 79.9) vs B 54.3 / 51.8 / 54.0
(median 54.0), -25.9 ms; p95 A median 102.7 vs B 75.4; dispatch>drawn A median 12.3 vs B 1.6 ms;
drawn>encoded A median 43.7 vs B 32.1 ms; phone CPU (top) A 23-41 % vs B 31-38 % (median sample
31 vs 34 %). The encoder's frame pts is System.nanoTime()-compatible, so the probe's
pts >= tDrawUs match works unchanged; direct mode sends the six-field `lat` line, so
drawn>encoded stays one stage. Q2: a second 800x450 OWN_CONTENT_ONLY VirtualDisplay with an
ImageReader (USAGE_GPU_SAMPLED_IMAGE) surface and an animated Presentation, composed into the
direct frame as `Bitmap.wrapHardwareBuffer` inside the RenderNode: key -> flash drawn 6.1 ms ->
image available 3.4 -> composed 2.0 -> encoded 44.8, total key -> encoded 57.2 ms p50 (10 keys);
the composed stream stayed smooth at 62-64 fps with dropped=0; memory (dumpsys meminfo) PSS
102,187 -> 111,938 kB (+9.8 MB), RSS 251,860 -> 258,036 kB. Verdict: the shell can move to direct
drawing (expected typing p50 ~54 ms, 26 ms better); content that has its own surface composes
correctly but pays ~47 ms from image to encoded, so its end-to-end typing is ~75 ms, close to
today's shell path. GPU load could not be read on this phone (kgsl busy files not readable).

B-175 follow-up probed 2026-12-12, phone (2c0f6edc, USB tethering), all flags debug and OFF.
Split of the composed `composed>encoded` stage (20-key runs): key->flash drawn 8.4 ms, drawn->
image 3.2, image->composed 1.9, composed->syncAndDraw returned 1.4, sync returned->encoded 47.7.
So the draw and its fence cost ~1.5 ms; the rest is encoder input-queue drain (about 3 frames at
60 fps), not the hardware-Bitmap upload. Fix A/B (`composecoalesce`, at most one queued image
draw): A total 62.7 vs B 62.0 ms, -0.7 ms, reverted (flag stays OFF). A second try
(`composepace`, image draws at 30 fps) cut synced->encoded 49.3 -> 28.4 ms but added a 17.9 ms
wait for the composed image and lost 6.4 ms overall (A 64.3 vs B 70.7), so it stays OFF; B also
showed one 2.1 s outlier. Encoder A/B in direct mode, 50 keys each, interleaved: `smallenc`
(1600x900) p50 A 61.0/58.1/58.0 (median 58.1) vs B 56.6/54.6/55.5 (55.5), -2.6 ms at p50 (under
the 3 ms bar) but p95 80.3 -> 68.1 and drawn>encoded 35.6 -> 32.5; kept as a flag, OFF, for the
owner's size decision. PC `--fast-input` (dedicated sender thread, TLS writes behind one mutex,
input order kept; the pipeline stops draining input in this mode): p50 A 57.3/61.0/55.5 (57.3)
vs B 57.7/57.0/58.5 (57.7), +0.4 ms; pc>phone 12.9 -> 12.1 ms, under the bar. No gain, so the
flag stays OFF; the PC-side queue was not the bottleneck on this path.

B-177 (2026-12-12, phone 2c0f6edc, USB tethering, direct mode, 50 keys per run). Part 1, why
pc>phone reads 10-12 ms: `--input-stamp` logs each key from its window-proc stamp to the TLS
write. Default run: pc>phone 9.4 ms, INPUTWAIT p50 6.8 / p90 12.8 / max 16.1, clock rtt
4309 us (RTT/2 ~2.15), offset range 120,239 us over 114+ samples, phone read-return hop p50
198 us. With `--tick-ms 1` (5 ms pipeline read tick -> 1 ms) INPUTWAIT p50 9.3, pc>phone
11.8. With `--tick-ms 1 --fast-input` INPUTWAIT 0.0 (max 0.1) but pc>phone only fell to 10.6,
and the phone's own loop after the read is ~0.2 ms. So it is not clock sync (the min-RTT
sample is used) and not mostly the PC loop: about 2-3 ms is PC-side pipeline scheduling, the
rest waits before the phone's `input.read` returns, behind the phone's own video writes. Fix
kept as an opt-in flag pair: A/B interleaved, 3 pairs: A 58.7/58.2/56.9 (median 58.2) vs B
53.8/54.9/57.2 (54.9), -3.3 ms p50; pc>phone 11.8 -> 9.4; drawn>encoded 35.3 -> 34.1.
Part 2, frames waiting in the encoder for composed windows (`directdraw:1,compose:1`): A
61.7/63.0/59.9 (61.7) vs B (`inflight1:1`) 54.7/56.0/56.3 (56.0), -5.7 ms p50; drawn>encoded
45.0 -> 33.0. Cost: composed stream 62.6-64.1 fps and 0 skipped images -> 32-37 fps with ~45 %
of images skipped (e.g. 567/686), so it stays a debug flag, OFF. `inflight2` was not needed.
Part 3, encoder keys in direct mode, 3 interleaved pairs each (A = first, B = second):
`lowlat:0` vs `1` 56.7 vs 56.5 (-0.2, drawn>encoded 34.0 -> 34.2); `prio:0` vs `1` 56.4 vs
55.5 (-0.9, drawn>encoded 32.7 -> 35.0; pair 3 dropped for packet loss, n=48/32); `slice1:1`
vs `0` 53.9 vs 54.9 (+1.0, drawn>encoded 33.3 -> 30.6). All three are under the 3 ms bar, so
no default changes: `lowlat` and `prio` stay ON, `slice1` stays OFF.

B-178 (2026-12-12, phone 2c0f6edc, USB tethering). Where the last ~8 ms of pc>phone went.
The socket the phone really uses is `com.android.org.conscrypt.Java8EngineSocket` (logged at
TLS_UP). In `common/src/main/java/org/conscrypt/ConscryptEngineSocket.java` (android16-release,
https://android.googlesource.com/platform/external/conscrypt/+/refs/heads/android16-release/common/src/main/java/org/conscrypt/ConscryptEngineSocket.java)
`SSLInputStream` has its own `readLock` and `SSLOutputStream` its own `writeLock`; each holds its
own lock around `engine.unwrap` / `engine.wrap`, so a big video write does not lock a read.
Measured on the phone (`socktrace`): video writes take 0.5-1.8 ms, 26 of 75 reads returned
within 3 ms of a write end, and the median read was 29 ms after the last write - keys are not
queued behind video. A ping to the phone during typing is 2-3 ms RTT, and `atrace sched` gives
a p4-session wake-to-run of 54 us p50, so the phone receives and wakes fast. The wait was on the
PC: the pipeline held the single TLS mutex for its whole blocking read (13.8 ms p50, 16.2 max,
while video streams), and `--fast-input`'s sender then waited 8.7 ms p50 (p90 12.7) for that
mutex. INPUTWAIT did not see this because it ends at the dequeue. Fix: `--no-block-read` makes
the pipeline read only when bytes are already queued (ChunkReader::ready peeks without
consuming); otherwise it drops the mutex and returns in 1 ms. A/B interleaved, 3 pairs, direct
mode, both arms with `--tick-ms 1 --fast-input`: A 55.6/57.1/55.8 (median 55.8) vs B
45.1/45.0/42.9 (45.0), -10.8 ms p50; pc>phone 12.0 -> 2.6; the pipeline mutex hold fell to
0.00 ms p50 and its own lock wait to 0.00 ms. Compose run with the flag: video 61.9-65.0 fps,
p50 62.0, dropped=0, so throughput did not drop. `smallchunk` (16 KiB frames, S1) was tested
first: A 57.9/55.6/58.6 vs B 53.9/56.5/53.6 in round 1 (-4.0), but every traced video write was
already <= 11 KB, and round 2 gave A 55.1 vs B 60.1, so it is noise and the flag stays OFF.
The separate-input-socket plan (S2) was not built: the lock that blocked input was the PC's,
not the phone's.

B-179 (2026-12-12, phone 2c0f6edc, USB tethering). Part 1: the input wait is gone by default.
The pipeline now waits on a byte signal from the socket reader thread (a condvar; no TLS lock
while waiting) and takes the TLS mutex only to feed rustls and to write. The fast input sender
uses the same mutex, so writes stay in order and the stream is never used by two threads at once.
Interleaved A/B, 3 pairs, direct mode, A = old path (`--legacy-input`), B = new default: p50
A 52.5/57.0/56.2 (median 56.2) vs B 51.4/51.6/51.6 (51.6), -4.6 ms; p95 70.0 vs 68.3;
pc>phone 10.7 -> 3.0 ms. New default, old path behind `--legacy-input` for one release. A single
later run measured 52.0 ms p50, so the exact p50 moves between runs; the 3-pair A/B is the number.

Part 2 (2026-12-15, same phone, USB tethering; corrected): `directshell` (debug flag, OFF)
DOES draw the real desktop. The 2026-12-12 note that the PC showed "only a plain background" was
a capture error, not a render failure: the screenshot script was DPI-unaware and saved 1536x960
of a 1920x1200 screen (125 % scaling), so it showed only the top-left of the wallpaper; the
taskbar sits at the bottom outside that crop, and that run used `-NoProbe`, so no window was
open. A DPI-aware 1920x1200 capture shows taskbar, Test window, moving shapes, typed text,
Start menu, icons, search text and text cursor all present and updating.
Steps 1-3: (1) the ImageReader listener drains the display surface ("reader drained=1" in the
phone log); a drain-off build shows the same picture, so the drain was not the cause (kept as
hygiene: it stops the display's buffer queue filling). (2) The once-per-second software Bitmap
of ShellRoot has 1,866,240 of 1,866,240 pixels different from the fill colour (bottom strip
207,360 of 207,360), and the encoded frame also has content, so the second HardwareRenderer is
not the cause; step 4 was not needed. (3) attached=true, size=1728x1080 equals want, hw=true,
children=10, rootList=true, 7 frames 1 s after up, "P6SHELL layout 1728x1080" logged: the tree
was attached, hardware accelerated and laid out.
Changes kept behind the flag: the reader is drained at once; the lat line from directshell now
uses the six-field form like directdraw (it sent 8 fields with avail=0, so drawn>avail was
nonsense); inputDraw draws inline on the UI thread instead of posting behind the traversal
barrier. `tools/latency-run.ps1` now requires both `opened Test` and `probe=on` from the same
round: the old loop stopped on probe=on after open had failed with "shell not up", so all six
A/B runs typed into no window (windows=0, keyAtFocused=0).
Interleaved A/B (A B A B A B), 3 pairs, Test window open and focused (windows=1,
keyAtFocused=96 at the end, p5text confirmed the typed text), A = directshell:0,
B = directshell:1: p50 A 85.0/83.4/81.8 (median 83.4) vs B 73.5/79.6/75.4 (median 75.4), -8.0 ms;
p95 A 101.8/99.6/104.3 (median 101.8) vs B 86.9/103.1/87.9 (median 87.9) (pair 2 p95 is worse,
pairs 1 and 3 are better); dispatch>drawn 14.8 -> 9.9 ms; drawn>avail 20.0 ms in A, n/a in B
(no SurfaceTexture stamp; drawn>encoded 48.7 ms includes render and encode); receiver fps mean
over the run 3.3 (A) vs 8.8 (B) - the desktop is static, so both are low; n=48/50 (A), 50/50
(B). `directshell` stays OFF and is debug-only.

B-179 follow-up 2026-12-16, phone (2c0f6edc, USB tethering), step 2 (key-frame check): every key
build ran the inline UI path (keyInline=40, keyPosted=0 after a 20-key run: 20 key-downs and 20
key-ups; every keydraw line reads inline=N posted=0), so the ~9 ms dispatch>drawn is not posting. It is UI-thread work before submit: key handling
(keyFlashUs 0.8-1.6 ms including the probe chip's P7Log append, keyContentUs 2.8-3.9 ms for the
EditText dispatch and flash invalidate, keyLogUs 0.7-1.2 ms for the P6SHELL key log), shell.draw
recording (recUs 1.5-2.8 ms) and createRenderRequest (prepUs 0.01-0.04 ms). The frame stamped for
the key does contain the key: keydraw logs show chip=N/N chipWhite=true and textLen grows by one
with last=a, layoutEnd==textLen and layoutMatches=true at the same draw (P5 LATSPLIT matched the
same tDrawUs). No later frame is needed, so the measured p50 is not too low.
B-179 follow-up 2026-12-16, phone, step 3 (missing ~15 ms): the suspect was right - the
Presentation still composed the full shell into shellReader on every frame. Directshell's
syncAndDraw call takes 0.3-1.6 ms (LATSPLIT syncUs), while the rest of drawn>encoded (GPU finish
+ encoder queue + encode) was 42-56 ms with the display surface attached, 31-36 ms after the
public `VirtualDisplay.setSurface(null)` detach (`shellnodisp`) and ~33-35 ms for the simple
directdraw probe. Interleaved A/B A B A B A B, 50 keys, Test window open, A=directshell:1 vs
B=directshell:1+shellnodisp: p50 75.3/70.9/74.9 (median 74.9) vs 60.4/60.7/62.6 (60.7), -14.2 ms;
p95 92.3/85.4/90.4 (90.4) vs 77.7/72.4/76.1 (76.1); drawn>encoded 49.0/47.5/47.5 (47.5) vs
36.0/38.0/38.7 (38.0); dispatch>drawn 9.0-10.8 vs 9.0-9.2; A fps 7.78 vs B 4.65 (static typing
test: the detached display no longer adds composed frames). A/B against directshell:0
(3 pairs, A=directshell:0, B=directdraw:1,directshell:1,shellnodisp:1): p50 82.9/81.6/83.1
(median 82.9) vs 65.2/64.5/63.6 (64.5); p95 93.6/99.7/100.2 (99.7) vs 79.7/78.9/74.1 (78.9);
dispatch>drawn 14.3/13.5/15.4 (14.3) vs 9.3/9.2/9.5 (9.3); drawn>encoded 51.3/49.7/51.6 (51.3) vs
38.0/38.5/38.1 (38.1); drawn>avail 19.9 in A, n/a in B; fps mean 3.30 vs 4.65. After the detach
the shell still lays out and takes input: the Test window opened and laid out after the detach,
the type-test typed 20/20 keys (text grew, chip flashed), a real PC mouse click on Start opened
the start menu (startMenu=1), a real PC key into the focused Browser committed through the IME
route (B039 route=ime ch='b' ic=br2), and reader drained=1 only (the display produced no more
frames). `shellnodisp` stays OFF by default.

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
| B-162 | Guest input opens a new LocalSocket for every event on the host UI thread, and the guest side can wait up to 500 ms for it. | `AndroidWindowContent.kt` `guestInput`, `GuestPresentationHost.java` `handleInput` | code-only | major |
| B-163 | The mouse wheel, right and middle clicks and Unicode text never reach guest apps; the Android window forwards a single touch stream and keys only. | `Phase6Window.kt` `wheel`, `AndroidWindowContent.kt` `onTouchEvent`/`key`, `GuestPresentationHost.dispatchGuestTouch` | code-only | major |
| B-164 | A refused display-first launch leaves an engine activity record behind: the record is created before `startActivity`, which then throws and returns -1. | `ActivityStack.newActivityRecord` (patch applied by `android/engine/fetch-source.sh`) | code-only | minor |
| B-165 | The audio path buffers by design: a 60 ms jitter target plus a 60 ms device top-up (a median delay of 128 ms was measured in an earlier round, not re-measured). | `pc/udreceiver/src/audio.rs` (`JITTER_TARGET_PACKETS`, device top-up) | code-only | minor |
| B-166 | If both the receiver and its lock-guard are killed, the PC stays on the lock desktop until the next `view` or `lock-recover`. | `pc/udreceiver/src/lock.rs` (`start_guard`, `cmd_guard`, journal recovery) | code-only | major |
| B-167 | Release builds run debug work: `probeGuestSignatures` runs on every moved guest activity and the engine logs `B1_SERVICE_*` lines on every service call. | `GuestPresentationHost.java` `moveAfterResume`, `B1_SERVICE` patches in `android/engine/fetch-source.sh` | code-only | minor |
| B-169 | `android/gradlew` is a custom bash script with no `gradlew.bat` and no Gradle wrapper jar, so Windows builds need Git Bash or WSL. | `android/gradlew` | code-only | minor |
| B-175 | Direct-draw proof (debug, `directdraw` OFF): drawing with HardwareRenderer into the encoder input surface cuts typing p50 79.9 -> 54.0 ms (dispatch>drawn 12.3 -> 1.6, drawn>encoded 43.7 -> 32.1). A composed ImageReader surface works but adds ~47 ms image->encoded (key->encoded 57.2 ms, composed stream 62-64 fps, +9.8 MB PSS); follow-up: the draw/fence is only 1.5 ms, encoder queue drain is ~48 ms, coalescing -0.7 ms (OFF), 30 fps pacing loses 6.4 ms (OFF), 1600x900 -2.6 ms p50 / -12 ms p95 (flag OFF), PC `--fast-input` +0.4 ms (OFF). | `android/app/.../DirectProbe.kt` (`DirectProbeRenderer`, `ComposedProbeView`), `Phase5Encoder.kt` (`directMode`), `Phase5Session.kt` (`enableVideo`, `startComposeProbe`, `logQ2`), `Phase12Tuning.kt` | phone | minor |
| B-179 | Part 1 (fixed): input left by default at once, typing p50 56.2 -> 51.6 ms, p95 70.0 -> 68.3, pc>phone 10.7 -> 3.0. Part 2 (fixed, flag OFF): `directshell` draws the real shell; the earlier "plain background" was a DPI-unaware 1536x960 crop of a 1920x1200 screen. A/B 3 pairs, Test window focused: p50 83.4 -> 75.4 ms (median), p95 101.8 -> 87.9, dispatch>drawn 14.8 -> 9.9; drawn>avail 20.0 -> n/a (no stamp), drawn>encoded 48.7 ms. Reader drain, inline input draw and the 6-field lat line are behind the flag. Follow-up: the key frame holds the probe chip and the typed letter; the ~15 ms gap was the Presentation composing the shell a second time; detaching its surface (`shellnodisp`, OFF) cuts p50 82.9 -> 64.5 and p95 99.7 -> 78.9 vs directshell:0 (drawn>encoded 51.3 -> 38.1). | `android/app/.../DirectShell.kt` (`DirectShellRenderer`), `Phase5Session.kt` (`startDirectShell`, `directLatLine`), `Phase12Tuning.kt` (`shelldiag`, `shellnodisp`), `Phase6Shell.kt` (`debugFrameState`), `tools/latency-run.ps1` (open+probe check) | phone | minor |
| B-180 | The Test window's default size (1209x716) clips its EditText: the field sits at y=620 with height 220 inside a content area about 680 high, so only its top 65 px shows and typed text is invisible (p5text still reads it) until the window is maximized. | `ShellRoot.openApp` default rect in `Phase6Shell.kt`, `TestDesktop.edit` in `Phase5Desktop.kt` | phone | minor |
| B-181 | With `directshell:1`, every key-up also calls `inputDraw()` and submits a full-frame draw plus one encoded frame (the keydraw log shows an extra inline draw ~370 ms after each key-down with chipWhite=false; recUs ~0.1-0.2 ms). Observed on the phone; not fixed. | `Phase5Desktop.key` (`onInputDispatched` after key-up), `DirectShell.kt` (`inputDraw`) | phone | minor |
| B-178 | The ~8 ms left on pc>phone is the PC, not the phone: the pipeline held the one TLS mutex for its whole blocking read (13.8 ms p50 with video on), so a key written by `--fast-input` waited 8.7 ms p50 for that mutex. `--no-block-read` (read only when bytes are already queued) drops pc>phone 12.0 -> 2.6 ms and typing p50 55.8 -> 45.0 ms; video stays ~62 fps with 0 dropped. Conscrypt's `Java8EngineSocket` uses separate `readLock`/`writeLock`, so a video write does not block a read. | `pc/udreceiver/src/view.rs` (`pipeline_loop`, INPUTLOCK/PIPEREAD probes), `pc/udreceiver/src/session.rs` (`ChunkReader::ready`), `android/app/.../Phase4LinkService.kt` (`sock=` log, read trace), `Phase12Tuning.kt` (`smallchunk`, `socktrace`) | phone | minor |
| B-177 | pc>phone (10-12 ms) is not a clock-sync error: about 2-3 ms is the PC pipeline read tick and the rest waits before the phone's input read returns, behind the phone's video writes. `--tick-ms 1 --fast-input` gains 3.3 ms p50 (58.2 -> 54.9) and `inflight1` in direct+compose mode gains 5.7 ms (61.7 -> 56.0, drawn>encoded 45.0 -> 33.0) but drops composed fps to 32-37 and skips ~45 % of animation frames, so it stays OFF. The three encoder-key A/Bs (`lowlat`, `prio`, `slice1`) each moved p50 by less than 1.1 ms; defaults unchanged. | `pc/udreceiver/src/view.rs` (`pipeline_loop`, `flush_input`, `INPUTWAITSUMMARY`), `pc/udreceiver/src/phase5.rs` (`offset_range_us`), `android/app/.../DirectProbe.kt` (`inflight`, `onEncoderOutput`, `scheduleInflightGuard`), `Phase12Tuning.kt` (`inflightLimit`) | phone | minor |
| B-173 | Typing latency concentrates in `drawn>encoded` (54.5 ms p50, the biggest of the six stages); its split is drawn>avail 21.3, avail>gl 0.3, gl>encoded 33.0 ms. Fixed in part by `oprate` (p50 99.3 -> 86.9 ms). C5 (`vdhz`, 90 Hz VirtualDisplay + 90 fps encode) reached a real 90 Hz display but did not move drawn>avail or dispatch>drawn (p50 +2.2 ms); the remaining target is drawn>avail ~21 ms (VirtualDisplay composition, no public API shortens it). | `android/app/.../Phase5Encoder.kt` (`drawFrame`, `outputLoop`), `Phase5Desktop.kt` (`createDisplay`), `Phase5Session.kt` (`sendLatency`), `pc/udreceiver/src/view.rs` (`parse_lat_report`, `LatReport::stages`) | phone | minor |

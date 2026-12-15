# tools/latency-run.ps1 - one repeatable typing-latency run against the real phone.
#
# What it does, in this order (a run is only comparable if the order never changes):
#   1. (re)installs the debug APK with adb;
#   2. starts the app's link service (adb broadcast, no app UI needed);
#   3. starts `udreceiver view --no-lock --type-test <n>` in the background;
#   4. once the desktop is up, opens the Test window and arms the p6 probe chip, so every
#      typed key makes a flash the phone can time;
#   5. waits for the receiver to exit and prints the LATSUMMARY line it wrote.
#
# The log stays in $env:TEMP and is never written into the repository.
#
# Usage (Git Bash or PowerShell):
#   powershell -ExecutionPolicy Bypass -File tools/latency-run.ps1 -Keys 50
#   powershell -ExecutionPolicy Bypass -File tools/latency-run.ps1 -Keys 50 -Addr 10.47.20.149:47600
#
# If `-Addr auto` does not find the phone over USB tethering, take the tethering address
# from `adb shell ip -4 addr` (the rndis/`usb0` interface) and pass it with -Addr.

param(
    [int]$Keys = 50,
    [string]$Addr = "auto",
    [string]$Serial = "2c0f6edc",
    [switch]$NoInstall,
    [switch]$KeepStayOn,
    # B-173: a Phase12Tuning switch for this run, e.g. "oprate:1". It must be
    # set before the encoder is configured, which happens on the PC's video-on, so this is
    # sent right before the receiver starts. Empty means today's behaviour.
    [string]$P12 = "",
    # B-175: directdraw has no shell and no flash chip to arm, and the retry loop clears
    # logcat every round. Skip the Test-window/arming step for those runs.
    [switch]$NoProbe,
    # B-176 Part 3: extra receiver arguments, e.g. "--fast-input".
    [string]$RecvArgs = ""
)

$ErrorActionPreference = "Stop"

$repo = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $repo "android\app\build\outputs\apk\debug\app-arm64-v8a-debug.apk"
$exe = Join-Path $repo "pc\target\release\udreceiver.exe"
if (-not (Test-Path $exe)) { $exe = Join-Path $repo "pc\target\debug\udreceiver.exe" }
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$log = Join-Path $env:TEMP "udreceiver-typetest-$stamp.log"
$errLog = Join-Path $env:TEMP "udreceiver-typetest-$stamp.err.txt"

function Invoke-Adb([string[]]$AdbArgs) {
    # B-170: this was `function Adb` calling `& adb`. PowerShell resolves function names
    # case-insensitively and before PATH executables, so `& adb` called THIS function again
    # and every run died with CallDepthOverflow on the first adb call, before measuring.
    # B-172: with $ErrorActionPreference = 'Stop', Windows PowerShell 5.1 turns the FIRST
    # stderr line of a native command under 2>&1 into a terminating error; some adb
    # subcommands (monkey) write legitimate output to stderr. Relax the preference around
    # the call so stderr is captured instead of killing the run.
    $eap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        return (& adb.exe -s $Serial @AdbArgs 2>&1 | Out-String)
    } finally {
        $ErrorActionPreference = $eap
    }
}

function Broadcast([string]$Extra, [string]$Value) {
    Invoke-Adb @("shell", "am", "broadcast", "-n", "dev.unifieddesktop.app/.HarnessReceiver",
          "--es", $Extra, $Value)
}

Write-Host "== phone $Serial"
$stayOld = (Invoke-Adb @("shell", "settings", "get", "global", "stay_on_while_plugged_in")).Trim()
Write-Host "stay_on_while_plugged_in was $stayOld"
Invoke-Adb @("shell", "svc", "power", "stayon", "usb") | Out-Null

if (-not $NoInstall) {
    Write-Host "== install $apk"
    $install = Invoke-Adb @("install", "-r", $apk)
    if ($install -notmatch "Success") { Write-Host $install; throw "adb install failed" }
}

Write-Host "== fresh app process + link service"
Invoke-Adb @("shell", "am", "force-stop", "dev.unifieddesktop.app") | Out-Null
Start-Sleep -Milliseconds 800
# B-171: a link-start broadcast to a freshly force-stopped app crashed it: the receiver's
# startForegroundService() threw ForegroundServiceStartNotAllowedException (mAllowStartForeground
# false - the app is in the background on Android 12+), and the shell cannot start the
# non-exported service directly either ("Requires permission not exported from uid"). Bringing
# the app's exported launcher activity (HomeActivity) up for a moment puts the process in the
# foreground, which restores its right to start the FGS from the broadcast.
Invoke-Adb @("shell", "monkey", "-p", "dev.unifieddesktop.app",
             "-c", "android.intent.category.LAUNCHER", "1") | Out-Null
Start-Sleep -Milliseconds 1200
Broadcast "phase11x" "link-start" | Out-Null
Start-Sleep -Seconds 2

if ($P12 -ne "") {
    Write-Host "== p12 flag $P12"
    foreach ($one in $P12.Split(",")) {
        if ($one -ne "") { Broadcast "phase4x" "p12:$($one.Trim())" | Out-Null }
    }
    Start-Sleep -Milliseconds 300
}

Write-Host "== udreceiver view --addr $Addr --no-lock --type-test $Keys  -> $log"
# PowerShell variable names are case-insensitive: the param is $RecvArgs, so this local
# must not be called $recvArgs or it would overwrite the parameter and duplicate the args.
$argList = @("view", "--addr", $Addr, "--no-lock", "--type-test", "$Keys")
if ($RecvArgs -ne "") { $argList += $RecvArgs.Split(" ") }
$recv = Start-Process -FilePath $exe `
    -ArgumentList $argList `
    -RedirectStandardOutput $log -RedirectStandardError $errLog -PassThru

# The probe needs the live shell, which only exists once the video session is up, and the
# type test starts typing 500 ms after the first frame. So: open the Test window and arm the
# chip as soon as the desktop answers, retrying until it does.
$armed = $NoProbe
$deadline = (Get-Date).AddSeconds(90)
while (-not $NoProbe -and (Get-Date) -lt $deadline -and -not $recv.HasExited) {
    # B-179 fix: logcat is cleared FIRST, so both answers below belong to this round. The loop
    # used to clear it after the open, and stop as soon as probe=on matched; when the shell
    # came up between the two broadcasts, open failed ("shell not up") but probe succeeded,
    # so the loop stopped with no Test window open and typing went to no view (all six A/B
    # runs had windows=0, keyAtFocused=0). Now both answers must match.
    Invoke-Adb @("logcat", "-c") | Out-Null
    $open = Broadcast "phase4x" "p6:open:test"
    Start-Sleep -Milliseconds 300
    # `am broadcast` prints no receiver data, so the harness answer never comes back through
    # the shell: it only appears in logcat as "P6DISPATCH answer=probe=on ...". Detect the
    # arming there. The command carries no space on purpose - PowerShell 5.1 drops the
    # second half of an --es value at the space - and `probe-chip` with no argument arms the
    # chip (Phase6Dispatch.ProbeCommands.chipOn: anything but "off").
    Broadcast "phase4x" "p6:probe-chip" | Out-Null
    Start-Sleep -Milliseconds 300
    $lc = Invoke-Adb @("logcat", "-d")
    if (($lc -match "P6DISPATCH answer=probe=on") -and ($lc -match "P6DISPATCH answer=opened Test")) {
        $armed = $true; break
    }
    Start-Sleep -Milliseconds 700
}
if (-not $armed) { Write-Host "WARNING: probe chip never armed (no live desktop?)" }
if ($NoProbe) { Write-Host "== probe arming skipped (-NoProbe)" }

if (-not $recv.HasExited) {
    if (-not $recv.WaitForExit(300000)) {
        Write-Host "WARNING: receiver still running after 300 s, stopping it"
        Stop-Process -Id $recv.Id -Force
    }
}

if (-not $KeepStayOn) {
    Invoke-Adb @("shell", "settings", "put", "global", "stay_on_while_plugged_in", $stayOld) | Out-Null
}

Write-Host "== receiver exit code $($recv.ExitCode)"
$summary = Select-String -Path $log -Pattern "LATSUMMARY" | Select-Object -Last 1
if ($summary) {
    Write-Host $summary.Line
} else {
    Write-Host "NO LATSUMMARY in $log"
    Get-Content $log -Tail 15 | Write-Host
}
Write-Host "log: $log"
Write-Host "err: $errLog"
exit $(if ($summary) { 0 } else { 1 })

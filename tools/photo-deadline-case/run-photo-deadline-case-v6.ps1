# Photo deadline late-callback case driver (v6, GPU-A).
#
# v6 change vs v5: the function parameter [int]$Pid (Get-CameraserverStatus /
# Send-ContFallback) collided with PowerShell's automatic $PID variable and
# stopped execution on Windows. It is renamed to $CamPid (also kept visually
# distinct from the script-level $cameraPid, because PowerShell variable names
# are case-insensitive). All other logic is identical to v5.
#
# Method (fixed by the Claude audit): NEVER stop the app process. The app and its
# deadline timer keep running. Only the camera side is delayed: this script uses
# adb root to SIGSTOP the cameraserver process, so the still-capture result is
# delivered late while the app's photo deadline fires on schedule.
#
# Trigger placement (see README v6 for the proof): capture() cannot be preceded by
# the stop - its preparation phase needs the camera stack and is guarded by the
# control deadline, so a pre-capture stop either lets the capture through too fast
# (short hold) or aborts it with CAPTURE_PREPARATION_FAILED (long hold). The stop
# is therefore sent the moment CAPTURE_PREPARATION_ACK appears (the last observable
# point before the deadline is armed and takePicture is issued), through a root
# shell that was opened in advance. The test selects the longest shutter (1s), so
# the still request stays in flight in the camera stack for ~1s+ and the deadline
# budget is 5,002ms by the product's own formula.
#
# Exit codes: 0 = PASS, 1 = FAIL (product-side), 2 = METHOD_INVALID / environment.
# SIGCONT is guaranteed by try/finally: whatever happens after the stop, the
# script resumes cameraserver and then verifies the camera service recovered.

param(
    [string]$Serial = "",
    [int]$HoldMarginMs = 3000,
    [int]$ReadyTimeoutSeconds = 600,
    [int]$AckTimeoutSeconds = 120,
    [int]$FinishTimeoutSeconds = 600,
    [string]$OutDir = "$PSScriptRoot\photo-deadline-case-v6-output"
)

$ErrorActionPreference = "Stop"

$testClass = "dev.cinematic.p0.PhotoDeadlineLateCallbackTest"
$package = "dev.cinematic.p0"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$hostLogPath = Join-Path $OutDir "host-log.txt"
$instrumentPath = Join-Path $OutDir "instrument.txt"
$streamPath = Join-Path $OutDir "logcat-stream.txt"
$streamErrPath = Join-Path $OutDir "logcat-stream-error.txt"

function Write-HostLog([string]$Message) {
    $line = "{0} {1}" -f (Get-Date -Format "yyyy-MM-dd HH:mm:ss.fff"), $Message
    Write-Host $line
    Add-Content -LiteralPath $hostLogPath -Value $line -Encoding UTF8
}

function Read-SharedText([string]$Path) {
    if (-not (Test-Path $Path)) { return "" }
    try {
        $fs = [System.IO.File]::Open($Path, 'Open', 'Read', 'ReadWrite')
        try {
            $sr = New-Object System.IO.StreamReader($fs)
            try { return $sr.ReadToEnd() } finally { $sr.Dispose() }
        } finally { $fs.Dispose() }
    } catch { return "" }
}

$adbPath = (Get-Command adb).Source
$adbBase = @()
if ($Serial) { $adbBase = @("-s", $Serial) }

function Invoke-Adb([string[]]$Arguments, [int]$TimeoutSeconds = 60) {
    $all = $adbBase + $Arguments
    $out = & $adbPath @all 2>&1
    return ($out | Out-String)
}

function Get-CameraserverStatus([int]$CamPid) {
    # Returns @{ Exists=bool; State=string } for /proc/<pid>/status.
    try {
        $text = Invoke-Adb @("shell", "cat", "/proc/$CamPid/status") 15
        if ($text -match "State:\s+(\S+)") { return @{ Exists = $true; State = $Matches[1] } }
        return @{ Exists = $false; State = "" }
    } catch { return @{ Exists = $false; State = "" } }
}

Write-HostLog "=== photo deadline case v6 (cameraserver stop) ==="
Write-HostLog ("adb: " + $adbPath + " serial: " + $(if ($Serial) { $Serial } else { "(default)" }))

# ---------------------------------------------------------------- preflight
# The method needs a userdebug-class image. If adb root is unavailable (e.g. a
# Google Play system image), do NOT launch anything: report METHOD_INVALID.
$rootOut = ""
try { $rootOut = Invoke-Adb @("root") 30 } catch { $rootOut = "$_" }
Write-HostLog ("adb root: " + ($rootOut -replace "\s+", " ").Trim())
if ($rootOut -match "cannot run as root") {
    Write-HostLog "RESULT METHOD_INVALID: adb root is not available on this image (production build). Not launching."
    exit 2
}
try { [void](Invoke-Adb @("wait-for-device") 60) } catch { }
$idOut = Invoke-Adb @("shell", "id") 30
Write-HostLog ("shell id: " + ($idOut -replace "\s+", " ").Trim())
if ($idOut -notmatch "uid=0") {
    Write-HostLog "RESULT METHOD_INVALID: shell is not uid=0 after adb root. Not launching."
    exit 2
}
$buildType = (Invoke-Adb @("shell", "getprop", "ro.build.type") 15).Trim()
$fingerprint = (Invoke-Adb @("shell", "getprop", "ro.build.fingerprint") 15).Trim()
Write-HostLog "build.type: $buildType"
Write-HostLog "build.fingerprint: $fingerprint"

$pidText = (Invoke-Adb @("shell", "pidof", "cameraserver") 15).Trim()
$cameraPid = 0
if ($pidText -match "(\d+)") { $cameraPid = [int]$Matches[1] }
if ($cameraPid -le 0) {
    Write-HostLog "RESULT METHOD_INVALID: cameraserver pid not found. Not launching."
    exit 2
}
Write-HostLog "cameraserver pid: $cameraPid"
$st0 = Get-CameraserverStatus $cameraPid
Write-HostLog ("cameraserver state before: exists=" + $st0.Exists + " state=" + $st0.State)

[void](Invoke-Adb @("shell", "setprop", "debug.p0.deadline.go", "0") 15)

# ---------------------------------------------------------------- streaming logcat
if (Test-Path $streamPath) { Remove-Item $streamPath -Force }
$logcatArgs = $adbBase + @("logcat", "-s", "CinematicP0")
$logcatProc = Start-Process -FilePath $adbPath -ArgumentList $logcatArgs `
    -RedirectStandardOutput $streamPath -RedirectStandardError $streamErrPath `
    -PassThru -WindowStyle Hidden
Write-HostLog ("logcat stream started (pid " + $logcatProc.Id + ")")

# ---------------------------------------------------------------- instrument
$instrumentArgs = $adbBase + @(
    "shell", "am", "instrument", "-w",
    "-e", "photoDeadlineCase", "true",
    "-e", "class", $testClass,
    "$package.test/androidx.test.runner.AndroidJUnitRunner"
)
$instrumentProc = Start-Process -FilePath $adbPath -ArgumentList $instrumentArgs `
    -RedirectStandardOutput $instrumentPath -RedirectStandardError (Join-Path $OutDir "instrument-error.txt") `
    -PassThru -WindowStyle Hidden
Write-HostLog ("instrument started (pid " + $instrumentProc.Id + ")")

$shellProc = $null
$stopSent = $false
$contConfirmed = $false
$pidChanged = $false
$stopDispatchTime = $null
$stopConfirmedTime = $null
$issuedSeenTime = $null
$unknownSeenTime = $null
$fileCallbackSeenTime = $null
$budgetFloorMs = 3002

function Send-ContFallback([int]$CamPid) {
    for ($i = 1; $i -le 3; $i++) {
        try { [void](Invoke-Adb @("shell", "kill", "-CONT", "$CamPid") 15) } catch { }
        Start-Sleep -Milliseconds 300
        $s = Get-CameraserverStatus $CamPid
        if ($s.Exists -and $s.State -ne "T") { return $true }
        if (-not $s.Exists) { return $false }
    }
    return $false
}

try {
    # ------------------------------------------------------------ wait READY
    $readyDeadline = (Get-Date).AddSeconds($ReadyTimeoutSeconds)
    $readyFound = $false
    while ((Get-Date) -lt $readyDeadline) {
        $text = Read-SharedText $streamPath
        if ($text -match "PHOTO_DEADLINE_CASE_READY") {
            if ($text -match "budgetFloorMs=(\d+)") { $budgetFloorMs = [int]$Matches[1] }
            $readyFound = $true
            break
        }
        if ($instrumentProc.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    if (-not $readyFound) {
        Write-HostLog "READY marker not seen; instrument output decides the verdict."
        $instrumentProc.WaitForExit($FinishTimeoutSeconds * 1000) | Out-Null
        throw "no-ready"
    }
    Write-HostLog "READY seen; budgetFloorMs=$budgetFloorMs"

    # ------------------------------------------------------------ persistent root shell
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $adbPath
    $psi.Arguments = (($adbBase + @("shell")) -join " ")
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $shellProc = New-Object System.Diagnostics.Process
    $shellProc.StartInfo = $psi
    [void]$shellProc.Start()
    $shellProc.BeginOutputReadLine()
    $shellProc.BeginErrorReadLine()
    Write-HostLog "persistent root shell opened"

    # ------------------------------------------------------------ GO
    [void](Invoke-Adb @("shell", "setprop", "debug.p0.deadline.go", "1") 15)
    Write-HostLog "GO property set; waiting for CAPTURE_PREPARATION_ACK"

    # ------------------------------------------------------------ wait ACK, then STOP
    $ackDeadline = (Get-Date).AddSeconds($AckTimeoutSeconds)
    $ackFound = $false
    while ((Get-Date) -lt $ackDeadline) {
        $text = Read-SharedText $streamPath
        if ($text -match "CAPTURE_PREPARATION_ACK") { $ackFound = $true; break }
        if ($instrumentProc.HasExited) { break }
        Start-Sleep -Milliseconds 50
    }
    if (-not $ackFound) {
        Write-HostLog "CAPTURE_PREPARATION_ACK not seen; no stop was sent."
        $instrumentProc.WaitForExit($FinishTimeoutSeconds * 1000) | Out-Null
        throw "no-ack"
    }

    try {
        $shellProc.StandardInput.WriteLine("kill -STOP $cameraPid")
        $shellProc.StandardInput.Flush()
        $stopSent = $true
        $stopDispatchTime = Get-Date
        Write-HostLog "SIGSTOP dispatched to cameraserver pid $cameraPid"

        # Confirm the process is actually stopped (state T).
        $confirmDeadline = (Get-Date).AddSeconds(5)
        while ((Get-Date) -lt $confirmDeadline) {
            $s = Get-CameraserverStatus $cameraPid
            if ($s.Exists -and $s.State -eq "T") { $stopConfirmedTime = Get-Date; break }
            if (-not $s.Exists) { $pidChanged = $true; break }
            Start-Sleep -Milliseconds 50
        }
        if ($stopConfirmedTime) {
            Write-HostLog ("SIGSTOP confirmed (state T) at " + $stopConfirmedTime.ToString("HH:mm:ss.fff"))
        } else {
            Write-HostLog "WARNING: SIGSTOP not confirmed within 5s (pidChanged=$pidChanged)"
        }

        # ------------------------------------------------------------ hold until the deadline has fired
        $contAt = $stopDispatchTime.AddMilliseconds($budgetFloorMs + $HoldMarginMs)
        Write-HostLog ("holding; SIGCONT scheduled at " + $contAt.ToString("HH:mm:ss.fff"))
        while ((Get-Date) -lt $contAt) {
            $text = Read-SharedText $streamPath
            if (-not $issuedSeenTime -and $text -match "CAPTURE_SINGLE_ISSUED") { $issuedSeenTime = Get-Date }
            if (-not $unknownSeenTime -and $text -match "CAPTURE_RESULT_UNKNOWN") { $unknownSeenTime = Get-Date }
            if (-not $fileCallbackSeenTime -and $text -match "CAPTURE_FILE_CALLBACK") { $fileCallbackSeenTime = Get-Date }
            $s = Get-CameraserverStatus $cameraPid
            if (-not $s.Exists) {
                if (-not $pidChanged) { Write-HostLog "cameraserver pid vanished during hold (watchdog kill suspected)" }
                $pidChanged = $true
            }
            Start-Sleep -Milliseconds 100
        }
        $text = Read-SharedText $streamPath
        if (-not $issuedSeenTime -and $text -match "CAPTURE_SINGLE_ISSUED") { $issuedSeenTime = Get-Date }
        if (-not $unknownSeenTime -and $text -match "CAPTURE_RESULT_UNKNOWN") { $unknownSeenTime = Get-Date }
        if (-not $fileCallbackSeenTime -and $text -match "CAPTURE_FILE_CALLBACK") { $fileCallbackSeenTime = Get-Date }
        Write-HostLog ("markers during hold: issued=" + $issuedSeenTime + " unknown=" + $unknownSeenTime + " fileCallback=" + $fileCallbackSeenTime)
    } finally {
        # ------------------------------------------------------------ SIGCONT is guaranteed here
        if ($stopSent -and -not $contConfirmed) {
            try {
                $shellProc.StandardInput.WriteLine("kill -CONT $cameraPid")
                $shellProc.StandardInput.Flush()
                Write-HostLog "SIGCONT dispatched via persistent shell"
            } catch { Write-HostLog "SIGCONT via persistent shell failed: $_" }
            $verifyDeadline = (Get-Date).AddSeconds(3)
            while ((Get-Date) -lt $verifyDeadline) {
                $s = Get-CameraserverStatus $cameraPid
                if ($s.Exists -and $s.State -ne "T") { $contConfirmed = $true; break }
                if (-not $s.Exists) { $pidChanged = $true; break }
                Start-Sleep -Milliseconds 100
            }
            if (-not $contConfirmed -and -not $pidChanged) {
                Write-HostLog "SIGCONT not confirmed; falling back to fresh adb shell kill -CONT"
                $contConfirmed = Send-ContFallback $cameraPid
            }
            Write-HostLog "SIGCONT confirmed: $contConfirmed (pidChanged=$pidChanged)"
        }
    }

    $instrumentProc.WaitForExit($FinishTimeoutSeconds * 1000) | Out-Null
    Write-HostLog "instrument finished"
} catch {
    Write-HostLog ("driver exception: " + $_.Exception.Message)
    if ($stopSent -and -not $contConfirmed) {
        Write-HostLog "emergency SIGCONT attempt from catch block"
        $contConfirmed = Send-ContFallback $cameraPid
        Write-HostLog "emergency SIGCONT confirmed: $contConfirmed"
    }
    if (-not $instrumentProc.HasExited) {
        $instrumentProc.WaitForExit($FinishTimeoutSeconds * 1000) | Out-Null
    }
} finally {
    try { [void](Invoke-Adb @("shell", "setprop", "debug.p0.deadline.go", "0") 15) } catch { }
    if ($shellProc -and -not $shellProc.HasExited) {
        try { $shellProc.StandardInput.Close() } catch { }
        try { $shellProc.Kill() } catch { }
    }
    if ($logcatProc -and -not $logcatProc.HasExited) { try { $logcatProc.Kill() } catch { } }
}

# ---------------------------------------------------------------- camera recovery check
Start-Sleep -Seconds 2
$stEnd = Get-CameraserverStatus $cameraPid
$serviceCheck = ""
try { $serviceCheck = Invoke-Adb @("shell", "service", "check", "media.camera") 20 } catch { $serviceCheck = "$_" }
$dumpHead = ""
try { $dumpHead = Invoke-Adb @("shell", "dumpsys", "media.camera") 30 } catch { $dumpHead = "$_" }
$serviceResponsive = ($serviceCheck -match "found") -and ($dumpHead.Length -gt 0) -and ($dumpHead -notmatch "Can't find service")
$recoveryOk = ($stEnd.Exists -and $stEnd.State -ne "T" -and $serviceResponsive)
Write-HostLog ("recovery: pid exists=" + $stEnd.Exists + " state=" + $stEnd.State +
    " serviceCheck=" + ($serviceCheck -replace "\s+", " ").Trim() +
    " dumpsysBytes=" + $dumpHead.Length + " recoveryOk=" + $recoveryOk)

# ---------------------------------------------------------------- evidence dumps
try { Set-Content -LiteralPath (Join-Path $OutDir "logcat-cinematic.txt") -Value (Invoke-Adb @("logcat", "-d", "-s", "CinematicP0") 60) -Encoding UTF8 } catch { }
try { Set-Content -LiteralPath (Join-Path $OutDir "logcat-full.txt") -Value (Invoke-Adb @("logcat", "-d") 60) -Encoding UTF8 } catch { }

# ---------------------------------------------------------------- cross-check verdict
$instrumentText = Read-SharedText $instrumentPath
$logText = Read-SharedText (Join-Path $OutDir "logcat-cinematic.txt")
if (-not $logText) { $logText = Read-SharedText $streamPath }

$testOk = $instrumentText -match "OK \(1 test\)"
$unknownCount = ([regex]::Matches($logText, "CAPTURE_RESULT_UNKNOWN")).Count
$issuedAt = $logText.IndexOf("CAPTURE_SINGLE_ISSUED")
$unknownAt = $logText.IndexOf("CAPTURE_RESULT_UNKNOWN")
$fileCallbackAt = $logText.IndexOf("CAPTURE_FILE_CALLBACK")
$completeAt = $logText.IndexOf("CAPTURE_COMPLETE")
$orderOk = ($issuedAt -ge 0 -and $issuedAt -lt $unknownAt -and $unknownAt -lt $fileCallbackAt -and $fileCallbackAt -lt $completeAt)
$lateError = ($logText -match "CAPTURE_LATE_ERROR") -or ($logText -match "CAPTURE_LATE_CALLBACK_ERROR")
$savedOk = $false
foreach ($line in ($logText -split "`n")) { if ($line -match "SAVED" -and $line -match "uri=") { $savedOk = $true } }
$prepFailed = $logText -match "CAPTURE_PREPARATION_FAILED"
$stopMissed = ($fileCallbackSeenTime -ne $null -and $stopConfirmedTime -ne $null -and $fileCallbackSeenTime -lt $stopConfirmedTime)

Write-HostLog ("cross-check: testOk=" + $testOk + " unknownCount=" + $unknownCount + " orderOk=" + $orderOk +
    " lateError=" + $lateError + " savedOk=" + $savedOk + " prepFailed=" + $prepFailed +
    " stopMissed=" + $stopMissed + " pidChanged=" + $pidChanged + " recoveryOk=" + $recoveryOk)

if ($testOk -and $unknownCount -eq 1 -and $orderOk -and -not $lateError -and $savedOk -and -not $prepFailed -and -not $stopMissed -and -not $pidChanged -and $recoveryOk) {
    Write-HostLog "RESULT PASS"
    exit 0
}
if ($prepFailed -or $stopMissed -or $pidChanged -or -not $recoveryOk) {
    Write-HostLog "RESULT METHOD_INVALID (see host-log: the stop did not land in flight, the preparation was aborted, the camera process restarted, or the camera did not recover)"
    exit 2
}
Write-HostLog "RESULT FAIL (the capture ran under a confirmed in-flight stop but the deadline chain is wrong on the product side)"
exit 1

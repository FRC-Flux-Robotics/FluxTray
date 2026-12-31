<#
.SYNOPSIS
  Idempotent Windows Driver Station preflight check and repair for FRC Team 10413 (FLUX Robotics).
.DESCRIPTION
  Runs structured REQUIRED vs OPTIONAL laptop checks with specific fixes and targeted retry of
  failed checks (-OnlyChecks "java,ssh"). Routine updates and repairs need no source checkout or
  Git; pass -IncludeSourceCheckout for developer clone/update of Flux-RoboRIO-2027 and Gradle
  warm-up (unless -SkipGradleWarm). Missing Java never aborts before emitting a sanitized
  shareable report readable outside FluxTray. Compatible with Windows PowerShell 5.1.
#>
[CmdletBinding()]
param(
  [string]$HubDir = "G:\My Drive\FLUX-10413-Hub",
  [string]$InstallDir = "C:\Flux10413",
  [string]$RepoUrl = "https://github.com/FRC-Flux-Robotics/Flux-RoboRIO-2027.git",
  [string]$RobotId = "CHASSIS_3",
  [string]$RobotHost = "172.22.11.2",
  [string]$StateDir = (Join-Path $env:USERPROFILE ".fluxtray"),
  [switch]$SkipGradleWarm,
  [switch]$IncludeSourceCheckout,
  [switch]$CheckOnly,
  [switch]$PreferHub,
  [string]$OnlyChecks = "",
  [string]$FailedChecksFile = "",
  [string]$ReportPointerFile = "",
  [string]$ShareReportPath = ""
)

$ErrorActionPreference = "Stop"
$scriptRootDir = if (-not [string]::IsNullOrWhiteSpace($PSScriptRoot)) { $PSScriptRoot } else { (Get-Location).Path }
$warnings = New-Object System.Collections.Generic.List[string]
$attemptEvents = New-Object System.Collections.Generic.List[string]
$checkResults = New-Object System.Collections.Generic.List[object]
$attemptSaved = $true
$attemptFinished = $false
$attemptResult = "IN_PROGRESS"
$attemptExitCode = ""
$attemptSummary = "Starting laptop check"
$attemptStartedIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
$attemptStartedMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$attemptProcStartMs = [long]0
try {
  $procStartUtc = (Get-Process -Id $PID).StartTime.ToUniversalTime()
  $attemptProcStartMs = ([DateTimeOffset]$procStartUtc).ToUnixTimeMilliseconds()
} catch {
  $attemptProcStartMs = [long]0
}
$attemptId = "{0}_LAPTOP_SETUP_{1}_{2}" -f (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmss-fff"), $PID, ([Guid]::NewGuid().ToString("N").Substring(0, 8))
$attemptsRoot = Join-Path $StateDir "attempts"
$attemptDir = Join-Path $attemptsRoot $attemptId
$attemptAltDir = if (-not [string]::IsNullOrWhiteSpace($env:TEMP)) { Join-Path $env:TEMP "FluxTray-Reports" } else { "" }
$attemptAltDest = if (-not [string]::IsNullOrWhiteSpace($attemptAltDir)) { "$attemptAltDir (or a USB drive)" } else { "a removable USB drive" }
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

$onlySet = New-Object "System.Collections.Generic.HashSet[string]"
if (-not [string]::IsNullOrWhiteSpace($OnlyChecks)) {
  foreach ($tok in ($OnlyChecks -split ",")) {
    $norm = $tok.Trim().ToLowerInvariant()
    if (-not [string]::IsNullOrEmpty($norm)) {
      $onlySet.Add($norm) | Out-Null
    }
  }
}

function Should-RunCheck([string]$CheckId) {
  if ($onlySet.Count -eq 0) { return $true }
  return $onlySet.Contains($CheckId.ToLowerInvariant())
}

function ConvertTo-SanitizedLine([string]$Text) {
  if ([string]::IsNullOrEmpty($Text)) { return "" }
  $ansiPattern = "$([char]27)\[[0-9;]*[A-Za-z]"
  $s = ($Text -replace $ansiPattern, "" -replace "[\r\n]+", " ").Trim()
  if ($s -match "(?i)(PRIVATE KEY|BEGIN [A-Z0-9 ]*KEY)") { return "[REDACTED_KEY_MATERIAL]" }
  if ($s -match "(?i)(password\s*:|passphrase\s*:|enter\s+(password|passphrase|pin))") { return "[REDACTED_PROMPT]" }
  $s = $s -replace "(ssh-(rsa|ed25519|dss)|ecdsa-sha2-\S+)\s+[A-Za-z0-9+/=]{16,}", "[REDACTED_SSH_KEY]"
  $s = $s -replace "(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}", "Bearer [REDACTED]"
  $s = $s -replace "(?i)\b(password|passphrase|secret|api[_-]?key|token|credential|authorization)\s*([=:])\s*\S+", '$1$2[REDACTED]'
  $s = $s -replace "\b(gh[pousr]_[A-Za-z0-9_]{10,}|github_pat_[A-Za-z0-9_]{10,}|AIza[0-9A-Za-z_-]{20,})\b", "[REDACTED_TOKEN]"
  return $s
}

function ConvertTo-ShareableLine([string]$Text) {
  $s = ConvertTo-SanitizedLine $Text
  if ([string]::IsNullOrEmpty($s)) { return "" }
  if (-not [string]::IsNullOrWhiteSpace($env:USERPROFILE)) {
    $s = $s -replace [regex]::Escape($env:USERPROFILE), "C:\Users\[USER]"
  }
  $s = $s -replace '(?i)C:\\Users\\(?!Public(?:\\|$))[^\\\s"'']+', 'C:\Users\[USER]'
  if (-not [string]::IsNullOrWhiteSpace($env:COMPUTERNAME) -and $env:COMPUTERNAME.Length -ge 3) {
    $s = $s -replace ("(?i)\b" + [regex]::Escape($env:COMPUTERNAME) + "\b"), "[LAPTOP]"
  }
  return $s
}

function Escape-JsonString([string]$Text) {
  if ($null -eq $Text) { return "" }
  return $Text.Replace("\", "\\").Replace('"', '\"').Replace("`r", "\r").Replace("`n", "\n").Replace("`t", "\t")
}

function Write-TextAtomic([string]$DestPath, [string]$Content) {
  $parent = Split-Path -Path $DestPath -Parent
  if (-not [string]::IsNullOrWhiteSpace($parent)) {
    New-Item -ItemType Directory -Force -Path $parent | Out-Null
  }
  $tmp = $DestPath + ".tmp"
  [System.IO.File]::WriteAllText($tmp, $Content, $utf8NoBom)
  Move-Item -Path $tmp -Destination $DestPath -Force
}

function Test-SameFilePath([string]$PathA, [string]$PathB) {
  if ([string]::IsNullOrWhiteSpace($PathA) -or [string]::IsNullOrWhiteSpace($PathB)) { return $false }
  try {
    $fullA = [System.IO.Path]::GetFullPath($PathA).TrimEnd("\")
    $fullB = [System.IO.Path]::GetFullPath($PathB).TrimEnd("\")
    return [string]::Equals($fullA, $fullB, [System.StringComparison]::OrdinalIgnoreCase)
  } catch {
    return $false
  }
}

function Test-SameFileHash([string]$PathA, [string]$PathB) {
  if ([string]::IsNullOrWhiteSpace($PathA) -or [string]::IsNullOrWhiteSpace($PathB)) { return $false }
  if (Test-SameFilePath $PathA $PathB) { return $true }
  try {
    $itemA = Get-Item -LiteralPath $PathA -ErrorAction Stop
    $itemB = Get-Item -LiteralPath $PathB -ErrorAction Stop
    if ($itemA.Length -ne $itemB.Length) { return $false }
    $hashA = (Get-FileHash -LiteralPath $PathA -Algorithm SHA256 -ErrorAction Stop).Hash
    $hashB = (Get-FileHash -LiteralPath $PathB -Algorithm SHA256 -ErrorAction Stop).Hash
    return [string]::Equals($hashA, $hashB, [System.StringComparison]::OrdinalIgnoreCase)
  } catch {
    return $false
  }
}

function Select-StagedSourceFile([string]$HubPath, [string]$SiblingPath, [string]$DestPath, [string]$FileName) {
  $hasHub = (-not [string]::IsNullOrWhiteSpace($HubPath)) -and (Test-Path -LiteralPath $HubPath)
  $hasSibling = (-not [string]::IsNullOrWhiteSpace($SiblingPath)) -and (Test-Path -LiteralPath $SiblingPath)
  $hasDest = (-not [string]::IsNullOrWhiteSpace($DestPath)) -and (Test-Path -LiteralPath $DestPath)
  if ($PreferHub -and $hasHub) {
    if ($hasDest -and (Test-SameFileHash $HubPath $DestPath)) { return $DestPath }
    return $HubPath
  }
  # A script launched from USB/staging (or Drive Hub directly, outside InstallDir) beats a stale Hub.
  if ($hasSibling -and (-not (Test-SameFilePath $SiblingPath $DestPath))) {
    if ($hasDest -and (Test-SameFileHash $SiblingPath $DestPath)) { return $DestPath }
    return $SiblingPath
  }
  if ($hasHub -and $hasDest) {
    if (Test-SameFileHash $HubPath $DestPath) { return $DestPath }
    try {
      $hubUtc = (Get-Item -LiteralPath $HubPath -ErrorAction Stop).LastWriteTimeUtc
      $destUtc = (Get-Item -LiteralPath $DestPath -ErrorAction Stop).LastWriteTimeUtc
      if ($destUtc -gt $hubUtc) {
        Write-Host ("  [INFO] Keeping newer local {0} ({1:u}) over older Drive Hub copy ({2:u}); pass -PreferHub to overwrite from Drive." -f $FileName, $destUtc, $hubUtc) -ForegroundColor Yellow
        return $DestPath
      }
    } catch { }
    return $HubPath
  }
  if ($hasHub) { return $HubPath }
  if ($hasDest) { return $DestPath }
  return $null
}

function Reconcile-InterruptedSetupAttempts {
  if (-not (Test-Path $attemptsRoot)) { return }
  $nowIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
  $nowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
  Get-ChildItem -Path $attemptsRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object {
    $jsonPath = Join-Path $_.FullName "attempt.json"
    if (-not (Test-Path $jsonPath)) { return }
    try {
      $raw = Get-Content -Path $jsonPath -Raw -Encoding UTF8
      if ($raw -notmatch '"result"\s*:\s*"IN_PROGRESS"') { return }
      $recPid = 0
      if ($raw -match '"pid"\s*:\s*(\d+)') { $recPid = [int]$Matches[1] }
      $recStartMs = [long]0
      if ($raw -match '"processStartEpochMs"\s*:\s*(\d+)') { $recStartMs = [long]$Matches[1] }
      if ($recPid -gt 0) {
        $liveProc = Get-Process -Id $recPid -ErrorAction SilentlyContinue
        if ($liveProc) {
          $sameStart = $true
          if ($recStartMs -gt 0) {
            try {
              $liveStartMs = ([DateTimeOffset]$liveProc.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds()
              $sameStart = ([Math]::Abs($liveStartMs - $recStartMs) -le 2000)
            } catch {
              $sameStart = $false
            }
          }
          if ($sameStart) { return }
        }
      }
      $updated = $raw -replace '"result"\s*:\s*"IN_PROGRESS"', '"result": "INTERRUPTED"'
      $updated = $updated -replace '"finishedAtEpochMs"\s*:\s*\d+', ('"finishedAtEpochMs": ' + $nowMs)
      $updated = $updated -replace '"exitCode"\s*:\s*"[^"]*"', '"exitCode": "INTERRUPTED"'
      Write-TextAtomic $jsonPath $updated
      $repPath = Join-Path $_.FullName "report.txt"
      $note = "`n$nowIso [PHASE] startup-recovery: Process ended before finishing; marked INTERRUPTED (never resumed).`nResult               : INTERRUPTED`n"
      Add-Content -Path $repPath -Value $note -Encoding UTF8
    } catch { }
  }
}

function Write-AttemptFiles([string]$NewEventLine) {
  $nowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
  $finMs = if ($attemptResult -eq "IN_PROGRESS") { [long]0 } else { $nowMs }
  $finIso = if ($attemptResult -eq "IN_PROGRESS") { "(still running)" } else { (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ") }
  $safeSummary = ConvertTo-SanitizedLine $attemptSummary
  $json = @"
{
  "attemptId": "$(Escape-JsonString $attemptId)",
  "kind": "LAPTOP_SETUP",
  "result": "$attemptResult",
  "startedAtEpochMs": $attemptStartedMs,
  "startedAtIso": "$attemptStartedIso",
  "updatedAtEpochMs": $nowMs,
  "finishedAtEpochMs": $finMs,
  "pid": $PID,
  "processStartEpochMs": $attemptProcStartMs,
  "intendedRobot": "$(Escape-JsonString $RobotId)",
  "observedRobot": "",
  "platform": "windows",
  "appVersion": "setup-ct-laptop.ps1",
  "targetVersion": "",
  "observedVersion": "",
  "lastVerifiedChange": "",
  "exitCode": "$(Escape-JsonString $attemptExitCode)",
  "summary": "$(Escape-JsonString $safeSummary)"
}
"@
  $rep = @(
    "FLUX 10413 — FluxTray Attempt Report",
    "====================================",
    "Attempt ID           : $attemptId",
    "Operation            : LAPTOP_SETUP",
    "Result               : $attemptResult",
    "Started (UTC)        : $attemptStartedIso",
    "Finished (UTC)       : $finIso",
    "Intended Robot       : $RobotId",
    "Summary              : $safeSummary",
    "",
    "Timeline & Sanitized Output",
    "---------------------------"
  ) + $attemptEvents
  try {
    New-Item -ItemType Directory -Force -Path $attemptDir | Out-Null
    if (-not [string]::IsNullOrEmpty($NewEventLine)) {
      [System.IO.File]::AppendAllText((Join-Path $attemptDir "events.log"), $NewEventLine + "`n", $utf8NoBom)
    }
    Write-TextAtomic (Join-Path $attemptDir "attempt.json") $json
    Write-TextAtomic (Join-Path $attemptDir "report.txt") (($rep -join "`n") + "`n")
  } catch {
    if ($script:attemptSaved) {
      $script:attemptSaved = $false
      Write-Warning "Report not saved ($($_.Exception.Message)). Save a copy to $attemptAltDest."
    }
  }
}

function Record-AttemptPhase([string]$Phase, [string]$Detail) {
  $ts = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
  $line = "$ts [PHASE] $(ConvertTo-SanitizedLine $Phase): $(ConvertTo-SanitizedLine $Detail)"
  $attemptEvents.Add($line) | Out-Null
  $script:attemptSummary = $Detail
  Write-AttemptFiles $line
}

function Add-CheckResult([string]$Id, [string]$Tier, [string]$Status, [string]$Label, [string]$Detail, [string]$Fix, [bool]$RetryWhenJavaFixed) {
  $entry = [pscustomobject]@{
    Id                 = $Id
    Tier               = $Tier
    Status             = $Status
    Label              = $Label
    Detail             = (ConvertTo-SanitizedLine $Detail)
    Fix                = (ConvertTo-SanitizedLine $Fix)
    RetryWhenJavaFixed = $RetryWhenJavaFixed
  }
  $checkResults.Add($entry) | Out-Null
  $color = switch ($Status) {
    "PASS" { "Green" }
    "FAIL" { "Red" }
    "WARN" { "Yellow" }
    default { "Gray" }
  }
  Write-Host ("  [{0,-4}] ({1,-8}) {2}: {3}" -f $Status, $Tier, $Label, $entry.Detail) -ForegroundColor $color
  if ($Status -eq "FAIL" -or $Status -eq "WARN") {
    $warnings.Add("[$Tier] $Label ($Status): $($entry.Detail)") | Out-Null
    if (-not [string]::IsNullOrWhiteSpace($entry.Fix)) {
      Write-Host ("         Fix: {0}" -f $entry.Fix) -ForegroundColor Yellow
    }
  }
  Record-AttemptPhase "check-$Id" "[$Tier/$Status] $($entry.Detail)"
}

function Write-Section([string]$Title) {
  Write-Host ""
  Write-Host "== $Title ==" -ForegroundColor Cyan
  Record-AttemptPhase "section" $Title
}

function Invoke-NativeCapture([string]$Exe, [string[]]$CommandArgs) {
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = "Continue"
  try {
    $lines = & $Exe @CommandArgs 2>&1 | ForEach-Object { "$_" }
    $code = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $prevPref
  }
  return [pscustomobject]@{
    ExitCode = $code
    Output   = ($lines -join " ").Trim()
  }
}

function Invoke-NativeChecked([string]$Exe, [string[]]$CommandArgs, [string]$Label) {
  $prevPref = $ErrorActionPreference
  $ErrorActionPreference = "Continue"
  try {
    & $Exe @CommandArgs
    $code = $LASTEXITCODE
  } finally {
    $ErrorActionPreference = $prevPref
  }
  if ($code -ne 0) {
    throw "$Label failed (exit $code)"
  }
}

function Build-ShareableReportText([string]$ModeLabel, [int]$ReqFail, [int]$OptWarn) {
  $finIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
  $lines = New-Object System.Collections.Generic.List[string]
  $lines.Add("FLUX 10413 - Shareable Laptop Check Report") | Out-Null
  $lines.Add("==========================================") | Out-Null
  $lines.Add("(Private user paths, laptop name, and secrets are redacted; no Java required.)") | Out-Null
  $lines.Add("Attempt ID        : $attemptId") | Out-Null
  $lines.Add("Mode              : $ModeLabel") | Out-Null
  $lines.Add("Timestamp (UTC)   : $finIso") | Out-Null
  $lines.Add("Intended Robot    : $RobotId") | Out-Null
  $lines.Add("Overall Result    : $attemptResult (required failures: $ReqFail, optional warnings/failures: $OptWarn)") | Out-Null
  $lines.Add("PowerShell        : $($PSVersionTable.PSVersion)") | Out-Null
  if ($onlySet.Count -gt 0) {
    $lines.Add("Retried Checks    : $(($onlySet | Sort-Object) -join ', ')") | Out-Null
  }
  $lines.Add("") | Out-Null
  $lines.Add("Required Checks") | Out-Null
  $lines.Add("---------------") | Out-Null
  foreach ($r in $checkResults) {
    if ($r.Tier -eq "REQUIRED") {
      $lines.Add(("[{0,-4}] {1} ({2}): {3}" -f $r.Status, $r.Label, $r.Id, (ConvertTo-ShareableLine $r.Detail))) | Out-Null
      if (-not [string]::IsNullOrWhiteSpace($r.Fix) -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) {
        $lines.Add(("       Fix: {0}" -f (ConvertTo-ShareableLine $r.Fix))) | Out-Null
      }
    }
  }
  $lines.Add("") | Out-Null
  $lines.Add("Optional Checks") | Out-Null
  $lines.Add("---------------") | Out-Null
  foreach ($r in $checkResults) {
    if ($r.Tier -ne "REQUIRED") {
      $lines.Add(("[{0,-4}] {1} ({2}): {3}" -f $r.Status, $r.Label, $r.Id, (ConvertTo-ShareableLine $r.Detail))) | Out-Null
      if (-not [string]::IsNullOrWhiteSpace($r.Fix) -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) {
        $lines.Add(("       Fix: {0}" -f (ConvertTo-ShareableLine $r.Fix))) | Out-Null
      }
    }
  }
  $lines.Add("") | Out-Null
  $lines.Add("Mentor / Admin Notes") | Out-Null
  $lines.Add("--------------------") | Out-Null
  $lines.Add("- Items marked [MENTOR] or [ADMIN] need a mentor or Windows administrator prompt.") | Out-Null
  $lines.Add("- Routine FluxTray updates do not require Git or a Flux-RoboRIO-2027 source checkout.") | Out-Null
  return ($lines -join "`r`n") + "`r`n"
}

function Write-ShareableReport([string]$Content) {
  $targets = New-Object System.Collections.Generic.List[string]
  if (-not [string]::IsNullOrWhiteSpace($ShareReportPath)) {
    $targets.Add($ShareReportPath) | Out-Null
  }
  $targets.Add((Join-Path $attemptDir "shareable-report.txt")) | Out-Null
  if (-not [string]::IsNullOrWhiteSpace($attemptAltDir)) {
    $targets.Add((Join-Path $attemptAltDir ("laptop-check-$attemptId.txt"))) | Out-Null
  }
  foreach ($dest in $targets) {
    try {
      Write-TextAtomic $dest $Content
      return $dest
    } catch { }
  }
  Write-Warning "Report not saved (could not write shareable report). Save a copy to $attemptAltDest."
  return ""
}

function Write-ChecksJson([string]$DestPath) {
  $items = New-Object System.Collections.Generic.List[string]
  foreach ($r in $checkResults) {
    $obj = '  {"id": "' + (Escape-JsonString $r.Id) + '", "tier": "' + (Escape-JsonString $r.Tier) + '", "status": "' + (Escape-JsonString $r.Status) + '", "label": "' + (Escape-JsonString $r.Label) + '", "detail": "' + (Escape-JsonString (ConvertTo-ShareableLine $r.Detail)) + '", "fix": "' + (Escape-JsonString (ConvertTo-ShareableLine $r.Fix)) + '"}'
    $items.Add($obj) | Out-Null
  }
  $body = "[`n" + ($items -join ",`n") + "`n]`n"
  Write-TextAtomic $DestPath $body
}

$modeLabel = if ($CheckOnly) { "Check only (no changes)" } elseif ($IncludeSourceCheckout) { "Developer setup (includes source checkout)" } else { "Routine check & repair (no source checkout)" }
Reconcile-InterruptedSetupAttempts
Record-AttemptPhase "start" "Laptop setup started for $RobotId ($modeLabel)"

$savedSharePath = ""
$exitCode = 1

try {
  Write-Section "1. Required Tools (Java 17+, OpenSSH & Driver Station)"

  $wpilibJdkBin = "C:\Users\Public\wpilib\2026\jdk\bin"
  $javawExe = "javaw.exe"
  if (Test-Path (Join-Path $wpilibJdkBin "java.exe")) {
    $env:Path = "$wpilibJdkBin;$env:Path"
    $javawExe = Join-Path $wpilibJdkBin "javaw.exe"
    if (-not $CheckOnly) {
      $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
      if ([string]::IsNullOrWhiteSpace($userPath)) {
        [Environment]::SetEnvironmentVariable("Path", $wpilibJdkBin, "User")
      } elseif ($userPath -notlike "*$wpilibJdkBin*") {
        [Environment]::SetEnvironmentVariable("Path", "$wpilibJdkBin;$userPath", "User")
        Write-Host "  Added $wpilibJdkBin to User PATH." -ForegroundColor Green
      }
    }
  }

  $javaOk = $false
  $javaCmd = Get-Command java -ErrorAction SilentlyContinue
  if ($javaCmd) {
    $javaVerRes = Invoke-NativeCapture "java" @("-version")
    if ($javaVerRes.ExitCode -eq 0) {
      $javaOk = $true
    }
  }
  if (Should-RunCheck "java") {
    if (-not $javaCmd) {
      Add-CheckResult "java" "REQUIRED" "FAIL" "Java (JDK 17+)" "java.exe not found on PATH or at $wpilibJdkBin." "Install WPILib 2026 (includes JDK 17) as a mentor/admin [MENTOR], then retry failed checks." $false
    } elseif (-not $javaOk) {
      Add-CheckResult "java" "REQUIRED" "FAIL" "Java (JDK 17+)" "java -version failed: $($javaVerRes.Output)" "Reinstall WPILib 2026 JDK 17 ($wpilibJdkBin) [MENTOR], then retry." $false
    } else {
      $javaVerOut = $javaVerRes.Output
      if ($javaVerOut -match '"17\.') {
        Add-CheckResult "java" "REQUIRED" "PASS" "Java (JDK 17+)" $javaVerOut "" $false
      } elseif ($javaVerOut -match '"25\.') {
        Add-CheckResult "java" "REQUIRED" "PASS" "Java (JDK 17+)" "$javaVerOut (note: FluxTray runs on JDK 25; WPILib 2026 builds still need JDK 17)." "" $false
      } else {
        Add-CheckResult "java" "REQUIRED" "WARN" "Java (JDK 17+)" "Active java is not JDK 17 or 25 ($javaVerOut)." "Put $wpilibJdkBin first on User PATH or install WPILib 2026 JDK 17 [MENTOR]." $false
      }
    }
  }

  if (Should-RunCheck "ssh") {
    $sshCmd = Get-Command ssh -ErrorAction SilentlyContinue
    if (-not $sshCmd) {
      Add-CheckResult "ssh" "REQUIRED" "FAIL" "OpenSSH Client" "ssh.exe not found." "Enable Windows Optional Feature 'OpenSSH Client' in Settings -> System -> Optional features [ADMIN/MENTOR], then retry." $false
    } else {
      $sshVerRes = Invoke-NativeCapture "ssh" @("-V")
      Add-CheckResult "ssh" "REQUIRED" "PASS" "OpenSSH Client" $sshVerRes.Output "" $false
    }
  }

  if (Should-RunCheck "driver_station") {
    $dsExe = "C:\Program Files (x86)\FRC Driver Station\DriverStation.exe"
    if (Test-Path $dsExe) {
      Add-CheckResult "driver_station" "REQUIRED" "PASS" "NI FRC Driver Station" "FOUND ($dsExe)" "" $false
    } else {
      Add-CheckResult "driver_station" "REQUIRED" "FAIL" "NI FRC Driver Station" "Not found at $dsExe." "Install NI FRC Game Tools and reboot the laptop [ADMIN/MENTOR], then retry." $false
    }
  }

  Write-Section "2. Stage FluxTray.jar & Launchers (No Source Checkout Required)"
  if (-not $CheckOnly) {
    try {
      New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
    } catch { }
  }

  $hubExists = Test-Path $HubDir
  if (Should-RunCheck "hub_folder") {
    if ($hubExists) {
      Add-CheckResult "hub_folder" "OPTIONAL" "PASS" "Google Drive Hub" "FOUND ($HubDir)" "" $false
    } else {
      Add-CheckResult "hub_folder" "OPTIONAL" "WARN" "Google Drive Hub" "Not found at $HubDir." "Sign into Google Drive for desktop so FLUX-10413-Hub is mounted (or copy FluxTray.jar from USB into $InstallDir)." $false
    }
  }

  $dstTray = Join-Path $InstallDir "FluxTray.jar"
  $trayStaged = $false
  if (Should-RunCheck "fluxtray_jar") {
    $hubTray = Join-Path $HubDir "FluxTray.jar"
    $localSiblingTray = Join-Path $scriptRootDir "FluxTray.jar"
    $srcTray = Select-StagedSourceFile $hubTray $localSiblingTray $dstTray "FluxTray.jar"

    if (-not $srcTray) {
      Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" "Missing in $HubDir, $scriptRootDir, and $InstallDir." "Mount Google Drive FLUX-10413-Hub or copy FluxTray.jar from the mentor USB stick into $InstallDir, then retry." $false
    } else {
      $copyErr = ""
      if (-not $CheckOnly -and -not (Test-SameFilePath $srcTray $dstTray)) {
        try {
          New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
          Copy-Item $srcTray $dstTray -Force
        } catch {
          $copyErr = $_.Exception.Message
        }
      }
      if (-not [string]::IsNullOrEmpty($copyErr)) {
        Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" "Could not copy to $dstTray ($copyErr)." "Close FluxTray (right-click F -> Exit FluxTray) and confirm write access to $InstallDir, then retry." $false
      } elseif (-not (Test-Path $dstTray) -and $CheckOnly) {
        Add-CheckResult "fluxtray_jar" "REQUIRED" "WARN" "FluxTray.jar" "Available at $srcTray but not yet staged to $dstTray (check-only mode)." "Run Check & Repair (without -CheckOnly) to copy FluxTray.jar into $InstallDir." $false
      } elseif (-not $javaOk) {
        $trayStaged = Test-Path $dstTray
        Add-CheckResult "fluxtray_jar" "REQUIRED" "WARN" "FluxTray.jar" "Staged at $dstTray, but --self-test skipped because Java is missing." "Fix the Java check first, then retry failed checks to run FluxTray --self-test." $true
      } else {
        $verRes = Invoke-NativeCapture "java" @("-jar", $dstTray, "--version")
        $selfRes = Invoke-NativeCapture "java" @("-Djava.awt.headless=true", "-jar", $dstTray, "--self-test")
        if ($verRes.ExitCode -eq 0 -and $selfRes.ExitCode -eq 0) {
          $trayStaged = $true
          Add-CheckResult "fluxtray_jar" "REQUIRED" "PASS" "FluxTray.jar" "$($verRes.Output) — self-test PASS ($dstTray)." "" $false
        } else {
          Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" "Self-test failed (version rc=$($verRes.ExitCode), self-test rc=$($selfRes.ExitCode))." "Re-copy a fresh FluxTray.jar from Drive or USB (file may be corrupted) and retry." $false
        }
      }
    }

    if (-not $CheckOnly) {
      foreach ($helperName in @("setup-ct-laptop.ps1", "check-laptop.cmd")) {
        $hDst = Join-Path $InstallDir $helperName
        $hSrc = Select-StagedSourceFile (Join-Path $HubDir $helperName) (Join-Path $scriptRootDir $helperName) $hDst $helperName
        if ($hSrc -and -not (Test-SameFilePath $hSrc $hDst)) {
          try { Copy-Item $hSrc $hDst -Force } catch { }
        }
      }
    }
  } else {
    $trayStaged = Test-Path $dstTray
  }

  $codeDir = Join-Path $HubDir "code"
  $logsDir = Join-Path $HubDir "logs"
  $startupDir = [Environment]::GetFolderPath("Startup")
  $shortcutPath = Join-Path $startupDir "FluxTray 10413.lnk"
  if (Should-RunCheck "startup_shortcut") {
    if (-not (Test-Path $dstTray)) {
      Add-CheckResult "startup_shortcut" "REQUIRED" "SKIP" "Startup Shortcut" "Skipped because FluxTray.jar is not staged at $dstTray yet." "Fix FluxTray.jar first, then retry." $true
    } elseif ($CheckOnly) {
      if (Test-Path $shortcutPath) {
        Add-CheckResult "startup_shortcut" "REQUIRED" "PASS" "Startup Shortcut" "FOUND ($shortcutPath)" "" $false
      } else {
        Add-CheckResult "startup_shortcut" "REQUIRED" "WARN" "Startup Shortcut" "Not created yet ($shortcutPath)." "Run Check & Repair (option 1) to create the Startup shortcut." $false
      }
    } else {
      try {
        $wsh = New-Object -ComObject WScript.Shell
        $shortcut = $wsh.CreateShortcut($shortcutPath)
        $shortcut.TargetPath = $javawExe
        $shortcut.Arguments = "-jar `"$dstTray`" --tray --code-dir `"$codeDir`" --logs-dir `"$logsDir`""
        $shortcut.WorkingDirectory = $InstallDir
        $shortcut.Description = "FLUX 10413 Driver Station Tray Agent"
        $shortcut.Save()
        Add-CheckResult "startup_shortcut" "REQUIRED" "PASS" "Startup Shortcut" "Ready ($shortcutPath -> $javawExe)." "" (-not $javaOk)
      } catch {
        Add-CheckResult "startup_shortcut" "REQUIRED" "FAIL" "Startup Shortcut" "Could not create shortcut ($($_.Exception.Message))." "Check write permissions to shell:startup and retry." $false
      }
    }
  }

  Write-Section "3. Optional Tools, Packages & Windows Readiness"

  if (Should-RunCheck "windows_version") {
    $is64 = [Environment]::Is64BitOperatingSystem
    $build = [Environment]::OSVersion.Version.Build
    $osDesc = "64-bit=$is64, build=$build"
    if ($is64 -and $build -ge 22000) {
      Add-CheckResult "windows_version" "OPTIONAL" "PASS" "Windows Version (2027)" "64-bit Windows 11 ($osDesc)." "" $false
    } else {
      Add-CheckResult "windows_version" "OPTIONAL" "WARN" "Windows Version (2027)" "Detected $osDesc (below Windows 11 64-bit)." "WPILib 2027 requires 64-bit Windows 11; 2026 roboRIO practice still works." $false
    }
  }

  if (Should-RunCheck "tuner_x") {
    $tunerFoundLabel = $null
    $tunerApp = Get-AppxPackage -ErrorAction SilentlyContinue |
      Where-Object { $_.Name -like "*Phoenix*Tuner*" -or $_.Name -like "*TunerX*" -or $_.Name -like "*CTRE*Phoenix*" } |
      Select-Object -First 1
    if ($tunerApp) {
      $tunerFoundLabel = "$($tunerApp.Name) $($tunerApp.Version)"
    }
    if (-not $tunerFoundLabel) {
      $tunerExeCandidates = @(
        (Join-Path $env:LOCALAPPDATA "Programs\Phoenix Tuner X\Phoenix Tuner X.exe"),
        "C:\Program Files\CTR Electronics\Phoenix Tuner X\Phoenix Tuner X.exe",
        "C:\Program Files (x86)\CTR Electronics\Phoenix Tuner X\Phoenix Tuner X.exe"
      )
      foreach ($cand in $tunerExeCandidates) {
        if (Test-Path $cand) {
          $tunerFoundLabel = $cand
          break
        }
      }
    }
    if (-not $tunerFoundLabel) {
      $regPaths = @(
        "HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\Software\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*"
      )
      $tunerReg = Get-ItemProperty -Path $regPaths -ErrorAction SilentlyContinue |
        Where-Object { $_.DisplayName -like "*Phoenix*Tuner*" -or $_.DisplayName -like "*Tuner X*" } |
        Select-Object -First 1
      if ($tunerReg) {
        $tunerFoundLabel = "$($tunerReg.DisplayName) $($tunerReg.DisplayVersion)".Trim()
      }
    }
    if (-not $tunerFoundLabel) {
      $startMenus = @(
        (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs"),
        (Join-Path $env:ProgramData "Microsoft\Windows\Start Menu\Programs")
      )
      foreach ($sm in $startMenus) {
        if (Test-Path $sm) {
          $lnk = Get-ChildItem -Path $sm -Recurse -Filter "*Tuner*.lnk" -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like "*Phoenix*" -or $_.Name -like "*Tuner X*" } |
            Select-Object -First 1
          if ($lnk) {
            $tunerFoundLabel = $lnk.FullName
            break
          }
        }
      }
    }
    if ($tunerFoundLabel) {
      Add-CheckResult "tuner_x" "OPTIONAL" "PASS" "Phoenix Tuner X" "FOUND ($tunerFoundLabel)" "" $false
    } else {
      Add-CheckResult "tuner_x" "OPTIONAL" "WARN" "Phoenix Tuner X" "Not detected in Appx/Program Files/Registry/Start Menu." "Install Phoenix Tuner X from Microsoft Store if this laptop will run CAN/firmware diagnostics [MENTOR]." $false
    }
  }

  $dstStable = Join-Path $InstallDir "STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"
  if (Should-RunCheck "stable_package") {
    $stableCandidate = $null
    if ((-not $PreferHub) -and (-not (Test-SameFilePath $scriptRootDir $InstallDir))) {
      $stableCandidate = Get-ChildItem -Path $scriptRootDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
    }
    if (-not $stableCandidate -and $hubExists) {
      $stableCandidate = Get-ChildItem -Path $HubDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
    }
    if ($stableCandidate) {
      $dstStable = Join-Path $InstallDir $stableCandidate.Name
      $stableHubPath = if ($hubExists) { Join-Path $HubDir $stableCandidate.Name } else { "" }
      $stableSiblingPath = Join-Path $scriptRootDir $stableCandidate.Name
      $chosenStable = Select-StagedSourceFile $stableHubPath $stableSiblingPath $dstStable $stableCandidate.Name
      if ($chosenStable -and (-not $CheckOnly) -and (-not (Test-SameFilePath $chosenStable $dstStable))) {
        try {
          Copy-Item $chosenStable $dstStable -Force
          Add-CheckResult "stable_package" "OPTIONAL" "PASS" "STABLE Robot Package" "Staged $($stableCandidate.Name) into $InstallDir." "" $false
        } catch {
          Add-CheckResult "stable_package" "OPTIONAL" "WARN" "STABLE Robot Package" "Could not copy $($stableCandidate.Name): $($_.Exception.Message)" "Confirm write access to $InstallDir and retry." $false
        }
      } else {
        Add-CheckResult "stable_package" "OPTIONAL" "PASS" "STABLE Robot Package" "Found $($stableCandidate.Name)." "" $false
      }
    } else {
      $existingStable = if (Test-Path $InstallDir) {
        Get-ChildItem -Path $InstallDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
          Sort-Object LastWriteTime -Descending |
          Select-Object -First 1
      } else { $null }
      if ($existingStable) {
        $dstStable = $existingStable.FullName
        Add-CheckResult "stable_package" "OPTIONAL" "PASS" "STABLE Robot Package" "Using existing $($existingStable.Name) in $InstallDir." "" $false
      } else {
        Add-CheckResult "stable_package" "OPTIONAL" "WARN" "STABLE Robot Package" "No STABLE_*_fluxpkg.zip found in $HubDir or $InstallDir." "Copy the current STABLE_*_fluxpkg.zip from Drive or USB into $InstallDir before running Initialize Robot." $false
      }
    }
  }

  if (Should-RunCheck "drive_code_clean") {
    if (-not $hubExists) {
      Add-CheckResult "drive_code_clean" "OPTIONAL" "SKIP" "Drive code/ & presets" "Skipped because Drive Hub folder is not mounted." "" $false
    } elseif (Test-Path $codeDir) {
      $strayZips = Get-ChildItem -Path $codeDir -Filter "*fluxpkg.zip" -File -ErrorAction SilentlyContinue
      $presetsDir = Join-Path $codeDir "configs\presets"
      $presetInfo = if (Test-Path $presetsDir) {
        $presets = Get-ChildItem -Path $presetsDir -Filter "*.csv" -File -ErrorAction SilentlyContinue
        if ($presets) { "presets: $(($presets | ForEach-Object { $_.Name }) -join ', ')" } else { "0 presets" }
      } else { "presets folder missing" }
      if ($strayZips) {
        $names = ($strayZips | ForEach-Object { $_.Name }) -join ", "
        Add-CheckResult "drive_code_clean" "OPTIONAL" "WARN" "Drive code/ & presets" "Stray package(s) in code/: $names ($presetInfo)." "Move stray .fluxpkg.zip files out of code/ before bring-up so they are not staged automatically." $false
      } else {
        Add-CheckResult "drive_code_clean" "OPTIONAL" "PASS" "Drive code/ & presets" "CLEAN (0 stray .fluxpkg.zip; $presetInfo)." "" $false
      }
    } else {
      Add-CheckResult "drive_code_clean" "OPTIONAL" "WARN" "Drive code/ & presets" "Missing $codeDir." "Confirm FLUX-10413-Hub synced its code/ folder." $false
    }
  }

  Write-Section "4. Developer Source Checkout (Opt-In: -IncludeSourceCheckout)"
  $gitTier = if ($IncludeSourceCheckout) { "REQUIRED" } else { "OPTIONAL" }
  $gitCmd = Get-Command git -ErrorAction SilentlyContinue
  if (Should-RunCheck "git") {
    if ($gitCmd) {
      $gitVerRes = Invoke-NativeCapture "git" @("--version")
      Add-CheckResult "git" $gitTier "PASS" "Git for Windows" $gitVerRes.Output "" $false
    } elseif ($IncludeSourceCheckout) {
      Add-CheckResult "git" "REQUIRED" "FAIL" "Git for Windows" "git.exe not found (needed for -IncludeSourceCheckout)." "Install Git for Windows [MENTOR], or re-run without -IncludeSourceCheckout for routine updates." $false
    } else {
      Add-CheckResult "git" "OPTIONAL" "SKIP" "Git for Windows" "Not installed (only needed for robot code development, not routine FluxTray updates)." "" $false
    }
  }

  $repoDir = Join-Path $InstallDir "Flux-RoboRIO-2027"
  if (Should-RunCheck "source_repo") {
    if (-not $IncludeSourceCheckout) {
      Add-CheckResult "source_repo" "OPTIONAL" "SKIP" "Robot Source Checkout" "Skipped — routine updates need no source checkout. Pass -IncludeSourceCheckout for developer setup." "" $false
    } elseif ($CheckOnly) {
      $hasGit = Test-Path (Join-Path $repoDir ".git")
      $srStatus = if ($hasGit) { "PASS" } else { "WARN" }
      $srDetail = if ($hasGit) { "Repo present at $repoDir." } else { "Repo not cloned yet at $repoDir." }
      $srFix = if ($hasGit) { "" } else { "Run developer setup (without -CheckOnly) to clone Flux-RoboRIO-2027." }
      Add-CheckResult "source_repo" "OPTIONAL" $srStatus "Robot Source Checkout" $srDetail $srFix $false
    } elseif (-not $gitCmd) {
      Add-CheckResult "source_repo" "REQUIRED" "FAIL" "Robot Source Checkout" "Skipped because Git is missing." "Install Git for Windows first, then retry." $false
    } else {
      try {
        New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
        if (-not (Test-Path (Join-Path $repoDir ".git"))) {
          Invoke-NativeChecked "git" @("clone", "-c", "core.autocrlf=false", $RepoUrl, $repoDir) "git clone"
        }
        Push-Location $repoDir
        try {
          Invoke-NativeChecked "git" @("config", "core.autocrlf", "false") "git config core.autocrlf"
          Invoke-NativeChecked "git" @("fetch", "origin") "git fetch"
          Invoke-NativeChecked "git" @("checkout", "main") "git checkout main"
          $dirtyRes = Invoke-NativeCapture "git" @("status", "--porcelain")
          if ([string]::IsNullOrWhiteSpace($dirtyRes.Output)) {
            Invoke-NativeChecked "git" @("pull", "--ff-only") "git pull --ff-only"
          } else {
            Write-Warning "Local edits present in $repoDir — skipped git pull --ff-only."
          }
          $headRes = Invoke-NativeCapture "git" @("rev-parse", "--short", "HEAD")
          if (-not $SkipGradleWarm) {
            Write-Host "  Warming Gradle cache (compileJava testClasses spotlessCheck buildFluxPkg)..."
            Invoke-NativeChecked ".\gradlew.bat" @("compileJava", "testClasses", "spotlessCheck", "buildFluxPkg") "gradlew warm-up"
          }
          Add-CheckResult "source_repo" "REQUIRED" "PASS" "Robot Source Checkout" "HEAD $($headRes.Output) at $repoDir (SkipGradleWarm=$SkipGradleWarm)." "" $false
        } finally {
          Pop-Location
        }
      } catch {
        Add-CheckResult "source_repo" "REQUIRED" "FAIL" "Robot Source Checkout" $_.Exception.Message "Check internet access and Git credentials, then retry (or run routine check without -IncludeSourceCheckout)." $false
      }
    }
  }

  $reqFail = 0
  $optWarn = 0
  $failedIds = New-Object System.Collections.Generic.List[string]
  $javaFailed = $false
  $jarFailed = $false
  foreach ($r in $checkResults) {
    if ($r.Id -eq "java" -and $r.Status -eq "FAIL") { $javaFailed = $true }
    if ($r.Id -eq "fluxtray_jar" -and $r.Status -eq "FAIL") { $jarFailed = $true }
    if ($r.Status -eq "FAIL") {
      if ($r.Tier -eq "REQUIRED") { $reqFail++ } else { $optWarn++ }
      $failedIds.Add($r.Id) | Out-Null
    } elseif ($r.Status -eq "WARN") {
      $optWarn++
    }
  }
  if ($javaFailed -or $jarFailed) {
    foreach ($r in $checkResults) {
      if ($r.RetryWhenJavaFixed -and -not $failedIds.Contains($r.Id)) {
        if ($javaFailed -or $r.Id -eq "startup_shortcut") {
          $failedIds.Add($r.Id) | Out-Null
        }
      }
    }
  }

  if ($reqFail -eq 0) {
    $script:attemptResult = "SUCCESS"
    $script:attemptExitCode = "0"
    $script:attemptSummary = if ($optWarn -eq 0) { "Laptop check passed (0 warnings)." } else { "Laptop check passed with $optWarn warning(s)." }
    $exitCode = 0
  } else {
    $script:attemptResult = "FAILED"
    $script:attemptExitCode = "1"
    $script:attemptSummary = "$reqFail required check(s) failed ($($failedIds -join ', '))."
    $exitCode = 1
  }

  Write-Section "Summary & Shareable Report"
  if ($reqFail -eq 0 -and $optWarn -eq 0) {
    Write-Host "PREFLIGHT READY (0 required failures, 0 warnings)." -ForegroundColor Green
  } elseif ($reqFail -eq 0) {
    Write-Host "REQUIRED CHECKS PASSED ($optWarn optional warning(s) — review listed fixes)." -ForegroundColor Yellow
  } else {
    Write-Host "ACTION NEEDED: $reqFail required check(s) failed ($($failedIds -join ', '))." -ForegroundColor Red
  }

  $shareText = Build-ShareableReportText $modeLabel $reqFail $optWarn
  $savedSharePath = Write-ShareableReport $shareText
  if (-not [string]::IsNullOrWhiteSpace($savedSharePath)) {
    Write-Host "Shareable report  : $savedSharePath" -ForegroundColor Cyan
  }
  try { Write-ChecksJson (Join-Path $attemptDir "checks.json") } catch { }
  if (-not [string]::IsNullOrWhiteSpace($FailedChecksFile) -and $failedIds.Count -gt 0) {
    try { Write-TextAtomic $FailedChecksFile (($failedIds -join ",") + "`r`n") } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($ReportPointerFile) -and -not [string]::IsNullOrWhiteSpace($savedSharePath)) {
    try { Write-TextAtomic $ReportPointerFile ($savedSharePath + "`r`n") } catch { }
  }

  $script:attemptFinished = $true
  Record-AttemptPhase "finish" $script:attemptSummary
} catch {
  $script:attemptResult = "FAILED"
  $script:attemptExitCode = "1"
  $script:attemptSummary = ConvertTo-SanitizedLine $_.Exception.Message
  $exitCode = 1
  try {
    $errReport = Build-ShareableReportText $modeLabel 1 $warnings.Count
    $errReport += "`r`nUnexpected Error  : $(ConvertTo-ShareableLine $_.Exception.Message)`r`n"
    $savedSharePath = Write-ShareableReport $errReport
    if (-not [string]::IsNullOrWhiteSpace($ReportPointerFile)) {
      Write-TextAtomic $ReportPointerFile ($savedSharePath + "`n")
    }
  } catch { }
  $script:attemptFinished = $true
  Record-AttemptPhase "failed" $script:attemptSummary
  Write-Host "ERROR: $($script:attemptSummary)" -ForegroundColor Red
} finally {
  if (-not $script:attemptFinished) {
    $script:attemptResult = "INTERRUPTED"
    $script:attemptExitCode = "INTERRUPTED"
    $script:attemptSummary = "Interrupted before setup finished."
    Record-AttemptPhase "interrupted" $script:attemptSummary
  }
}

exit $exitCode

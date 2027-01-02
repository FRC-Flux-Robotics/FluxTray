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
  [string]$HubDir = "",
  [string]$InstallDir = "",
  [string]$RepoUrl = "https://github.com/FRC-Flux-Robotics/Flux-RoboRIO-2027.git",
  [string]$RobotId = "CHASSIS_3",
  [string]$RobotHost = "",
  [string]$StateDir = "",
  [switch]$SkipGradleWarm,
  [switch]$IncludeSourceCheckout,
  [switch]$CheckOnly,
  [switch]$PreferHub,
  [switch]$NoLaunch,
  [string]$LaptopId = "",
  [string]$OnlyChecks = "",
  [string]$FailedChecksFile = "",
  [string]$ReportPointerFile = "",
  [string]$SyncStatusFile = "",
  [string]$RobotStatusFile = "",
  [string]$ShareReportPath = "",
  [string]$BundleDir = "",
  [switch]$SkipRobotCheck,
  [switch]$OpenSetup,
  [string]$AttemptId = "",
  [string]$ParentAttemptId = "",
  [string]$WizardStatusFile = "",
  [int]$WizardAckTimeoutSec = 15,
  [switch]$Quick,
  [switch]$Verify,
  [switch]$GetReady,
  [switch]$InitRepair,
  [int]$DeadlineSec = 15,
  [string]$ResultFile = "",
  [string]$ReadinessSummaryFile = "",
  [string]$GetReadyShortcutDir = "",
  [long]$LaunchEpochMs = 0,
  [string]$CmdStartTime = "",
  [switch]$LaunchedDirectly
)

$ErrorActionPreference = "Stop"
$defaultHubDir = "G:\My Drive\FLUX-10413-Hub"
$defaultInstallDir = "C:\Flux10413"
$defaultStateDir = if (-not [string]::IsNullOrWhiteSpace($env:USERPROFILE)) { Join-Path $env:USERPROFILE ".fluxtray" } else { ".fluxtray" }
if ([string]::IsNullOrWhiteSpace($HubDir)) {
  $HubDir = if (-not [string]::IsNullOrWhiteSpace($env:FLUX_HUB_DIR)) { $env:FLUX_HUB_DIR.Trim() } else { $defaultHubDir }
}
if ([string]::IsNullOrWhiteSpace($InstallDir)) {
  $InstallDir = if (-not [string]::IsNullOrWhiteSpace($env:FLUX_INSTALL_DIR)) { $env:FLUX_INSTALL_DIR.Trim() } else { $defaultInstallDir }
}
if ([string]::IsNullOrWhiteSpace($StateDir)) {
  $StateDir = if (-not [string]::IsNullOrWhiteSpace($env:FLUX_STATE_DIR)) { $env:FLUX_STATE_DIR.Trim() } else { $defaultStateDir }
}
$HubDir = $HubDir.Trim().TrimEnd("\", "/")
if ($HubDir -match '^[A-Za-z]:$') { $HubDir = $HubDir + '\' }
$InstallDir = $InstallDir.Trim().TrimEnd("\", "/")
if ($InstallDir -match '^[A-Za-z]:$') { $InstallDir = $InstallDir + '\' }
$StateDir = $StateDir.Trim().TrimEnd("\", "/")
if ($StateDir -match '^[A-Za-z]:$') { $StateDir = $StateDir + '\' }
$isIsolatedLayout = (-not [string]::Equals($InstallDir, $defaultInstallDir.TrimEnd("\"), [System.StringComparison]::OrdinalIgnoreCase)) -or (-not [string]::Equals($StateDir, $defaultStateDir.TrimEnd("\"), [System.StringComparison]::OrdinalIgnoreCase))
if ($Quick -and $Verify) {
  [Console]::Error.WriteLine("ERROR: Conflicting options: cannot combine -Quick and -Verify.")
  exit 2
}
if ($GetReady -and ($InitRepair -or $IncludeSourceCheckout -or $Verify -or $OpenSetup)) {
  [Console]::Error.WriteLine("ERROR: Conflicting options: -GetReady cannot be combined with repair, verify, developer, or open-setup flags.")
  exit 2
}
if ($GetReady -and (-not [string]::IsNullOrWhiteSpace($OnlyChecks))) {
  [Console]::Error.WriteLine("ERROR: Conflicting options: -GetReady cannot be combined with -OnlyChecks (partial checks never pass Get Ready).")
  exit 2
}
if ($CheckOnly -and ($InitRepair -or $IncludeSourceCheckout -or $OpenSetup)) {
  [Console]::Error.WriteLine("ERROR: Conflicting options: -CheckOnly cannot be combined with -InitRepair, -IncludeSourceCheckout, or -OpenSetup.")
  exit 2
}
$isGetReadyMode = [bool]$GetReady
$isInitRepairMode = [bool]$InitRepair -and (-not $isGetReadyMode)
if ($isGetReadyMode) {
  $CheckOnly = $true
  $isQuickMode = $true
  $isVerifyMode = $false
} else {
  $isQuickMode = [bool]$Quick -and (-not [bool]$Verify)
  $isVerifyMode = [bool]$Verify
}
$script:totalSections = 6
$script:sectionIndex = 0
$scriptRootDir = if (-not [string]::IsNullOrWhiteSpace($PSScriptRoot)) { $PSScriptRoot } else { (Get-Location).Path }
$warnings = New-Object System.Collections.Generic.List[string]
$attemptEvents = New-Object System.Collections.Generic.List[string]
$checkResults = New-Object System.Collections.Generic.List[object]
$attemptSaved = $true
$attemptFinished = $false
$attemptResult = "IN_PROGRESS"
$attemptExitCode = ""
$attemptPhase = "start"
$attemptNextAction = ""
$attemptLastVerifiedChange = ""
$attemptSummary = "Starting laptop check"
$attemptStartedIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
$attemptStartedMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$deadlineTotalMs = if ($DeadlineSec -gt 0) { [long]$DeadlineSec * [long]1000 } else { [long]15000 }
$localChecksMs = [long]0
$robotReadMs = [long]0
$displayMs = [long]0
$attemptProcStartMs = [long]0
try {
  $procStartUtc = (Get-Process -Id $PID).StartTime.ToUniversalTime()
  $attemptProcStartMs = ([DateTimeOffset]$procStartUtc).ToUnixTimeMilliseconds()
} catch {
  $attemptProcStartMs = [long]0
}
$launchOriginMs = if ($attemptProcStartMs -gt [long]0 -and $attemptProcStartMs -lt $attemptStartedMs) { $attemptProcStartMs } else { $attemptStartedMs }
$effectiveLaunchArgMs = $LaunchEpochMs
if ($effectiveLaunchArgMs -le [long]0 -and $isGetReadyMode -and (-not [string]::IsNullOrWhiteSpace($env:FLUX_LAUNCH_EPOCH_MS))) {
  $parsedEnvMs = [long]0
  if ([long]::TryParse($env:FLUX_LAUNCH_EPOCH_MS.Trim(), [ref]$parsedEnvMs) -and $parsedEnvMs -gt [long]0) {
    $effectiveLaunchArgMs = $parsedEnvMs
  }
}
if ($effectiveLaunchArgMs -gt [long]0 -and $effectiveLaunchArgMs -le $attemptStartedMs) {
  $launchOriginMs = $effectiveLaunchArgMs
} elseif ($isGetReadyMode) {
  $rawCmdTime = if (-not [string]::IsNullOrWhiteSpace($CmdStartTime)) { $CmdStartTime.Trim() } elseif (-not [string]::IsNullOrWhiteSpace($env:FLUX_CMD_START_TIME)) { $env:FLUX_CMD_START_TIME.Trim() } else { "" }
  if ($rawCmdTime -match '^(\d{1,2}):(\d{2}):(\d{2})[.,](\d{1,3})$') {
    try {
      $hh = [int]$Matches[1]; $mm = [int]$Matches[2]; $ss = [int]$Matches[3]
      $frac = $Matches[4]
      $ms = if ($frac.Length -eq 1) { [int]$frac * 100 } elseif ($frac.Length -eq 2) { [int]$frac * 10 } else { [int]$frac }
      $nowLocal = Get-Date
      $candLocal = New-Object DateTime($nowLocal.Year, $nowLocal.Month, $nowLocal.Day, $hh, $mm, $ss, $ms, [DateTimeKind]::Local)
      if (($candLocal - $nowLocal).TotalHours -gt 12.0) { $candLocal = $candLocal.AddDays(-1) }
      $candMs = ([DateTimeOffset]$candLocal.ToUniversalTime()).ToUnixTimeMilliseconds()
      if ($candMs -gt [long]0 -and $candMs -le $launchOriginMs -and ($attemptStartedMs - $candMs) -lt [long]300000) {
        $launchOriginMs = $candMs
      }
    } catch { }
  }
  if ($LaunchedDirectly) {
    try {
      $selfWmi = Get-CimInstance Win32_Process -Filter "ProcessId=$PID" -ErrorAction Stop
      if ($selfWmi -and $selfWmi.ParentProcessId -gt 0) {
        $parentWmi = Get-CimInstance Win32_Process -Filter ("ProcessId=" + [int]$selfWmi.ParentProcessId) -ErrorAction Stop
        $parentCl = if ($parentWmi) { [string]$parentWmi.CommandLine } else { "" }
        if ($parentWmi -and ($parentWmi.Name -ieq "cmd.exe") -and ($parentCl -match '(?i)(check-laptop\.cmd|Start-Practice\.cmd)')) {
          $parentProc = Get-Process -Id ([int]$selfWmi.ParentProcessId) -ErrorAction Stop
          $pStartMs = ([DateTimeOffset]$parentProc.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds()
          if ($pStartMs -gt [long]0 -and $pStartMs -le $launchOriginMs -and ($attemptStartedMs - $pStartMs) -lt [long]300000) {
            $launchOriginMs = $pStartMs
          }
        }
      }
    } catch { }
  }
}
$deadlineEndMs = $launchOriginMs + $deadlineTotalMs
$rawAttemptId = $AttemptId
$attemptId = ""
if (-not [string]::IsNullOrWhiteSpace($rawAttemptId)) {
  $candId = $rawAttemptId.Trim()
  if (($candId -match '^[A-Za-z0-9._-]{4,96}$') -and (-not $candId.Contains(".."))) {
    $attemptId = $candId
  }
}
if ([string]::IsNullOrEmpty($attemptId)) {
  $attemptId = "{0}_LAPTOP_SETUP_{1}_{2}" -f (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmss-fff"), $PID, ([Guid]::NewGuid().ToString("N").Substring(0, 8))
}
$rawParentAttemptId = $ParentAttemptId
$parentAttemptId = ""
if (-not [string]::IsNullOrWhiteSpace($rawParentAttemptId)) {
  $candParent = $rawParentAttemptId.Trim()
  if (($candParent -match '^[A-Za-z0-9._-]{4,96}$') -and (-not $candParent.Contains("..")) -and ($candParent -ne $attemptId)) {
    $parentAttemptId = $candParent
  }
}
$trayAttemptId = if (-not [string]::IsNullOrEmpty($parentAttemptId)) { $parentAttemptId } else { $attemptId }
$attemptsRoot = Join-Path $StateDir "attempts"
$attemptDir = Join-Path $attemptsRoot $attemptId
$existingEventsPath = Join-Path $attemptDir "events.log"
if (Test-Path -LiteralPath $existingEventsPath -PathType Leaf) {
  try {
    foreach ($evLine in (Get-Content -LiteralPath $existingEventsPath -Encoding UTF8 -ErrorAction Stop)) {
      if (-not [string]::IsNullOrWhiteSpace($evLine)) {
        $attemptEvents.Add($evLine) | Out-Null
      }
    }
  } catch { }
}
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
$script:totalSections = if ($SkipRobotCheck -or (-not (Should-RunCheck "robot_diag"))) { 5 } else { 6 }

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

function Test-FileMatchesExpectedHash([string]$FilePath, [string]$ExpectedUpperSha) {
  if ([string]::IsNullOrWhiteSpace($FilePath) -or [string]::IsNullOrWhiteSpace($ExpectedUpperSha)) { return $false }
  if (-not (Test-Path -LiteralPath $FilePath -PathType Leaf)) { return $false }
  try {
    $actual = (Get-FileHash -LiteralPath $FilePath -Algorithm SHA256 -ErrorAction Stop).Hash.ToUpperInvariant()
    return [string]::Equals($actual, $ExpectedUpperSha.Trim(), [System.StringComparison]::OrdinalIgnoreCase)
  } catch {
    return $false
  }
}

function Read-StagedBundleCache([string]$CachePath) {
  $empty = @{
    jarSha256      = ""
    jarVersion     = ""
    selfTestOk     = $false
    tunerDetail    = ""
    tunerCheckedMs = [long]0
  }
  if ([string]::IsNullOrWhiteSpace($CachePath) -or (-not (Test-Path -LiteralPath $CachePath -PathType Leaf))) {
    return $empty
  }
  try {
    $obj = (Get-Content -LiteralPath $CachePath -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json -ErrorAction Stop
    if ($null -eq $obj) { return $empty }
    $parsed = @{
      jarSha256      = ""
      jarVersion     = ""
      selfTestOk     = $false
      tunerDetail    = ""
      tunerCheckedMs = [long]0
    }
    if ($null -ne $obj.jarSha256) { $parsed.jarSha256 = [string]$obj.jarSha256 }
    if ($null -ne $obj.jarVersion) { $parsed.jarVersion = [string]$obj.jarVersion }
    if ($null -ne $obj.selfTestOk) { $parsed.selfTestOk = [bool]$obj.selfTestOk }
    if ($null -ne $obj.tunerDetail) { $parsed.tunerDetail = [string]$obj.tunerDetail }
    if ($null -ne $obj.tunerCheckedMs) { $parsed.tunerCheckedMs = [long]$obj.tunerCheckedMs }
    return $parsed
  } catch {
    return $empty
  }
}

function Write-StagedBundleCache([string]$CachePath, [hashtable]$Cache) {
  if ([string]::IsNullOrWhiteSpace($CachePath) -or $null -eq $Cache) { return }
  $selfFlag = if ([bool]$Cache.selfTestOk) { "true" } else { "false" }
  $json = @"
{
  "jarSha256": "$(Escape-JsonString ([string]$Cache.jarSha256))",
  "jarVersion": "$(Escape-JsonString ([string]$Cache.jarVersion))",
  "selfTestOk": $selfFlag,
  "tunerDetail": "$(Escape-JsonString ([string]$Cache.tunerDetail))",
  "tunerCheckedMs": $([long]$Cache.tunerCheckedMs)
}
"@
  try { Write-TextAtomic $CachePath $json } catch { }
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
    if ($_.Name -eq $attemptId -or ((-not [string]::IsNullOrEmpty($parentAttemptId)) -and ($_.Name -eq $parentAttemptId))) { return }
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
      if ($updated -match '"nextAction"\s*:\s*"[^"]*"') {
        $updated = $updated -replace '"nextAction"\s*:\s*"[^"]*"', '"nextAction": "Re-run Start Practice to inspect status before making changes."'
      }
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
  $safePhase = ConvertTo-SanitizedLine $attemptPhase
  $safeNext = ConvertTo-SanitizedLine $attemptNextAction
  $safeLastVer = ConvertTo-SanitizedLine $attemptLastVerifiedChange
  $json = @"
{
  "attemptId": "$(Escape-JsonString $attemptId)",
  "parentAttemptId": "$(Escape-JsonString $parentAttemptId)",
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
  "lastPhase": "$(Escape-JsonString $safePhase)",
  "lastVerifiedChange": "$(Escape-JsonString $safeLastVer)",
  "nextAction": "$(Escape-JsonString $safeNext)",
  "exitCode": "$(Escape-JsonString $attemptExitCode)",
  "summary": "$(Escape-JsonString $safeSummary)"
}
"@
  $parentLine = if (-not [string]::IsNullOrEmpty($parentAttemptId)) { @("Parent Attempt ID    : $parentAttemptId") } else { @() }
  $rep = @(
    "FLUX 10413 — FluxTray Attempt Report",
    "====================================",
    "Attempt ID           : $attemptId"
  ) + $parentLine + @(
    "Operation            : LAPTOP_SETUP",
    "Result               : $attemptResult",
    "Phase                : $safePhase",
    "Started (UTC)        : $attemptStartedIso",
    "Finished (UTC)       : $finIso",
    "Intended Robot       : $RobotId",
    "Last Verified Change : $safeLastVer",
    "Summary              : $safeSummary",
    "Next Action          : $safeNext",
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
  $script:attemptPhase = $Phase
  $script:attemptSummary = $Detail
  Write-AttemptFiles $line
}

function Append-LinkedParentOutcome([string]$Phase, [string]$Outcome, [string]$NextAction, [string]$Detail, [bool]$AppendLogsOnly = $false) {
  if ([string]::IsNullOrEmpty($parentAttemptId)) { return }
  $pDir = Join-Path $attemptsRoot $parentAttemptId
  $pJson = Join-Path $pDir "attempt.json"
  if (-not (Test-Path -LiteralPath $pJson -PathType Leaf)) { return }
  $nowIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ss.fffZ")
  $nowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
  $safePhase = ConvertTo-SanitizedLine $Phase
  $safeOutcome = ConvertTo-SanitizedLine $Outcome
  $safeNext = ConvertTo-SanitizedLine $NextAction
  $safeDetail = ConvertTo-SanitizedLine $Detail
  $evLine = "$nowIso [PHASE] $safePhase ($safeOutcome, child=$attemptId): $safeDetail"
  try {
    [System.IO.File]::AppendAllText((Join-Path $pDir "events.log"), $evLine + "`n", $utf8NoBom)
    $pRep = Join-Path $pDir "report.txt"
    if (Test-Path -LiteralPath $pRep -PathType Leaf) {
      $footer = "`n$evLine`nLinked Outcome       : $safeOutcome (child=$attemptId)`nNext Action          : $safeNext`n"
      [System.IO.File]::AppendAllText($pRep, $footer, $utf8NoBom)
    }
    if ($AppendLogsOnly) { return }
    $raw = Get-Content -LiteralPath $pJson -Raw -Encoding UTF8 -ErrorAction Stop
    $updated = $raw -replace '"updatedAtEpochMs"\s*:\s*\d+', ('"updatedAtEpochMs": ' + $nowMs)
    if ($updated -match '"lastPhase"\s*:\s*"(?:\\.|[^"\\])*"') {
      $repPhase = ('"lastPhase": "' + (Escape-JsonString $safePhase) + '"').Replace('$', '$$')
      $updated = $updated -replace '"lastPhase"\s*:\s*"(?:\\.|[^"\\])*"', $repPhase
    }
    if ($updated -match '"nextAction"\s*:\s*"(?:\\.|[^"\\])*"') {
      $repNext = ('"nextAction": "' + (Escape-JsonString $safeNext) + '"').Replace('$', '$$')
      $updated = $updated -replace '"nextAction"\s*:\s*"(?:\\.|[^"\\])*"', $repNext
    }
    if ($updated -match '"linkedOutcome"\s*:\s*"(?:\\.|[^"\\])*"') {
      $repOutcome = ('"linkedOutcome": "' + (Escape-JsonString $safeOutcome) + '"').Replace('$', '$$')
      $updated = $updated -replace '"linkedOutcome"\s*:\s*"(?:\\.|[^"\\])*"', $repOutcome
    } else {
      $closeIdx = $updated.LastIndexOf("}")
      if ($closeIdx -gt 0) {
        $before = $updated.Substring(0, $closeIdx).TrimEnd()
        $updated = $before + ",`n  `"linkedOutcome`": `"" + (Escape-JsonString $safeOutcome) + "`"`n}`n"
      }
    }
    Write-TextAtomic $pJson $updated
  } catch { }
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
  $script:sectionIndex++
  $pct = [int][Math]::Min(100, [Math]::Round(($script:sectionIndex * 100.0) / $script:totalSections))
  Write-Host ""
  Write-Host ("== [{0}/{1}] {2} ==" -f $script:sectionIndex, $script:totalSections, $Title) -ForegroundColor Cyan
  try {
    Write-Progress -Activity "FLUX 10413 - Start Practice" -Status $Title -PercentComplete $pct
  } catch { }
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
    ExitCode  = $code
    Output    = ($lines -join " ").Trim()
    RawOutput = ($lines -join "`n").Trim()
  }
}

function Get-RemainingDeadlineMs {
  $nowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
  if ($deadlineEndMs -le $nowMs) { return [long]0 }
  return ($deadlineEndMs - $nowMs)
}

function Format-WindowsArg([string]$Arg) {
  if ($null -eq $Arg) { return '""' }
  if ($Arg.Length -eq 0) { return '""' }
  if ($Arg -notmatch '[\s"]') { return $Arg }
  return '"' + ($Arg -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"'
}

function Invoke-NativeCaptureWithTimeout([string]$Exe, [string[]]$CommandArgs, [int]$TimeoutMs) {
  $resolvedExe = $Exe
  try {
    $cmdInfo = Get-Command $Exe -ErrorAction SilentlyContinue
    if ($cmdInfo -and (-not [string]::IsNullOrWhiteSpace($cmdInfo.Source))) {
      $resolvedExe = $cmdInfo.Source
    }
  } catch { }
  $quotedArgs = @()
  foreach ($a in $CommandArgs) {
    $quotedArgs += (Format-WindowsArg $a)
  }
  $psi = New-Object System.Diagnostics.ProcessStartInfo
  $psi.FileName = $resolvedExe
  $psi.Arguments = ($quotedArgs -join " ")
  $psi.UseShellExecute = $false
  $psi.CreateNoWindow = $true
  $psi.RedirectStandardInput = $true
  $psi.RedirectStandardOutput = $true
  $psi.RedirectStandardError = $true
  $proc = New-Object System.Diagnostics.Process
  $proc.StartInfo = $psi
  try {
    $null = $proc.Start()
    try { $proc.StandardInput.Close() } catch { }
    $outTask = $proc.StandardOutput.ReadToEndAsync()
    $errTask = $proc.StandardError.ReadToEndAsync()
    $bounded = if ($TimeoutMs -gt 0) { $TimeoutMs } else { 1 }
    $exited = $proc.WaitForExit($bounded)
    if (-not $exited) {
      try { & taskkill.exe /PID $proc.Id /T /F > $null 2>&1 } catch { }
      try { if (-not $proc.HasExited) { $proc.Kill() } } catch { }
      return [pscustomobject]@{ ExitCode = -124; Output = ""; RawOutput = ""; TimedOut = $true }
    }
    $drainMs = if ($isGetReadyMode) { [int][Math]::Max(1, [Math]::Min(150, (Get-RemainingDeadlineMs))) } else { 150 }
    $stdoutText = if ($outTask.Wait($drainMs)) { $outTask.Result } else { "" }
    $errDrainMs = if ($isGetReadyMode) { [int][Math]::Max(1, [Math]::Min(150, (Get-RemainingDeadlineMs))) } else { 150 }
    $stderrText = if ($errTask.Wait($errDrainMs)) { $errTask.Result } else { "" }
    $combined = ($stdoutText + "`n" + $stderrText).Trim()
    return [pscustomobject]@{
      ExitCode  = $proc.ExitCode
      Output    = ($combined -replace "\s+", " ").Trim()
      RawOutput = $combined
      TimedOut  = $false
    }
  } finally {
    try { $proc.Dispose() } catch { }
  }
}

function Test-InstalledManifest([string]$DirPath) {
  if ([string]::IsNullOrWhiteSpace($DirPath) -or (-not (Test-Path -LiteralPath $DirPath -PathType Container))) {
    return [pscustomobject]@{ Valid = $false; Reason = "Install directory is missing ($DirPath)."; StablePath = ""; StableName = ""; FileCount = 0 }
  }
  $manifestPath = [System.IO.Path]::Combine($DirPath, "installed-manifest.sha256")
  if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    return [pscustomobject]@{ Valid = $false; Reason = "Missing installed-manifest.sha256 (run Initialize/Repair once to verify and pin local files)."; StablePath = ""; StableName = ""; FileCount = 0 }
  }
  $entries = @{}
  try {
    foreach ($raw in @(Get-Content -LiteralPath $manifestPath -Encoding UTF8 -ErrorAction Stop)) {
      $line = if ($null -eq $raw) { "" } else { $raw.Trim() }
      if ([string]::IsNullOrEmpty($line) -or $line.StartsWith("#")) { continue }
      if ($line -notmatch '^([0-9a-fA-F]{64})\s+\*?(.+)$') {
        return [pscustomobject]@{ Valid = $false; Reason = "Malformed line in installed-manifest.sha256."; StablePath = ""; StableName = ""; FileCount = 0 }
      }
      $rel = $matches[2].Trim()
      if ($rel.Contains("..") -or $rel.Contains("\") -or $rel.Contains("/") -or $rel.Contains(":")) {
        return [pscustomobject]@{ Valid = $false; Reason = "Invalid path in installed-manifest.sha256: $rel."; StablePath = ""; StableName = ""; FileCount = 0 }
      }
      $entries[$rel] = $matches[1].ToUpperInvariant()
    }
  } catch {
    return [pscustomobject]@{ Valid = $false; Reason = "Could not read installed-manifest.sha256."; StablePath = ""; StableName = ""; FileCount = 0 }
  }
  if ($entries.Count -eq 0) {
    return [pscustomobject]@{ Valid = $false; Reason = "installed-manifest.sha256 is empty."; StablePath = ""; StableName = ""; FileCount = 0 }
  }
  foreach ($reqName in @("FluxTray.jar", "setup-ct-laptop.ps1", "check-laptop.cmd")) {
    if (-not $entries.ContainsKey($reqName)) {
      return [pscustomobject]@{ Valid = $false; Reason = "installed-manifest.sha256 is missing $reqName."; StablePath = ""; StableName = ""; FileCount = $entries.Count }
    }
  }
  $stableName = ""
  foreach ($k in $entries.Keys) {
    if ($k -match '^STABLE_.*_fluxpkg\.zip$') {
      $stableName = $k
      break
    }
  }
  if ([string]::IsNullOrEmpty($stableName)) {
    return [pscustomobject]@{ Valid = $false; Reason = "installed-manifest.sha256 has no pinned STABLE_*_fluxpkg.zip."; StablePath = ""; StableName = ""; FileCount = $entries.Count }
  }
  $problems = @()
  foreach ($rel in $entries.Keys) {
    $fp = [System.IO.Path]::Combine($DirPath, $rel)
    if (-not (Test-Path -LiteralPath $fp -PathType Leaf)) {
      $problems += ("missing " + $rel)
    } elseif (-not (Test-FileMatchesExpectedHash $fp $entries[$rel])) {
      $problems += ("checksum mismatch " + $rel)
    }
  }
  if ($problems.Count -gt 0) {
    return [pscustomobject]@{ Valid = $false; Reason = ($problems -join "; "); StablePath = ""; StableName = ""; FileCount = $entries.Count }
  }
  return [pscustomobject]@{
    Valid      = $true
    Reason     = "OK"
    StablePath = [System.IO.Path]::Combine($DirPath, $stableName)
    StableName = $stableName
    FileCount  = $entries.Count
  }
}

function Write-InstalledManifest([string]$DirPath, [string]$StableFileName) {
  $names = @("FluxTray.jar", "setup-ct-laptop.ps1", "check-laptop.cmd")
  if (-not [string]::IsNullOrWhiteSpace($StableFileName)) {
    $names += $StableFileName
  } else {
    $foundStable = Get-ChildItem -LiteralPath $DirPath -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    if ($foundStable) { $names += $foundStable.Name }
  }
  $lines = @("# Verified local FLUX 10413 manifest (generated by Initialize/Repair)")
  foreach ($n in $names) {
    $fp = [System.IO.Path]::Combine($DirPath, $n)
    if (Test-Path -LiteralPath $fp -PathType Leaf) {
      $sha = (Get-FileHash -LiteralPath $fp -Algorithm SHA256 -ErrorAction Stop).Hash.ToLowerInvariant()
      $lines += ("{0}  {1}" -f $sha, $n)
    }
  }
  $manifestPath = [System.IO.Path]::Combine($DirPath, "installed-manifest.sha256")
  Write-TextAtomic $manifestPath (($lines -join "`n") + "`n")
  return $manifestPath
}

function Install-GetReadyShortcuts([string]$InstallDirPath, [string]$ShortcutDirOverride = "", [string]$StateDirPath = "", [string]$HubDirPath = "", [bool]$Isolated = $false) {
  $created = @()
  $cleanInst = if (-not [string]::IsNullOrWhiteSpace($InstallDirPath)) { $InstallDirPath.Trim().TrimEnd("\", "/") } else { "" }
  $launcherPath = [System.IO.Path]::Combine($cleanInst, "check-laptop.cmd")
  if ([string]::IsNullOrEmpty($cleanInst) -or (-not (Test-Path -LiteralPath $launcherPath -PathType Leaf))) { return $created }
  $targets = @([System.IO.Path]::Combine($cleanInst, "Get Ready (FLUX 10413).lnk"))
  $extraDir = $ShortcutDirOverride
  if ([string]::IsNullOrWhiteSpace($extraDir) -and (-not $Isolated)) {
    try { $extraDir = [Environment]::GetFolderPath("Desktop") } catch { $extraDir = "" }
  }
  if (-not [string]::IsNullOrWhiteSpace($extraDir)) {
    $targets += [System.IO.Path]::Combine($extraDir, "Get Ready (FLUX 10413).lnk")
  }
  $scArgs = "--get-ready --interactive"
  if ($Isolated) {
    $scArgs = '{0} --install-dir "{1}"' -f $scArgs, $cleanInst
    if (-not [string]::IsNullOrWhiteSpace($StateDirPath)) {
      $scArgs = '{0} --state-dir "{1}"' -f $scArgs, $StateDirPath.Trim().TrimEnd("\", "/")
    }
    if (-not [string]::IsNullOrWhiteSpace($HubDirPath)) {
      $scArgs = '{0} --hub-dir "{1}"' -f $scArgs, $HubDirPath.Trim().TrimEnd("\", "/")
    }
  }
  $wsh = New-Object -ComObject WScript.Shell
  foreach ($lnkPath in $targets) {
    try {
      $lnkParent = Split-Path -Path $lnkPath -Parent
      if (-not [string]::IsNullOrWhiteSpace($lnkParent)) {
        New-Item -ItemType Directory -Force -Path $lnkParent | Out-Null
      }
      $sc = $wsh.CreateShortcut($lnkPath)
      $sc.TargetPath = $launcherPath
      $sc.Arguments = $scArgs
      $sc.WorkingDirectory = $cleanInst
      $sc.Description = "FLUX 10413 Get Ready (local check-only, no changes)"
      $sc.Save()
      $created += $lnkPath
    } catch { }
  }
  return $created
}

function Get-InterruptedSetupNote([string]$StateDirPath) {
  $sessPath = Join-Path $StateDirPath "setup-session.json"
  if (Test-Path -LiteralPath $sessPath -PathType Leaf) {
    try {
      $raw = Get-Content -LiteralPath $sessPath -Raw -Encoding UTF8 -ErrorAction Stop
      if ($raw -match '"status"\s*:\s*"(IN_PROGRESS|INTERRUPTED|COMPLETE_UNVERIFIED)"') {
        return "Prior robot setup session is $($Matches[1]); run full verification in Initialize/Repair (do not reinstall unless mismatched)."
      }
    } catch { }
  }
  return ""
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
  $elapsedSec = ([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $attemptStartedMs) / 1000.0
  if ($elapsedSec -lt 0) { $elapsedSec = 0.0 }
  $durText = [string]::Format([System.Globalization.CultureInfo]::InvariantCulture, "{0:F1}s (excludes menu wait)", $elapsedSec)
  $lines = New-Object System.Collections.Generic.List[string]
  $lines.Add("FLUX 10413 - Shareable Laptop Check Report") | Out-Null
  $lines.Add("==========================================") | Out-Null
  $lines.Add("(Private user paths, laptop name, and secrets are redacted; no Java required.)") | Out-Null
  $lines.Add("Attempt ID        : $attemptId") | Out-Null
  $lines.Add("Laptop ID         : $resolvedLaptopId") | Out-Null
  $lines.Add("Mode              : $ModeLabel") | Out-Null
  $lines.Add("Started (UTC)     : $attemptStartedIso") | Out-Null
  $lines.Add("Timestamp (UTC)   : $finIso") | Out-Null
  $lines.Add("Script Duration   : $durText") | Out-Null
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

function Test-SafeLaptopId([string]$Candidate) {
  if ([string]::IsNullOrWhiteSpace($Candidate)) { return $false }
  $c = $Candidate.Trim().ToLowerInvariant()
  if ($c.Length -lt 2 -or $c.Length -gt 32) { return $false }
  if ($c -notmatch '^[a-z0-9][a-z0-9-]*[a-z0-9]$') { return $false }
  if ($c -eq "unknown" -or $c -eq "laptop" -or $c -eq "localhost") { return $false }
  if (-not [string]::IsNullOrWhiteSpace($env:COMPUTERNAME) -and [string]::Equals($c, $env:COMPUTERNAME.Trim(), [System.StringComparison]::OrdinalIgnoreCase)) { return $false }
  if (-not [string]::IsNullOrWhiteSpace($env:USERNAME) -and [string]::Equals($c, $env:USERNAME.Trim(), [System.StringComparison]::OrdinalIgnoreCase)) { return $false }
  return $true
}

function ConvertTo-SafeLaptopId([string]$Raw) {
  if ([string]::IsNullOrWhiteSpace($Raw)) { return "" }
  $norm = ($Raw.Trim().ToLowerInvariant() -replace '[^a-z0-9-]+', '-').Trim('-')
  if ($norm.Length -gt 32) { $norm = $norm.Substring(0, 32).Trim('-') }
  if (Test-SafeLaptopId $norm) { return $norm }
  return ""
}

function Resolve-LaptopId([string]$InstallDirPath, [string]$Requested, [bool]$ReadOnly) {
  $idFile = Join-Path $InstallDirPath "laptop-id.txt"
  if (-not [string]::IsNullOrWhiteSpace($Requested)) {
    $cleanReq = ConvertTo-SafeLaptopId $Requested
    if (-not [string]::IsNullOrEmpty($cleanReq)) {
      if (-not $ReadOnly) {
        try { Write-TextAtomic $idFile ($cleanReq + "`n") } catch { }
      }
      return $cleanReq
    }
    Write-Warning "Ignoring unsafe or PII-matching -LaptopId value (use 2-32 lowercase letters, digits, or hyphens, not computer/user name)."
  }
  if (Test-Path -LiteralPath $idFile) {
    try {
      $first = (Get-Content -LiteralPath $idFile -Encoding UTF8 -ErrorAction Stop | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -First 1)
      $cleanSaved = ConvertTo-SafeLaptopId $first
      if (-not [string]::IsNullOrEmpty($cleanSaved)) { return $cleanSaved }
    } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($env:FLUX_LAPTOP_ID)) {
    $cleanEnv = ConvertTo-SafeLaptopId $env:FLUX_LAPTOP_ID
    if (-not [string]::IsNullOrEmpty($cleanEnv)) {
      if (-not $ReadOnly) {
        try { Write-TextAtomic $idFile ($cleanEnv + "`n") } catch { }
      }
      return $cleanEnv
    }
  }
  if ($ReadOnly) { return "unassigned" }
  $generated = "laptop-" + ([Guid]::NewGuid().ToString("N").Substring(0, 6).ToLowerInvariant())
  try { Write-TextAtomic $idFile ($generated + "`n") } catch { }
  return $generated
}

function Resolve-JavawPath([string]$FallbackJavaw) {
  if (-not [string]::IsNullOrWhiteSpace($FallbackJavaw) -and (Test-Path -LiteralPath $FallbackJavaw)) {
    return $FallbackJavaw
  }
  $javawCmd = Get-Command javaw -ErrorAction SilentlyContinue
  if ($javawCmd -and -not [string]::IsNullOrWhiteSpace($javawCmd.Source) -and (Test-Path -LiteralPath $javawCmd.Source)) {
    return $javawCmd.Source
  }
  $jCmd = Get-Command java -ErrorAction SilentlyContinue
  if ($jCmd -and -not [string]::IsNullOrWhiteSpace($jCmd.Source)) {
    $sibling = Join-Path (Split-Path -Path $jCmd.Source -Parent) "javaw.exe"
    if (Test-Path -LiteralPath $sibling) { return $sibling }
  }
  return $FallbackJavaw
}

function Get-RunningFluxTrayProcesses([string]$MatchInstallDir = "", [string]$MatchStateDir = "") {
  $raw = @()
  try {
    $raw = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction Stop)
  } catch {
    try {
      $raw = @(Get-WmiObject Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction Stop)
    } catch {
      $raw = @()
    }
  }
  # Avoid @($list) on New-Object List[object] (PowerShell #27558: "Argument types do not match").
  $matched = @()
  foreach ($p in $raw) {
    if ($null -eq $p) { continue }
    $cl = [string]$p.CommandLine
    if ([string]::IsNullOrWhiteSpace($cl)) { continue }
    if ($p.ProcessId -eq $PID) { continue }
    if ($cl -notmatch '(?i)(?:^|[\s"\\/])FluxTray\.jar(?:$|[\s"])') { continue }
    if ($cl -match '(?i)(?:^|\s)--(self-test|version|print-ui-labels|help)(?:$|\s)') { continue }
    if ((-not [string]::IsNullOrWhiteSpace($MatchInstallDir)) -or (-not [string]::IsNullOrWhiteSpace($MatchStateDir))) {
      $scopeHit = $false
      if (-not [string]::IsNullOrWhiteSpace($MatchInstallDir)) {
        $expJar = [System.IO.Path]::Combine($MatchInstallDir.Trim().TrimEnd("\", "/"), "FluxTray.jar")
        if ($cl.IndexOf($expJar, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $scopeHit = $true }
      }
      if ((-not $scopeHit) -and (-not [string]::IsNullOrWhiteSpace($MatchStateDir))) {
        $expSt = $MatchStateDir.Trim().TrimEnd("\", "/")
        if ($cl.IndexOf($expSt, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $scopeHit = $true }
      }
      if (-not $scopeHit) { continue }
    }
    $matched += $p
  }
  return $matched
}

function Get-FluxTrayStopBlockReason([string]$StateDirPath, [object[]]$Procs) {
  $pidSet = New-Object "System.Collections.Generic.HashSet[int]"
  if ($null -ne $Procs) {
    foreach ($p in $Procs) {
      if ($null -eq $p) { continue }
      $pidSet.Add([int]$p.ProcessId) | Out-Null
      $cl = [string]$p.CommandLine
      if ($cl -match '(?i)(?:^|\s)--(deploy|pull-logs|pull|push-configs|switch-[a-z-]+|set-mode|promote-tuning|restore-stable|rollback|sync-pending|bootstrap-roborio|self-update)(?:$|\s)') {
        return "BUSY:FluxTray CLI operation ($($Matches[1])) is in progress."
      }
    }
  }
  $statusFile = Join-Path $StateDirPath "tray-runtime-status.txt"
  if (Test-Path -LiteralPath $statusFile) {
    try {
      $kv = @{}
      foreach ($line in (Get-Content -LiteralPath $statusFile -Encoding UTF8 -ErrorAction Stop)) {
        $eq = $line.IndexOf("=")
        if ($eq -gt 0) {
          $kv[$line.Substring(0, $eq).Trim().ToUpperInvariant()] = $line.Substring($eq + 1).Trim()
        }
      }
      $trust = $true
      if ($kv.ContainsKey("PID")) {
        $stPid = 0
        if ([int]::TryParse($kv["PID"], [ref]$stPid) -and $stPid -gt 0 -and $pidSet.Count -gt 0) {
          $trust = $pidSet.Contains($stPid)
        }
      }
      if ($trust) {
        if ($kv["ENABLED"] -eq "true") {
          return "Robot is ENABLED; disable the robot in Driver Station before repairing FluxTray."
        }
        if ($kv["FMS"] -eq "true") {
          return "Robot is connected to FMS (field); disconnect from FMS before repairing FluxTray."
        }
        if ($kv["BUSY"] -eq "true") {
          return "BUSY:FluxTray is actively saving or transferring files."
        }
        if ($kv["RECORDING"] -eq "true") {
          return "BUSY:FluxTray is actively recording driver audio."
        }
      }
    } catch { }
  }
  $attRoot = Join-Path $StateDirPath "attempts"
  if (Test-Path -LiteralPath $attRoot) {
    foreach ($dir in @(Get-ChildItem -LiteralPath $attRoot -Directory -ErrorAction SilentlyContinue)) {
      $jp = Join-Path $dir.FullName "attempt.json"
      if (-not (Test-Path -LiteralPath $jp)) { continue }
      try {
        $raw = Get-Content -LiteralPath $jp -Raw -Encoding UTF8
        if ($raw -notmatch '"result"\s*:\s*"IN_PROGRESS"') { continue }
        $kind = ""
        if ($raw -match '"kind"\s*:\s*"([^"]+)"') { $kind = $Matches[1] }
        if ($kind -eq "LAPTOP_SETUP") { continue }
        $recPid = 0
        if ($raw -match '"pid"\s*:\s*(\d+)') { $recPid = [int]$Matches[1] }
        if ($recPid -le 0) { continue }
        $live = Get-Process -Id $recPid -ErrorAction SilentlyContinue
        if (-not $live) { continue }
        $sameStart = $true
        if ($raw -match '"processStartEpochMs"\s*:\s*(\d+)') {
          $recStart = [long]$Matches[1]
          if ($recStart -gt 0) {
            try {
              $liveStart = ([DateTimeOffset]$live.StartTime.ToUniversalTime()).ToUnixTimeMilliseconds()
              $sameStart = ([Math]::Abs($liveStart - $recStart) -le 2000)
            } catch {
              $sameStart = $false
            }
          }
        }
        if ($sameStart) {
          return "BUSY:FluxTray has an active $kind operation in progress."
        }
      } catch { }
    }
  }
  return ""
}

function Test-FileUnlocked([string]$FilePath) {
  if ([string]::IsNullOrWhiteSpace($FilePath) -or (-not (Test-Path -LiteralPath $FilePath))) { return $true }
  try {
    $fs = [System.IO.File]::Open($FilePath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
    $fs.Close()
    return $true
  } catch {
    return $false
  }
}

function Stop-FluxTrayIfRunning([string]$StateDirPath, [string]$JarPath, [string]$ScopeInstallDir = "", [string]$ScopeStateDir = "") {
  $procs = @(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir)
  if ($procs.Count -eq 0) {
    return [pscustomobject]@{ WasRunning = $false; Stopped = $false; Blocked = $false; Reason = "" }
  }
  $block = Get-FluxTrayStopBlockReason $StateDirPath $procs
  $waited = 0
  while ($block.StartsWith("BUSY:") -and $waited -lt 10) {
    Write-Host ("  [WAIT] {0} Waiting ({1}/10 s)..." -f $block.Substring(5), ($waited + 1)) -ForegroundColor Yellow
    Start-Sleep -Seconds 1
    $waited++
    $procs = @(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir)
    if ($procs.Count -eq 0) {
      return [pscustomobject]@{ WasRunning = $true; Stopped = $true; Blocked = $false; Reason = "FluxTray exited while waiting." }
    }
    $block = Get-FluxTrayStopBlockReason $StateDirPath $procs
  }
  if (-not [string]::IsNullOrEmpty($block)) {
    $clean = if ($block.StartsWith("BUSY:")) { $block.Substring(5) } else { $block }
    return [pscustomobject]@{ WasRunning = $true; Stopped = $false; Blocked = $true; Reason = $clean }
  }

  Write-Host ("  [INFO] Stopping {0} running FluxTray.jar process(es) before update..." -f $procs.Count) -ForegroundColor Cyan
  foreach ($p in $procs) {
    try {
      $gp = Get-Process -Id ([int]$p.ProcessId) -ErrorAction SilentlyContinue
      if ($gp) { $gp.CloseMainWindow() | Out-Null }
    } catch { }
  }
  for ($i = 0; $i -lt 8; $i++) {
    if (@(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir).Count -eq 0) { break }
    Start-Sleep -Milliseconds 500
  }
  foreach ($p in @(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir)) {
    try { Stop-Process -Id ([int]$p.ProcessId) -ErrorAction SilentlyContinue } catch { }
  }
  for ($i = 0; $i -lt 6; $i++) {
    if (@(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir).Count -eq 0) { break }
    Start-Sleep -Milliseconds 500
  }
  foreach ($p in @(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir)) {
    try { Stop-Process -Id ([int]$p.ProcessId) -Force -ErrorAction SilentlyContinue } catch { }
  }
  $lockPath = Join-Path $StateDirPath "fluxtray.lock"
  for ($i = 0; $i -lt 10; $i++) {
    if ((@(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir).Count -eq 0) -and (Test-FileUnlocked $JarPath) -and (Test-FileUnlocked $lockPath)) {
      break
    }
    Start-Sleep -Milliseconds 500
  }
  if ((@(Get-RunningFluxTrayProcesses $ScopeInstallDir $ScopeStateDir).Count -gt 0) -or (-not (Test-FileUnlocked $JarPath))) {
    return [pscustomobject]@{ WasRunning = $true; Stopped = $false; Blocked = $true; Reason = "FluxTray.jar is still running or locked after stop attempt." }
  }
  return [pscustomobject]@{ WasRunning = $true; Stopped = $true; Blocked = $false; Reason = "Stopped FluxTray.jar cleanly." }
}

function Sync-PendingLaptopChecks([string]$HubDirPath, [string]$ResolvedLaptopId, [string]$PendingDirPath) {
  $safeId = if (Test-SafeLaptopId $ResolvedLaptopId) { $ResolvedLaptopId.Trim().ToLowerInvariant() } else { "unassigned" }
  if (-not (Test-Path -LiteralPath $PendingDirPath)) {
    return [pscustomobject]@{ Status = "NONE"; Detail = "No pending laptop-check reports." }
  }
  $pendingFiles = @(Get-ChildItem -LiteralPath $PendingDirPath -File -ErrorAction SilentlyContinue | Where-Object { $_.Extension -eq ".txt" -or $_.Extension -eq ".json" })
  if ($pendingFiles.Count -eq 0) {
    return [pscustomobject]@{ Status = "NONE"; Detail = "No pending laptop-check reports." }
  }
  if ([string]::IsNullOrWhiteSpace($HubDirPath) -or (-not (Test-Path -LiteralPath $HubDirPath))) {
    return [pscustomobject]@{ Status = "QUEUED"; Detail = "Queued — Drive Hub unavailable; $($pendingFiles.Count) file(s) saved locally in $PendingDirPath." }
  }
  try {
    $hubFull = [System.IO.Path]::GetFullPath($HubDirPath).TrimEnd("\")
    $codeFull = [System.IO.Path]::GetFullPath((Join-Path $hubFull "code")).TrimEnd("\") + "\"
    $destDir = [System.IO.Path]::GetFullPath((Join-Path (Join-Path $hubFull "laptop-checks") $safeId))
    if (($destDir + "\").StartsWith($codeFull, [System.StringComparison]::OrdinalIgnoreCase)) {
      return [pscustomobject]@{ Status = "QUEUED"; Detail = "Queued — Refused to write laptop-checks inside code/ inbox." }
    }
    New-Item -ItemType Directory -Force -Path $destDir | Out-Null
    $synced = 0
    $failed = 0
    foreach ($f in $pendingFiles) {
      $destFile = Join-Path $destDir $f.Name
      $tmpDest = $destFile + "." + $PID + ".tmp"
      try {
        $alreadyOk = (Test-Path -LiteralPath $destFile) -and (Test-SameFileHash $f.FullName $destFile)
        if (-not $alreadyOk) {
          Copy-Item -LiteralPath $f.FullName -Destination $tmpDest -Force -ErrorAction Stop
          Move-Item -LiteralPath $tmpDest -Destination $destFile -Force -ErrorAction Stop
        }
        if ((Test-Path -LiteralPath $destFile) -and (Test-SameFileHash $f.FullName $destFile)) {
          Remove-Item -LiteralPath $f.FullName -Force -ErrorAction SilentlyContinue
          $synced++
        } else {
          $failed++
        }
      } catch {
        try {
          if (Test-Path -LiteralPath $tmpDest) {
            Remove-Item -LiteralPath $tmpDest -Force -ErrorAction SilentlyContinue
          }
        } catch { }
        $failed++
      }
    }
    if ($failed -eq 0) {
      return [pscustomobject]@{ Status = "COPIED_TO_TEAM_FOLDER"; Detail = "Copied to team folder: laptop-checks\$safeId\ ($synced file(s); not yet mentor confirmed on another device)." }
    }
    return [pscustomobject]@{ Status = "QUEUED"; Detail = "Queued — Copied $synced file(s) to laptop-checks\$safeId\; $failed file(s) remain queued locally." }
  } catch {
    return [pscustomobject]@{ Status = "QUEUED"; Detail = "Queued — Could not copy to Drive ($($_.Exception.Message)); $($pendingFiles.Count) file(s) remain queued locally." }
  }
}

function Wait-ForSetupWizardAck([string]$StateDirPath, [string]$RequestId, [int]$TimeoutSec) {
  if ([string]::IsNullOrWhiteSpace($RequestId)) {
    return [pscustomobject]@{ Matched = $false; Status = "FAILED"; Detail = "Missing wizard request ID." }
  }
  $ackPath = [System.IO.Path]::Combine($StateDirPath, "open-setup.ack")
  $sec = [Math]::Max(0, $TimeoutSec)
  $deadline = [DateTimeOffset]::UtcNow.AddSeconds($sec)
  do {
    if (Test-Path -LiteralPath $ackPath -PathType Leaf) {
      try {
        $kv = @{}
        foreach ($line in (Get-Content -LiteralPath $ackPath -Encoding UTF8 -ErrorAction Stop)) {
          $eq = $line.IndexOf("=")
          if ($eq -gt 0) {
            $kv[$line.Substring(0, $eq).Trim().ToUpperInvariant()] = $line.Substring($eq + 1).Trim()
          }
        }
        if ($kv.ContainsKey("REQUEST_ID") -and $kv["REQUEST_ID"] -eq $RequestId) {
          $st = if ($kv.ContainsKey("STATUS")) { $kv["STATUS"].ToUpperInvariant() } else { "UNKNOWN" }
          $det = if ($kv.ContainsKey("DETAIL")) { $kv["DETAIL"] } else { "" }
          return [pscustomobject]@{ Matched = $true; Status = $st; Detail = $det }
        }
      } catch { }
    }
    if ([DateTimeOffset]::UtcNow -ge $deadline) { break }
    Start-Sleep -Milliseconds 250
  } while ($true)
  return [pscustomobject]@{ Matched = $false; Status = "TIMEOUT"; Detail = "Timed out after $sec s waiting for FluxTray wizard acknowledgement ($RequestId)." }
}

function Test-VerifiedBundle([string]$DirPath, [bool]$SkipUnusedStableHash = $false) {
  if ([string]::IsNullOrWhiteSpace($DirPath) -or (-not (Test-Path -LiteralPath $DirPath -PathType Container))) {
    return [pscustomobject]@{ Valid = $false; Version = ""; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "Bundle directory missing." }
  }
  $version = [System.IO.Path]::GetFileName($DirPath.TrimEnd("\", "/"))
  $markers = Get-ChildItem -LiteralPath $DirPath -File -ErrorAction SilentlyContinue | Where-Object {
    $_.Name -match '\.(part|tmp|gdownload|partial|crdownload|download)$'
  }
  if ($markers) {
    return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "Partial sync marker present (Drive still syncing)." }
  }
  $manifestPath = [System.IO.Path]::Combine($DirPath, "bundle-manifest.sha256")
  if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "Missing bundle-manifest.sha256." }
  }
  $files = @{}
  $hashes = @{}
  $missing = @()
  $mismatched = @()
  $rawLines = Get-Content -LiteralPath $manifestPath -Encoding UTF8 -ErrorAction Stop
  foreach ($raw in $rawLines) {
    $line = if ($null -eq $raw) { "" } else { $raw.Trim() }
    if ([string]::IsNullOrEmpty($line) -or $line.StartsWith("#")) { continue }
    if ($line -notmatch '^([0-9a-fA-F]{64})\s+\*?(.+)$') {
      return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "Malformed line in bundle-manifest.sha256." }
    }
    $expectedHash = $matches[1].ToUpperInvariant()
    $relName = $matches[2].Trim()
    if ($relName.Contains("..") -or $relName.Contains("\") -or $relName.Contains("/") -or $relName.Contains(":")) {
      return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "Invalid file path in manifest: $relName." }
    }
    $fullPath = [System.IO.Path]::Combine($DirPath, $relName)
    if (-not (Test-Path -LiteralPath $fullPath -PathType Leaf)) {
      $missing += $relName
      continue
    }
    $skipThis = $SkipUnusedStableHash -and ($relName -match '^STABLE_.*_fluxpkg\.zip$')
    if (-not $skipThis) {
      $actualHash = (Get-FileHash -LiteralPath $fullPath -Algorithm SHA256 -ErrorAction Stop).Hash.ToUpperInvariant()
      if ($actualHash -ne $expectedHash) {
        $mismatched += $relName
        continue
      }
      $files[$relName] = $fullPath
      $hashes[$relName] = $expectedHash
    }
  }
  if ($files.Count -eq 0 -and $missing.Count -eq 0 -and $mismatched.Count -eq 0) {
    return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = @{}; Hashes = @{}; Reason = "bundle-manifest.sha256 is empty." }
  }
  if ($missing.Count -gt 0 -or $mismatched.Count -gt 0) {
    $parts = @()
    if ($missing.Count -gt 0) { $parts += ("missing: " + ($missing -join ", ")) }
    if ($mismatched.Count -gt 0) { $parts += ("checksum mismatch: " + ($mismatched -join ", ")) }
    return [pscustomobject]@{ Valid = $false; Version = $version; Dir = $DirPath; Files = $files; Hashes = $hashes; Reason = ($parts -join "; ") }
  }
  return [pscustomobject]@{ Valid = $true; Version = $version; Dir = $DirPath; Files = $files; Hashes = $hashes; Reason = "OK" }
}

function Resolve-LatestBundle([string]$ExplicitBundleDir, [string]$HubPath, [bool]$SkipUnusedStableHash = $false) {
  if (-not [string]::IsNullOrWhiteSpace($ExplicitBundleDir)) {
    return Test-VerifiedBundle $ExplicitBundleDir $SkipUnusedStableHash
  }
  if ([string]::IsNullOrWhiteSpace($HubPath) -or (-not (Test-Path -LiteralPath $HubPath -PathType Container))) {
    return $null
  }
  $bundlesRoot = [System.IO.Path]::Combine($HubPath, "bundles")
  if (-not (Test-Path -LiteralPath $bundlesRoot -PathType Container)) {
    return $null
  }
  $dirs = @(Get-ChildItem -LiteralPath $bundlesRoot -Directory -Filter "v*" -ErrorAction SilentlyContinue | Sort-Object -Descending -Property {
    if ($_.Name -match '^v(\d+)\.(\d+)\.(\d+)(.*)$') {
      $relTag = if ([string]::IsNullOrEmpty($matches[4])) { "1" } else { "0" }
      ("{0:D6}.{1:D6}.{2:D6}.{3}:{4}" -f [int]$matches[1], [int]$matches[2], [int]$matches[3], $relTag, $_.Name)
    } else {
      ("000000.000000.000000.0:{0}" -f $_.Name)
    }
  })
  if ($dirs.Count -eq 0) {
    return $null
  }
  return Test-VerifiedBundle $dirs[0].FullName $false
}

function Remove-ObsoleteOwnedStagingFiles([string]$InstallDirPath, [string]$KeepStableName, [bool]$JarVerified, [bool]$RelaunchVerified = $false) {
  $removed = @()
  if ([string]::IsNullOrWhiteSpace($InstallDirPath) -or (-not (Test-Path -LiteralPath $InstallDirPath -PathType Container))) {
    return $removed
  }
  $items = @(Get-ChildItem -LiteralPath $InstallDirPath -File -ErrorAction SilentlyContinue)
  foreach ($f in $items) {
    $n = $f.Name
    $isObsolete = $false
    # Never delete FluxTray.jar.bak (owned by FluxTray's in-app backup recovery).
    if ($n -match '\.(tmp|part|gdownload)$') {
      $isObsolete = $true
    } elseif ($JarVerified -and ($n -eq "FluxTray.jar.old")) {
      $isObsolete = $true
    } elseif ($JarVerified -and $RelaunchVerified -and ($n -eq "FluxTray.jar.prev")) {
      $isObsolete = $true
    } elseif ($n -match '^r2-.*\.(cmd|ps1)$') {
      $isObsolete = $true
    } elseif ($n -match '^EXPERIMENTAL_.*_fluxpkg\.zip$') {
      $isObsolete = $true
    } elseif ((-not [string]::IsNullOrWhiteSpace($KeepStableName)) -and ($n -match '^STABLE_.*_fluxpkg\.zip$') -and (-not [string]::Equals($n, $KeepStableName, [System.StringComparison]::OrdinalIgnoreCase))) {
      $isObsolete = $true
    }
    if ($isObsolete) {
      try {
        Remove-Item -LiteralPath $f.FullName -Force -ErrorAction Stop
        $removed += $n
      } catch { }
    }
  }
  return $removed
}

function Parse-RobotStatusOutput([string]$RawText, [string]$ExpectedRobotId) {
  $text = if ($null -eq $RawText) { "" } else { $RawText }
  $obsId = if ($text -match '(?m)^Robot Identity\s*:\s*(\S+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsSerial = if ($text -match '(?m)^Hardware Serial\s*:\s*(\S+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsSerialMatch = if ($text -match '(?m)^Serial Match\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsHbLive = if ($text -match '(?m)^Heartbeat Live\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsStamp = if ($text -match '(?m)^Deploy Stamp\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsPrev = if ($text -match '(?m)^prev_stable\.jar\s*:\s*(\S+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsRunMeta = if ($text -match '(?m)^Run Metadata\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsEffectiveCfg = if ($text -match '(?m)^Effective Config\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsRecovery = if ($text -match '(?m)^Recovery Copy\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsCheckedAt = if ($text -match '(?m)^Checked At\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "" }
  $obsBundle = if ($text -match '(?m)^Approved Bundle\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "NONE" }
  $obsVerMode = if ($text -match '(?m)^Verification Mode\s*:\s*(\S+)') { $matches[1].Trim() } else { "CONSISTENCY_CHECK_ONLY" }
  $obsVerdict = if ($text -match '(?m)^Setup Verdict\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "" }
  $obsErrRaw = if ($text -match '(?m)^Recent Log Errors\s*:\s*([^\r\n]+)') { $matches[1].Trim() } else { "UNKNOWN" }
  $obsErrCnt = if ($obsErrRaw -match '^(\d+)$') { [int]$matches[1] } else { -1 }
  $hasFwMismatch = $text -match 'FirmwareVersNotCompatible'
  $hasSerialMismatch = $obsSerialMatch.StartsWith("MISMATCH")
  $summaryLine = "id=$obsId, serial=$obsSerial ($obsSerialMatch), hb=$obsHbLive, stamp=$obsStamp, runMeta=$obsRunMeta, settings=$obsEffectiveCfg, recovery=$obsRecovery, logErrors=$obsErrRaw; unchecked: battery, live config, all CAN firmware"
  $issues = @()
  if ($obsId -eq "UNKNOWN" -or (-not [string]::Equals($obsId, $ExpectedRobotId, [System.StringComparison]::OrdinalIgnoreCase))) {
    $issues += "expected $ExpectedRobotId"
  }
  if ($hasSerialMismatch) {
    $issues += "hardware serial mismatch ($obsSerialMatch)"
  } elseif ($obsSerialMatch.StartsWith("UNKNOWN")) {
    $issues += "hardware serial unreadable/unknown ($obsSerialMatch)"
  } elseif ($obsSerialMatch.StartsWith("UNREGISTERED")) {
    $issues += "hardware serial unregistered ($obsSerialMatch)"
  } elseif ($obsSerialMatch -ne "MATCH") {
    $issues += "unexpected serial check ($obsSerialMatch)"
  }
  if ($obsHbLive.StartsWith("FRESH_ENABLED")) {
    $issues += "robot is ENABLED"
  } elseif ($obsHbLive.StartsWith("FRESH_FMS")) {
    $issues += "robot is attached to FMS"
  } elseif (-not $obsHbLive.StartsWith("FRESH_DISABLED")) {
    $issues += "heartbeat not fresh DISABLED"
  }
  if ($obsStamp -eq "ABSENT" -or $obsStamp -eq "UNKNOWN") {
    $issues += "deploy stamp missing"
  } elseif ($obsStamp -notmatch '\[STABLE\]') {
    $issues += "deploy stamp is not STABLE ($obsStamp)"
  }
  if ($obsRunMeta.StartsWith("UNKNOWN")) {
    $issues += "robot run metadata unavailable ($obsRunMeta)"
  } elseif ($obsRunMeta -match '(?:^|\s)robot=(\S+)') {
    $metaRobot = $matches[1].Trim()
    if ($metaRobot -eq "UNKNOWN" -or (-not [string]::Equals($metaRobot, $ExpectedRobotId, [System.StringComparison]::OrdinalIgnoreCase))) {
      $issues += "run metadata robot mismatch ($metaRobot)"
    }
  }
  if ($obsPrev -ne "PRESENT") {
    $issues += "prev_stable.jar $obsPrev"
  }
  if ($obsEffectiveCfg.StartsWith("UNKNOWN")) {
    $issues += "effective config unavailable ($obsEffectiveCfg)"
  }
  if (-not $obsRecovery.StartsWith("READABLE")) {
    $issues += "recovery copy $obsRecovery"
  }
  if ($hasFwMismatch) {
    $issues += "CAN firmware mismatch (FirmwareVersNotCompatible)"
  }
  if ($obsErrCnt -lt 0) {
    $issues += "recent robot log unreadable/missing ($obsErrRaw)"
  } elseif ($obsErrCnt -gt 0) {
    $issues += "$obsErrCnt recent log error(s)"
  }
  $consistencyOnly = ($obsVerMode -eq "CONSISTENCY_CHECK_ONLY")
  $quickMatch = ($obsVerMode -eq "QUICK_STAMP_MATCH")
  if ($consistencyOnly) {
    $issues += "consistency check only (no approved STABLE bundle supplied)"
  } elseif ((-not $quickMatch) -and ($obsVerMode -ne "APPROVED_BUNDLE_MATCH")) {
    $issues += "approved bundle check: $obsVerMode"
  }
  return [pscustomobject]@{
    RobotId           = $obsId
    HardwareSerial    = $obsSerial
    SerialMatch       = $obsSerialMatch
    RunMeta           = $obsRunMeta
    EffectiveConfig   = $obsEffectiveCfg
    RecoveryCopy      = $obsRecovery
    CheckedAt         = $obsCheckedAt
    ApprovedBundle    = $obsBundle
    VerificationMode  = $obsVerMode
    ConsistencyOnly   = [bool]$consistencyOnly
    QuickCheck        = [bool]$quickMatch
    SetupVerdict      = $obsVerdict
    Summary           = $summaryLine
    Issues            = $issues
    HasFwMismatch     = [bool]$hasFwMismatch
    HasSerialMismatch = [bool]$hasSerialMismatch
    Ok                = ($issues.Count -eq 0)
  }
}

$lastVerifiedFile = Join-Path $attemptsRoot "last-verified-change.json"
if (Test-Path -LiteralPath $lastVerifiedFile -PathType Leaf) {
  try {
    $lvRaw = Get-Content -LiteralPath $lastVerifiedFile -Raw -Encoding UTF8 -ErrorAction Stop
    $lvObj = $lvRaw | ConvertFrom-Json -ErrorAction Stop
    if ($lvObj -and (-not [string]::IsNullOrWhiteSpace([string]$lvObj.summary))) {
      $attemptLastVerifiedChange = ConvertTo-SanitizedLine ([string]$lvObj.summary)
    }
  } catch { }
}
$resolvedLaptopId = Resolve-LaptopId $InstallDir $LaptopId ([bool]$CheckOnly)
$stagedCachePath = Join-Path $StateDir "staged-bundle.json"
$stagedCache = Read-StagedBundleCache $stagedCachePath
$stagedCacheDirty = $false
$modeLabel = if ($isGetReadyMode) {
  "Get Ready (local check-only, no changes)"
} elseif ($CheckOnly) {
  "Check only (no changes)"
} elseif ($IncludeSourceCheckout) {
  "Developer setup (includes source checkout)"
} elseif ($isVerifyMode) {
  "Full verify & repair (L2 deep SHA-256)"
} elseif ($isInitRepairMode) {
  "Initialize/Repair (fix missing/mismatched components)"
} elseif ($isQuickMode) {
  "Quick start & repair (L1 quick; SHA-256 verified)"
} else {
  "Routine check & repair (no source checkout)"
}
if (-not $isGetReadyMode) {
  Reconcile-InterruptedSetupAttempts
}
Record-AttemptPhase "start" "Laptop setup started for $RobotId ($modeLabel, laptop=$resolvedLaptopId)"
if ((-not $CheckOnly) -and (-not $script:attemptSaved)) {
  $blockMsg = "Laptop blocked — Local attempt record is not writable; free disk space or fix permissions on $StateDir and retry."
  Write-Host "ERROR: $blockMsg" -ForegroundColor Red
  Append-LinkedParentOutcome "wizard-blocked" "RECORD_UNWRITABLE" "Free disk space or fix write permissions on $StateDir and retry." $blockMsg
  if ($OpenSetup -and (-not [string]::IsNullOrWhiteSpace($WizardStatusFile))) {
    try { Write-TextAtomic $WizardStatusFile ("Blocked — Local attempt record is not writable.`r`n") } catch { }
  }
  exit 1
}

$savedSharePath = ""
$robotExpectedId = if (-not [string]::IsNullOrWhiteSpace($RobotId)) { $RobotId.Trim().ToUpperInvariant() } else { "" }
$robotObservedId = ""
$robotStatusLine = ""
$robotVerificationDepth = "NONE"
$robotActiveSettings = "UNKNOWN"
$robotRecoveryStatus = "UNKNOWN"
$robotRecoverySummary = "not checked"
$enableNotice = "Robot setup verified is not permission to enable."
$robotHardwareHold = $true
$robotHardwareStatus = "UNRESOLVED"
$robotExpectedClearanceStatus = "UNRESOLVED"
$robotClearanceMatches = $false
$robotNextAction = ""
$robotTimedOut = $false
$robotReason = ""
$robotJsonPath = ""
$wizardStatusLine = ""
$wizardAckStatus = ""
$exitCode = 1
$launchMs = [Math]::Max([long]0, $attemptStartedMs - $launchOriginMs)
$procScopeInst = if ($isIsolatedLayout) { $InstallDir } else { "" }
$procScopeState = if ($isIsolatedLayout) { $StateDir } else { "" }

try {
  Write-Host "FLUX 10413 Start Practice / Laptop Setup (rev 2027-01-01d)" -ForegroundColor Cyan
  Write-Host "Mode: $modeLabel" -ForegroundColor Cyan
  if ($isInitRepairMode -and (-not $CheckOnly)) {
    Write-Host "Planned changes (laptop): stage only missing or mismatched files in $InstallDir, preserve .prev/.bak rollback, write installed-manifest.sha256, and install the local Get Ready shortcut. Robot is NOT modified unless you run guided Initialize Robot." -ForegroundColor Yellow
  }
  $tLocalStartMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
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
  $javaTimedOut = $false
  $javaCmd = Get-Command java -ErrorAction SilentlyContinue
  if ($javaCmd) {
    if ($isGetReadyMode) {
      $jRem = [int](Get-RemainingDeadlineMs)
      if ($jRem -le 0) {
        $javaTimedOut = $true
        $robotTimedOut = $true
        $javaVerRes = [pscustomobject]@{ ExitCode = -124; Output = "deadline expired"; RawOutput = ""; TimedOut = $true }
      } else {
        $javaVerRes = Invoke-NativeCaptureWithTimeout "java" @("-version") $jRem
        if ($javaVerRes.TimedOut) { $javaTimedOut = $true; $robotTimedOut = $true }
      }
    } else {
      $javaVerRes = Invoke-NativeCapture "java" @("-version")
    }
    if ($javaVerRes.ExitCode -eq 0 -and (-not $javaTimedOut)) {
      $javaOk = $true
    }
  }
  if (Should-RunCheck "java") {
    if (-not $javaCmd) {
      Add-CheckResult "java" "REQUIRED" "FAIL" "Java (JDK 17+)" "java.exe not found on PATH or at $wpilibJdkBin." "Install WPILib 2026 (includes JDK 17) as a mentor/admin [MENTOR], then retry failed checks." $false
    } elseif ($javaTimedOut) {
      Add-CheckResult "java" "REQUIRED" "FAIL" "Java (JDK 17+)" "Not verified — java -version exceeded Get Ready deadline (${DeadlineSec}s)." "Reconnect and retry Get Ready." $false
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
    } elseif ($isGetReadyMode) {
      $sRem = [int](Get-RemainingDeadlineMs)
      if ($sRem -le 0) {
        $robotTimedOut = $true
        Add-CheckResult "ssh" "REQUIRED" "FAIL" "OpenSSH Client" "Not verified — deadline (${DeadlineSec}s) expired before ssh check." "Reconnect and retry Get Ready." $false
      } else {
        $sshVerRes = Invoke-NativeCaptureWithTimeout "ssh" @("-V") $sRem
        if ($sshVerRes.TimedOut) {
          $robotTimedOut = $true
          Add-CheckResult "ssh" "REQUIRED" "FAIL" "OpenSSH Client" "Not verified — ssh -V exceeded Get Ready deadline (${DeadlineSec}s)." "Reconnect and retry Get Ready." $false
        } else {
          Add-CheckResult "ssh" "REQUIRED" "PASS" "OpenSSH Client" $sshVerRes.Output "" $false
        }
      }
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

  if ($isGetReadyMode) {
    # Get Ready branches strictly before Drive discovery, staging, shortcut edits, and optional scans.
    $hubExists = $false
    $activeBundle = $null
    $bundleBlocked = $false
    $dstTray = Join-Path $InstallDir "FluxTray.jar"
    $dstStable = ""
    $stagedStableName = ""
    $trayStaged = $false
    $trayStopBlocked = $false
    $replacedTray = $false
    if ($robotTimedOut -or (Get-RemainingDeadlineMs) -le [long]0) {
      $robotTimedOut = $true
      $manifestRes = [pscustomobject]@{ Valid = $false; Reason = "Get Ready deadline (${DeadlineSec}s) expired before local manifest check."; StablePath = ""; StableName = ""; FileCount = 0 }
    } else {
      $manifestRes = Test-InstalledManifest $InstallDir
    }
    if ($manifestRes.Valid) {
      $trayStaged = $true
      $dstStable = $manifestRes.StablePath
      $stagedStableName = $manifestRes.StableName
      Add-CheckResult "installed_manifest" "REQUIRED" "PASS" "Local Verified Manifest" "Verified $($manifestRes.FileCount) local file(s) and pinned $($manifestRes.StableName) (SHA-256 OK)." "" $false
      Add-CheckResult "fluxtray_jar" "REQUIRED" "PASS" "FluxTray.jar" "Present and matches installed-manifest.sha256 ($dstTray)." "" $false
      Add-CheckResult "stable_package" "REQUIRED" "PASS" "STABLE Robot Package" "Pinned $($manifestRes.StableName) matches installed-manifest.sha256." "" $false
    } else {
      $trayStaged = (Test-Path -LiteralPath $dstTray -PathType Leaf)
      Add-CheckResult "installed_manifest" "REQUIRED" "FAIL" "Local Verified Manifest" $manifestRes.Reason "Run Initialize/Repair from a verified practice kit (no files were changed by Get Ready)." $false
    }
    $startupDir = if ($isIsolatedLayout) { $InstallDir } else { [Environment]::GetFolderPath("Startup") }
    $shortcutPath = Join-Path $startupDir "FluxTray 10413.lnk"
    if (Test-Path -LiteralPath $shortcutPath -PathType Leaf) {
      Add-CheckResult "startup_shortcut" "OPTIONAL" "PASS" "Startup Shortcut" "FOUND ($shortcutPath)" "" $false
    } else {
      Add-CheckResult "startup_shortcut" "OPTIONAL" "WARN" "Startup Shortcut" "Not found at $shortcutPath (Get Ready does not create shortcuts)." "Run Initialize/Repair if you want the Startup shortcut created." $false
    }
    $preTrayFail = 0
    foreach ($r in $checkResults) {
      if ($r.Tier -eq "REQUIRED" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) { $preTrayFail++ }
    }
    if ((-not $NoLaunch) -and (-not $robotTimedOut) -and $javaOk -and $trayStaged -and $manifestRes.Valid -and ($preTrayFail -eq 0)) {
      if ((Get-RemainingDeadlineMs) -le [long]500) {
        $robotTimedOut = $true
        Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Not verified — deadline (${DeadlineSec}s) expired before checking FluxTray." "Reconnect and retry Get Ready." $false
      } else {
        $runningProcs = @(Get-RunningFluxTrayProcesses $procScopeInst $procScopeState)
        if ($runningProcs.Count -eq 1) {
          Add-CheckResult "fluxtray_launch" "REQUIRED" "PASS" "FluxTray Running" "Reusing 1 running FluxTray process (PID $($runningProcs[0].ProcessId); untouched)." "" $false
        } elseif ($runningProcs.Count -gt 1) {
          Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Multiple FluxTray processes running ($($runningProcs.Count))." "Close duplicate FluxTray icons via Exit FluxTray, then retry Get Ready." $false
        } else {
          try {
            $launchExe = Resolve-JavawPath $javawExe
            $cleanStateArg = if (-not [string]::IsNullOrWhiteSpace($StateDir)) { $StateDir.Trim().TrimEnd("\") } else { "" }
            $grLaunchArgs = '-jar "{0}" --tray --state-dir "{1}"' -f $dstTray, $cleanStateArg
            if ($isIsolatedLayout -and (-not [string]::IsNullOrWhiteSpace($HubDir))) {
              $grHub = $HubDir.Trim().TrimEnd("\")
              $grLaunchArgs = '{0} --hub "{1}" --code-dir "{2}" --logs-dir "{3}"' -f $grLaunchArgs, $grHub, ([System.IO.Path]::Combine($grHub, "code")), ([System.IO.Path]::Combine($grHub, "logs"))
            }
            if (-not [string]::IsNullOrWhiteSpace($resolvedLaptopId) -and $resolvedLaptopId -ne "unassigned") {
              $grLaunchArgs = '{0} --laptop-id "{1}"' -f $grLaunchArgs, $resolvedLaptopId
            }
            Start-Process -FilePath $launchExe -ArgumentList $grLaunchArgs -WorkingDirectory $InstallDir -WindowStyle Hidden -ErrorAction Stop | Out-Null
            $waitSlice = [int][Math]::Min(1500, [Math]::Max(0, (Get-RemainingDeadlineMs) - 1000))
            if ($waitSlice -gt 0) { Start-Sleep -Milliseconds $waitSlice }
            $afterProcs = @(Get-RunningFluxTrayProcesses $procScopeInst $procScopeState)
            if ($afterProcs.Count -eq 1) {
              Add-CheckResult "fluxtray_launch" "REQUIRED" "PASS" "FluxTray Running" "Started FluxTray once (PID $($afterProcs[0].ProcessId))." "" $false
            } else {
              Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Started FluxTray, but process count is $($afterProcs.Count)." "Inspect fluxtray.log or run Initialize/Repair." $false
            }
          } catch {
            Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Could not start FluxTray ($($_.Exception.Message))." "Run Initialize/Repair." $false
          }
        }
      }
    }
    $localChecksMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $tLocalStartMs
    $interruptedNote = Get-InterruptedSetupNote $StateDir
    $robotDiagStatus = "NOT_CHECKED"
    $robotDiagId = ""
    if ($robotTimedOut -or (Get-RemainingDeadlineMs) -le [long]0) {
      $robotTimedOut = $true
      $robotDiagStatus = "NOT_VERIFIED"
      $robotReason = "Get Ready deadline (${DeadlineSec}s) expired before robot read."
      $robotStatusLine = "Not verified — $robotReason"
      $robotNextAction = "Reconnect and retry (do not run repair on timeout)."
      Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
    } elseif ($SkipRobotCheck) {
      $robotStatusLine = "Robot check skipped (--skip-robot); Get Ready cannot pass without checking the robot."
      $robotReason = $robotStatusLine
      $robotNextAction = "Run Get Ready without --skip-robot while connected to the robot."
    } elseif ((-not $javaOk) -or (-not $trayStaged) -or (-not $manifestRes.Valid)) {
      $robotStatusLine = "Robot check skipped — fix laptop blockers in Initialize/Repair first."
      $robotReason = $robotStatusLine
      $robotNextAction = "Open Initialize/Repair (laptop needs setup/repair)."
    } else {
      $tRobotStartMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
      $remMs = [int](Get-RemainingDeadlineMs)
      $robotJsonPath = Join-Path $attemptDir "robot-readiness.json"
      if ($remMs -lt 500) {
        $robotDiagStatus = "NOT_VERIFIED"
        $robotTimedOut = $true
        $robotReason = "Get Ready deadline (${DeadlineSec}s) expired before robot read."
        $robotStatusLine = "Not verified — $robotReason"
        $robotNextAction = "Check cable/radio and retry Get Ready."
        Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
      } else {
        $javaDeadlineMs = [Math]::Max(1, $remMs - 100)
        $grStatusArgs = @("-Djava.awt.headless=true", "-jar", $dstTray, "--robot-status", "--quick", "--robot", $RobotId, "--roborio", "--state-dir", $StateDir, "--laptop-id", $resolvedLaptopId, "--attempt-id", $attemptId, "--package", $dstStable, "--deadline-ms", "$javaDeadlineMs", "--result-file", $robotJsonPath)
        if (-not [string]::IsNullOrWhiteSpace($RobotHost)) {
          $grStatusArgs += @("--host", $RobotHost.Trim())
        }
        $rRes = Invoke-NativeCaptureWithTimeout "java" $grStatusArgs $remMs
        $robotReadMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $tRobotStartMs
        $expiredAfter = ((Get-RemainingDeadlineMs) -le [long]0)
        if ($rRes.TimedOut -or $rRes.ExitCode -eq 4 -or $expiredAfter) {
          try { if (Test-Path -LiteralPath $robotJsonPath) { Remove-Item -LiteralPath $robotJsonPath -Force -ErrorAction SilentlyContinue } } catch { }
          $robotDiagStatus = "NOT_VERIFIED"
          $robotTimedOut = $true
          $robotVerificationDepth = "NONE"
          $robotReason = "Get Ready exceeded ${DeadlineSec}s deadline; late robot result discarded."
          $robotStatusLine = "Not verified — $robotReason"
          $robotNextAction = "Reconnect and retry (do not run repair on timeout)."
          Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
        } elseif ($rRes.ExitCode -eq 2 -and (Test-Path -LiteralPath $robotJsonPath -PathType Leaf)) {
          $isUnreachable = $false
          try {
            $rj2 = (Get-Content -LiteralPath $robotJsonPath -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json -ErrorAction Stop
            if ($null -ne $rj2 -and [string]$rj2.robotStatus -eq "UNREACHABLE") {
              $isUnreachable = $true
              if ($null -ne $rj2.PSObject.Properties['activeSettings'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj2.activeSettings))) { $robotActiveSettings = [string]$rj2.activeSettings }
              if ($null -ne $rj2.PSObject.Properties['recoveryStatus'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj2.recoveryStatus))) { $robotRecoveryStatus = [string]$rj2.recoveryStatus }
              if ($null -ne $rj2.PSObject.Properties['recoverySummary'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj2.recoverySummary))) { $robotRecoverySummary = [string]$rj2.recoverySummary }
            }
          } catch { $isUnreachable = $false }
          if ($isUnreachable) {
            $robotDiagStatus = "NOT_CONNECTED"
            $robotObservedId = ""
            $robotVerificationDepth = "NONE"
            $robotReason = "Robot not connected over USB or robot radio."
            $robotStatusLine = "Not connected — Reconnect and retry Get Ready (do not run Initialize/Repair for a disconnected robot)."
            $robotNextAction = "Reconnect and retry Get Ready."
          } else {
            $robotDiagStatus = "NOT_VERIFIED"
            $robotObservedId = ""
            $robotVerificationDepth = "NONE"
            $robotReason = "Robot status check exited 2 without an unreachable status."
            $robotStatusLine = "Not verified — $robotReason"
            $robotNextAction = "Open Initialize/Repair to inspect the laptop setup."
          }
          Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
        } elseif (Test-Path -LiteralPath $robotJsonPath -PathType Leaf) {
          try {
            $rj = (Get-Content -LiteralPath $robotJsonPath -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json -ErrorAction Stop
            if ($null -eq $rj) { throw "Empty robot readiness JSON." }
            $robotObservedId = if ($null -ne $rj.PSObject.Properties['observedRobotId']) { [string]$rj.observedRobotId } else { [string]$rj.robotId }
            if ($null -ne $rj.PSObject.Properties['expectedRobotId'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj.expectedRobotId))) { $robotExpectedId = [string]$rj.expectedRobotId }
            $robotDiagId = $robotObservedId
            $robotVerificationDepth = [string]$rj.verificationDepth
            if ($null -ne $rj.PSObject.Properties['activeSettings'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj.activeSettings))) { $robotActiveSettings = [string]$rj.activeSettings }
            if ($null -ne $rj.PSObject.Properties['recoveryStatus'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj.recoveryStatus))) { $robotRecoveryStatus = [string]$rj.recoveryStatus }
            if ($null -ne $rj.PSObject.Properties['recoverySummary'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj.recoverySummary))) { $robotRecoverySummary = [string]$rj.recoverySummary }
            $robotHardwareHold = [bool]$rj.hardwareHold
            $robotHardwareStatus = [string]$rj.hardwareClearanceStatus
            if ($null -ne $rj.PSObject.Properties['expectedClearanceStatus'] -and (-not [string]::IsNullOrWhiteSpace([string]$rj.expectedClearanceStatus))) { $robotExpectedClearanceStatus = [string]$rj.expectedClearanceStatus }
            if ($null -ne $rj.PSObject.Properties['hardwareClearanceMatches']) { $robotClearanceMatches = [bool]$rj.hardwareClearanceMatches }
            $robotReason = [string]$rj.reason
            $robotNextAction = [string]$rj.nextAction
            $namePrefix = if (-not [string]::IsNullOrWhiteSpace($robotObservedId)) { "Robot $robotObservedId — " } else { "" }
            if (($rRes.ExitCode -eq 0) -and ([bool]$rj.overallPass) -and ([string]$rj.robotStatus -eq "PASS") -and (-not $robotHardwareHold) -and (-not [bool]$rj.timedOut)) {
              $robotDiagStatus = "CONNECTED_OK"
              $robotStatusLine = "${namePrefix}PASS ($robotVerificationDepth — $([string]$rj.verificationDepthNote))"
              Add-CheckResult "robot_diag" "REQUIRED" "PASS" "Attached Robot (Read-Only)" $robotStatusLine "" $false
            } else {
              $robotDiagStatus = [string]$rj.robotStatus
              if ([string]::IsNullOrWhiteSpace($robotDiagStatus)) { $robotDiagStatus = "BLOCKED" }
              $robotStatusLine = "${namePrefix}$robotDiagStatus — $robotReason"
              Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
            }
          } catch {
            $robotDiagStatus = "NOT_VERIFIED"
            $robotReason = "Structured robot readiness result was unreadable."
            $robotStatusLine = "Not verified — $robotReason"
            $robotNextAction = "Retry Get Ready."
            Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
          }
        } else {
          $robotDiagStatus = "NOT_VERIFIED"
          $robotReason = "Robot status check exited $($rRes.ExitCode) without a structured readiness result."
          $robotStatusLine = "Not verified — $robotReason"
          $robotNextAction = "Open Initialize/Repair to inspect the laptop setup."
          Add-CheckResult "robot_diag" "REQUIRED" "FAIL" "Attached Robot (Read-Only)" $robotStatusLine $robotNextAction $false
        }
      }
    }
    if (-not [string]::IsNullOrEmpty($interruptedNote)) {
      Add-CheckResult "interrupted_setup" "REQUIRED" "FAIL" "Prior Setup State" $interruptedNote "Open Initialize/Repair (full check first, not reinstall)." $false
    }
    $reqFail = 0
    $laptopReqFail = 0
    $optWarn = 0
    $failedIds = New-Object System.Collections.Generic.List[string]
    $laptopFailedIds = New-Object System.Collections.Generic.List[string]
    foreach ($r in $checkResults) {
      if ($r.Tier -eq "REQUIRED" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) {
        $reqFail++
        if ($r.Id -ne "robot_diag" -and $r.Id -ne "interrupted_setup") {
          $laptopReqFail++
          $laptopFailedIds.Add($r.Id) | Out-Null
        }
        $failedIds.Add($r.Id) | Out-Null
      } elseif ($r.Status -eq "WARN" -or $r.Status -eq "FAIL") {
        $optWarn++
      }
    }
    $laptopPassed = ($laptopReqFail -eq 0)
    $robotPassed = ($robotDiagStatus -eq "CONNECTED_OK") -and (-not $robotHardwareHold) -and (-not $robotTimedOut)
    $overallPass = $laptopPassed -and $robotPassed -and [string]::IsNullOrEmpty($interruptedNote)
    $finalNext = if ($overallPass) {
      "Start pre-drive checks (never permission to enable)."
    } elseif (-not $laptopPassed) {
      "Open Initialize/Repair (laptop needs setup or repair)."
    } elseif (-not [string]::IsNullOrEmpty($interruptedNote)) {
      "Open Initialize/Repair (full check first, not reinstall)."
    } elseif (-not [string]::IsNullOrEmpty($robotNextAction)) {
      $robotNextAction
    } else {
      "Stop and ask a mentor."
    }
    $finalReason = if ($overallPass) {
      "Laptop and robot checks passed ($robotVerificationDepth; hardware clearance CLEARED)."
    } elseif (-not $laptopPassed) {
      "Laptop checks blocked ($($laptopFailedIds -join ', '))."
    } elseif (-not [string]::IsNullOrEmpty($interruptedNote)) {
      $interruptedNote
    } else {
      $robotReason
    }
    $exitCode = if ($overallPass) { 0 } elseif ($robotTimedOut) { 4 } elseif ($robotDiagStatus -eq "NOT_CONNECTED") { 2 } else { 1 }
    $script:attemptResult = if ($overallPass) { "SUCCESS" } else { "FAILED" }
    $script:attemptExitCode = "$exitCode"
    $script:attemptSummary = "Get Ready: laptop=" + $(if ($laptopPassed) { "PASS" } else { "BLOCKED" }) + ", robot=$robotDiagStatus."
    $script:attemptNextAction = $finalNext
    $tDispStartMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    if ($laptopPassed) {
      Write-Host "Laptop checks passed" -ForegroundColor Green
    } else {
      Write-Host "Laptop blocked — $finalReason" -ForegroundColor Red
    }
    $dispRobotName = if (-not [string]::IsNullOrWhiteSpace($robotObservedId)) { $robotObservedId } else { "unknown" }
    $dispExpected = if (-not [string]::IsNullOrWhiteSpace($robotExpectedId)) { $robotExpectedId } else { "none" }
    $clrDisplay = if ($robotExpectedClearanceStatus -ne $robotHardwareStatus -and (-not [string]::IsNullOrWhiteSpace($robotExpectedClearanceStatus))) { "$robotHardwareStatus (expected $dispExpected clearance: $robotExpectedClearanceStatus)" } else { $robotHardwareStatus }
    $cfgDisplay = if (-not [string]::IsNullOrWhiteSpace($robotActiveSettings)) { $robotActiveSettings } else { "UNKNOWN" }
    $recDisplay = if (-not [string]::IsNullOrWhiteSpace($robotRecoverySummary)) { "$robotRecoveryStatus ($robotRecoverySummary)" } else { $robotRecoveryStatus }
    Write-Host ("Expected robot      : {0}" -f $dispExpected) -ForegroundColor Cyan
    Write-Host ("Observed robot      : {0} (match to physical label)" -f $dispRobotName) -ForegroundColor Cyan
    Write-Host ("Robot status        : {0}" -f $robotStatusLine) -ForegroundColor Cyan
    Write-Host ("Active settings     : {0}" -f $cfgDisplay) -ForegroundColor Cyan
    Write-Host ("Recovery backup     : {0}" -f $recDisplay) -ForegroundColor Cyan
    Write-Host ("Verification depth  : {0}" -f $robotVerificationDepth) -ForegroundColor Cyan
    Write-Host ("Hardware clearance  : {0}" -f $clrDisplay) -ForegroundColor Cyan
    Write-Host ("Next action         : {0}" -f $finalNext) -ForegroundColor Yellow
    Write-Host ("Enable notice       : {0}" -f $enableNotice) -ForegroundColor Yellow
    $displayMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $tDispStartMs
    $totalElapsedMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $launchOriginMs
    if ($totalElapsedMs -gt $deadlineTotalMs) {
      try { if (-not [string]::IsNullOrWhiteSpace($robotJsonPath) -and (Test-Path -LiteralPath $robotJsonPath)) { Remove-Item -LiteralPath $robotJsonPath -Force -ErrorAction SilentlyContinue } } catch { }
      $robotTimedOut = $true
      $robotDiagStatus = "NOT_VERIFIED"
      $robotObservedId = ""
      $robotDiagId = ""
      $dispRobotName = "unknown"
      $robotVerificationDepth = "NONE"
      $robotActiveSettings = "UNKNOWN (timed out)"
      $robotRecoveryStatus = "UNKNOWN"
      $robotRecoverySummary = "timed out before result finished"
      $cfgDisplay = $robotActiveSettings
      $recDisplay = "$robotRecoveryStatus ($robotRecoverySummary)"
      $robotHardwareHold = $true
      $robotHardwareStatus = "UNRESOLVED"
      $clrDisplay = "UNRESOLVED"
      $robotClearanceMatches = $false
      $robotPassed = $false
      $overallPass = $false
      $finalReason = "Get Ready exceeded ${DeadlineSec}s deadline from launch (${totalElapsedMs} ms); late result discarded."
      $robotStatusLine = "Not verified — $finalReason"
      $finalNext = "Reconnect and retry (do not run repair on timeout)."
      $exitCode = 4
      $script:attemptResult = "FAILED"
      $script:attemptExitCode = "4"
      $script:attemptSummary = "Get Ready: timed out after ${totalElapsedMs} ms (limit ${deadlineTotalMs} ms)."
      $script:attemptNextAction = $finalNext
      Write-Host ("Not verified        : {0}" -f $finalReason) -ForegroundColor Red
    }
    $shareText = Build-ShareableReportText $modeLabel $reqFail $optWarn
    $savedSharePath = Write-ShareableReport $shareText
    $checksJsonPath = Join-Path $attemptDir "checks.json"
    try { Write-ChecksJson $checksJsonPath } catch { }
    $laptopStateTok = if ($laptopPassed) { "PASS" } else { "BLOCKED" }
    $laptopOnlyTok = if ($laptopPassed) { "true" } else { "false" }
    $overallTok = if ($overallPass) { "true" } else { "false" }
    $hwHoldTok = if ($robotHardwareHold) { "true" } else { "false" }
    $clrMatchTok = if ($robotClearanceMatches) { "true" } else { "false" }
    $timedOutTok = if ($robotTimedOut) { "true" } else { "false" }
    $readinessJson = "{`n  `"schemaVersion`": 1,`n  `"attemptId`": `"$(Escape-JsonString $attemptId)`",`n  `"mode`": `"GET_READY`",`n  `"laptopStatus`": `"$laptopStateTok`",`n  `"laptopOnlyPass`": $laptopOnlyTok,`n  `"robotStatus`": `"$(Escape-JsonString $robotDiagStatus)`",`n  `"expectedRobotId`": `"$(Escape-JsonString $robotExpectedId)`",`n  `"observedRobotId`": `"$(Escape-JsonString $robotObservedId)`",`n  `"activeSettings`": `"$(Escape-JsonString (ConvertTo-ShareableLine $cfgDisplay))`",`n  `"recoveryStatus`": `"$(Escape-JsonString $robotRecoveryStatus)`",`n  `"recoverySummary`": `"$(Escape-JsonString (ConvertTo-ShareableLine $robotRecoverySummary))`",`n  `"verificationDepth`": `"$(Escape-JsonString $robotVerificationDepth)`",`n  `"hardwareClearanceStatus`": `"$(Escape-JsonString $robotHardwareStatus)`",`n  `"expectedClearanceStatus`": `"$(Escape-JsonString $robotExpectedClearanceStatus)`",`n  `"hardwareClearanceMatches`": $clrMatchTok,`n  `"hardwareHold`": $hwHoldTok,`n  `"overallPass`": $overallTok,`n  `"timedOut`": $timedOutTok,`n  `"reason`": `"$(Escape-JsonString (ConvertTo-ShareableLine $finalReason))`",`n  `"nextAction`": `"$(Escape-JsonString (ConvertTo-ShareableLine $finalNext))`",`n  `"enableNotice`": `"$(Escape-JsonString $enableNotice)`",`n  `"elapsedMs`": $totalElapsedMs,`n  `"launchMs`": $launchMs,`n  `"localChecksMs`": $localChecksMs,`n  `"robotReadMs`": $robotReadMs,`n  `"displayMs`": $displayMs`n}`n"
    try { Write-TextAtomic (Join-Path $attemptDir "readiness-result.json") $readinessJson } catch { }
    if (-not [string]::IsNullOrWhiteSpace($ResultFile)) {
      try { Write-TextAtomic $ResultFile $readinessJson } catch { }
    }
    if (-not [string]::IsNullOrWhiteSpace($ReadinessSummaryFile)) {
      $sumLines = @(
        "Mode               : Get Ready (check-only, no changes)",
        "Laptop status      : $laptopStateTok",
        "Expected robot     : $dispExpected",
        "Observed robot     : $dispRobotName",
        "Active settings    : $(ConvertTo-ShareableLine $cfgDisplay)",
        "Recovery backup    : $(ConvertTo-ShareableLine $recDisplay)",
        "Verification depth : $robotVerificationDepth",
        "Hardware clearance : $clrDisplay",
        "Next action        : $(ConvertTo-ShareableLine $finalNext)",
        "Enable notice      : $enableNotice",
        "Elapsed            : ${totalElapsedMs} ms (launch=${launchMs}ms, local=${localChecksMs}ms, robot=${robotReadMs}ms, display=${displayMs}ms)"
      )
      try { Write-TextAtomic $ReadinessSummaryFile (($sumLines -join "`r`n") + "`r`n") } catch { }
    }
    $pendingChecksDir = Join-Path $StateDir "laptop-checks-pending"
    $verdictTag = if ($overallPass) { "PASS" } else { "FAIL" }
    $utcStamp = (Get-Date).ToUniversalTime().ToString("yyyyMMddTHHmmssZ")
    $shortRunId = $attemptId.Substring([Math]::Max(0, $attemptId.Length - 8))
    $baseName = "{0}_{1}_{2}" -f $utcStamp, $verdictTag, $shortRunId
    try {
      if (-not [string]::IsNullOrWhiteSpace($savedSharePath) -and (Test-Path -LiteralPath $savedSharePath)) {
        Write-TextAtomic (Join-Path $pendingChecksDir ($baseName + ".txt")) $shareText
      }
      if (Test-Path -LiteralPath $checksJsonPath) {
        New-Item -ItemType Directory -Force -Path $pendingChecksDir | Out-Null
        Copy-Item -LiteralPath $checksJsonPath -Destination (Join-Path $pendingChecksDir ($baseName + ".json")) -Force
      }
      Write-TextAtomic (Join-Path $pendingChecksDir ($baseName + ".readiness.json")) $readinessJson
    } catch { }
    $syncLine = "[QUEUED] Saved locally in $(ConvertTo-ShareableLine $pendingChecksDir) (Drive upload skipped in Get Ready)."
    Write-Host ("Evidence status     : {0}" -f $syncLine) -ForegroundColor Cyan
    if (-not [string]::IsNullOrWhiteSpace($SyncStatusFile)) {
      try { Write-TextAtomic $SyncStatusFile ($syncLine + "`r`n") } catch { }
    }
    if (-not [string]::IsNullOrWhiteSpace($RobotStatusFile)) {
      try { Write-TextAtomic $RobotStatusFile ((ConvertTo-ShareableLine $robotStatusLine) + "`r`n") } catch { }
    }
    if (-not [string]::IsNullOrWhiteSpace($ReportPointerFile) -and (-not [string]::IsNullOrWhiteSpace($savedSharePath))) {
      try { Write-TextAtomic $ReportPointerFile ($savedSharePath + "`r`n") } catch { }
    }
    if (-not [string]::IsNullOrWhiteSpace($FailedChecksFile) -and $failedIds.Count -gt 0) {
      try { Write-TextAtomic $FailedChecksFile (($failedIds -join ",") + "`r`n") } catch { }
    }
    $script:attemptFinished = $true
    Record-AttemptPhase "finish" $script:attemptSummary
    if (-not [string]::IsNullOrEmpty($parentAttemptId)) {
      $grLinkOut = if ($overallPass) { "GET_READY_PASS" } elseif ($robotTimedOut) { "GET_READY_TIMEOUT" } else { "GET_READY_BLOCKED" }
      Append-LinkedParentOutcome "post-repair-get-ready" $grLinkOut $finalNext $script:attemptSummary $true
    }
  } else {
  Write-Section "2. Stage FluxTray.jar & Launchers (No Source Checkout Required)"
  if (-not $CheckOnly) {
    try {
      New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
    } catch { }
  }

  if ((-not [string]::IsNullOrWhiteSpace($BundleDir)) -and (-not (Test-Path -LiteralPath $HubDir))) {
    try {
      $bParent = [System.IO.Path]::GetDirectoryName($BundleDir.TrimEnd("\", "/"))
      if ($bParent -and ([System.IO.Path]::GetFileName($bParent) -ieq "bundles")) {
        $derivedHub = [System.IO.Path]::GetDirectoryName($bParent)
        if ($derivedHub -and (Test-Path -LiteralPath $derivedHub -PathType Container)) {
          $HubDir = $derivedHub.Trim().TrimEnd("\", "/")
          if ($HubDir -match '^[A-Za-z]:$') { $HubDir = $HubDir + '\' }
        }
      }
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

  $skipUnusedStable = ($isQuickMode) -and (-not (Should-RunCheck "stable_package")) -and ($SkipRobotCheck -or (-not (Should-RunCheck "robot_diag")))
  $activeBundle = Resolve-LatestBundle $BundleDir $HubDir $skipUnusedStable
  $bundleBlocked = $false
  if ($activeBundle) {
    if ($activeBundle.Valid) {
      Add-CheckResult "bundle_verify" "REQUIRED" "PASS" "Practice Release Bundle" "Verified $($activeBundle.Version) ($($activeBundle.Files.Count) file(s), SHA-256 OK)." "" $false
    } else {
      $bundleBlocked = $true
      Add-CheckResult "bundle_verify" "REQUIRED" "FAIL" "Practice Release Bundle" "Bundle $($activeBundle.Version) is incomplete or mismatched ($($activeBundle.Reason))." "Wait for Google Drive to finish syncing, then re-run Start Practice. No installed files were replaced." $false
    }
  }

  $dstTray = Join-Path $InstallDir "FluxTray.jar"
  $trayStaged = $false
  $trayStopBlocked = $false
  $replacedTray = $false
  $prevBackup = $dstTray + ".prev"
  $trayRelaunchVerified = $false
  if (Should-RunCheck "fluxtray_jar") {
    $hubTray = [System.IO.Path]::Combine($HubDir, "FluxTray.jar")
    $localSiblingTray = Join-Path $scriptRootDir "FluxTray.jar"
    $expectedJarSha = ""
    $srcTray = $null
    if ($bundleBlocked) {
      $srcTray = if (Test-Path -LiteralPath $dstTray) { $dstTray } else { $null }
    } elseif ($activeBundle -and $activeBundle.Valid -and $activeBundle.Files.ContainsKey("FluxTray.jar")) {
      $srcTray = $activeBundle.Files["FluxTray.jar"]
      if ($activeBundle.Hashes -and $activeBundle.Hashes.ContainsKey("FluxTray.jar")) {
        $expectedJarSha = [string]$activeBundle.Hashes["FluxTray.jar"]
      }
    } else {
      $srcTray = Select-StagedSourceFile $hubTray $localSiblingTray $dstTray "FluxTray.jar"
    }

    if (-not $srcTray) {
      $missDetail = if ($bundleBlocked) { "Skipped staging because bundle verification failed, and no local copy exists in $InstallDir." } else { "Missing in $HubDir, $scriptRootDir, and $InstallDir." }
      Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" $missDetail "Mount Google Drive FLUX-10413-Hub or copy FluxTray.jar from the mentor USB stick into $InstallDir, then retry." $false
    } else {
      $copyErr = ""
      $tmpTray = $dstTray + ".tmp"
      $dstMatchesSrc = (Test-SameFilePath $srcTray $dstTray)
      if (-not $dstMatchesSrc) {
        $dstMatchesSrc = if (-not [string]::IsNullOrEmpty($expectedJarSha)) { Test-FileMatchesExpectedHash $dstTray $expectedJarSha } else { Test-SameFileHash $srcTray $dstTray }
      }
      if (-not $CheckOnly -and (-not $bundleBlocked) -and (-not $dstMatchesSrc)) {
        $stopRes = Stop-FluxTrayIfRunning $StateDir $dstTray $procScopeInst $procScopeState
        if ($stopRes.Blocked) {
          $trayStopBlocked = $true
          $copyErr = $stopRes.Reason
          Record-AttemptPhase "fluxtray-stop" "BLOCKED: $($stopRes.Reason)"
        } else {
          if ($stopRes.Stopped) {
            Record-AttemptPhase "fluxtray-stop" $stopRes.Reason
          }
          try {
            New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
            Copy-Item -LiteralPath $srcTray -Destination $tmpTray -Force
            $tmpOk = if (-not [string]::IsNullOrEmpty($expectedJarSha)) { Test-FileMatchesExpectedHash $tmpTray $expectedJarSha } else { Test-SameFileHash $srcTray $tmpTray }
            if (-not $tmpOk) {
              throw "Copied FluxTray.jar SHA-256 did not match source."
            }
            if (Test-Path -LiteralPath $dstTray -PathType Container) {
              throw "Destination $dstTray is a directory, not a file."
            }
            if (Test-Path -LiteralPath $dstTray -PathType Leaf) {
              Copy-Item -LiteralPath $dstTray -Destination $prevBackup -Force
            }
            Move-Item -LiteralPath $tmpTray -Destination $dstTray -Force
            $dstOk = if (-not [string]::IsNullOrEmpty($expectedJarSha)) { Test-FileMatchesExpectedHash $dstTray $expectedJarSha } else { Test-SameFileHash $srcTray $dstTray }
            if (-not $dstOk) {
              throw "Installed FluxTray.jar SHA-256 did not match source."
            }
            $replacedTray = $true
          } catch {
            $copyErr = $_.Exception.Message
            if (Test-Path -LiteralPath $tmpTray) {
              try { Remove-Item -LiteralPath $tmpTray -Force -ErrorAction SilentlyContinue } catch { }
            }
            if (Test-Path -LiteralPath $prevBackup -PathType Leaf) {
              try {
                Copy-Item -LiteralPath $prevBackup -Destination $dstTray -Force
                if (Test-SameFileHash $prevBackup $dstTray) {
                  Remove-Item -LiteralPath $prevBackup -Force -ErrorAction SilentlyContinue
                  $copyErr = "$copyErr (reverted previous FluxTray.jar)"
                } else {
                  $copyErr = "$copyErr (revert hash mismatch; kept FluxTray.jar.prev)"
                }
              } catch { }
            }
          }
        }
      }
      if (-not [string]::IsNullOrEmpty($copyErr)) {
        $jarFix = if ($trayStopBlocked) { "Disable the robot or wait for FluxTray to finish saving (or close it via right-click F -> Exit FluxTray), then retry." } else { "Close FluxTray and confirm write access to $InstallDir (if standard Windows user, have an admin grant write permission [ADMIN/MENTOR]), then retry." }
        Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" "Could not copy/verify $dstTray ($copyErr)." $jarFix $false
      } elseif (-not (Test-Path $dstTray) -and $CheckOnly) {
        Add-CheckResult "fluxtray_jar" "REQUIRED" "WARN" "FluxTray.jar" "Available at $srcTray but not yet staged to $dstTray (check-only mode)." "Run Check & Repair (without -CheckOnly) to copy FluxTray.jar into $InstallDir." $false
      } elseif (-not $javaOk) {
        $trayStaged = Test-Path $dstTray
        Add-CheckResult "fluxtray_jar" "REQUIRED" "WARN" "FluxTray.jar" "Staged at $dstTray, but --self-test skipped because Java is missing." "Fix the Java check first, then retry failed checks to run FluxTray --self-test." $true
      } else {
        $verifiedDstJarSha = $expectedJarSha
        if ([string]::IsNullOrEmpty($verifiedDstJarSha) -and (Test-Path -LiteralPath $dstTray -PathType Leaf)) {
          try { $verifiedDstJarSha = (Get-FileHash -LiteralPath $dstTray -Algorithm SHA256 -ErrorAction Stop).Hash.ToUpperInvariant() } catch { $verifiedDstJarSha = "" }
        }
        $selfTestCacheHit = $isQuickMode -and (-not $replacedTray) -and (-not [string]::IsNullOrEmpty($verifiedDstJarSha)) -and ($stagedCache.jarSha256 -ieq $verifiedDstJarSha) -and $stagedCache.selfTestOk -and (-not [string]::IsNullOrWhiteSpace($stagedCache.jarVersion))
        if ($selfTestCacheHit) {
          $trayStaged = $true
          Add-CheckResult "fluxtray_jar" "REQUIRED" "PASS" "FluxTray.jar" "$($stagedCache.jarVersion) — SHA-256 OK, self-test cached ($dstTray)." "" $false
        } else {
          $verRes = Invoke-NativeCapture "java" @("-jar", $dstTray, "--version")
          $selfRes = Invoke-NativeCapture "java" @("-Djava.awt.headless=true", "-jar", $dstTray, "--self-test")
          if ($verRes.ExitCode -eq 0 -and $selfRes.ExitCode -eq 0) {
            $trayStaged = $true
            if (-not [string]::IsNullOrEmpty($verifiedDstJarSha)) {
              $stagedCache.jarSha256 = $verifiedDstJarSha
              $stagedCache.jarVersion = $verRes.Output
              $stagedCache.selfTestOk = $true
              $stagedCacheDirty = $true
            }
            Add-CheckResult "fluxtray_jar" "REQUIRED" "PASS" "FluxTray.jar" "$($verRes.Output) — self-test PASS ($dstTray)." "" $false
          } else {
            $stagedCache.selfTestOk = $false
            $stagedCacheDirty = $true
            $revertNote = ""
            if ($replacedTray -and (Test-Path -LiteralPath $prevBackup -PathType Leaf)) {
              try {
                Copy-Item -LiteralPath $prevBackup -Destination $dstTray -Force
                if (Test-SameFileHash $prevBackup $dstTray) {
                  Remove-Item -LiteralPath $prevBackup -Force -ErrorAction SilentlyContinue
                  $revertNote = " Reverted to previous local FluxTray.jar."
                } else {
                  $revertNote = " Revert hash mismatch; kept FluxTray.jar.prev."
                }
              } catch { }
            }
            Add-CheckResult "fluxtray_jar" "REQUIRED" "FAIL" "FluxTray.jar" "Self-test failed (version rc=$($verRes.ExitCode), self-test rc=$($selfRes.ExitCode)).$revertNote" "Re-copy a fresh FluxTray.jar from Drive or USB (file may be corrupted) and retry." $false
          }
        }
      }
    }

    if (-not $CheckOnly -and (-not $bundleBlocked)) {
      foreach ($helperName in @("setup-ct-laptop.ps1", "check-laptop.cmd")) {
        $hDst = Join-Path $InstallDir $helperName
        $hExpSha = ""
        $hSrc = if ($activeBundle -and $activeBundle.Valid -and $activeBundle.Files.ContainsKey($helperName)) {
          if ($activeBundle.Hashes -and $activeBundle.Hashes.ContainsKey($helperName)) {
            $hExpSha = [string]$activeBundle.Hashes[$helperName]
          }
          $activeBundle.Files[$helperName]
        } else {
          Select-StagedSourceFile ([System.IO.Path]::Combine($HubDir, $helperName)) (Join-Path $scriptRootDir $helperName) $hDst $helperName
        }
        if ($hSrc -and -not (Test-SameFilePath $hSrc $hDst)) {
          $hSame = if (-not [string]::IsNullOrEmpty($hExpSha)) { Test-FileMatchesExpectedHash $hDst $hExpSha } else { Test-SameFileHash $hSrc $hDst }
          if (-not $hSame) {
            try {
              $hTmp = $hDst + ".tmp"
              Copy-Item -LiteralPath $hSrc -Destination $hTmp -Force
              $hOk = if (-not [string]::IsNullOrEmpty($hExpSha)) { Test-FileMatchesExpectedHash $hTmp $hExpSha } else { Test-SameFileHash $hSrc $hTmp }
              if ($hOk) {
                Move-Item -LiteralPath $hTmp -Destination $hDst -Force
              } else {
                Remove-Item -LiteralPath $hTmp -Force -ErrorAction SilentlyContinue
              }
            } catch { }
          }
        }
      }
    }
  } else {
    $trayStaged = Test-Path $dstTray
  }

  $javawExe = Resolve-JavawPath $javawExe
  $cleanHubArg = if (-not [string]::IsNullOrWhiteSpace($HubDir)) { $HubDir.Trim().TrimEnd("\") } else { "" }
  $cleanStateArg = if (-not [string]::IsNullOrWhiteSpace($StateDir)) { $StateDir.Trim().TrimEnd("\") } else { "" }
  $codeDir = if (-not [string]::IsNullOrEmpty($cleanHubArg)) { [System.IO.Path]::Combine($cleanHubArg, "code") } else { "" }
  $logsDir = if (-not [string]::IsNullOrEmpty($cleanHubArg)) { [System.IO.Path]::Combine($cleanHubArg, "logs") } else { "" }
  $trayLaunchArgs = "-jar `"{0}`" --tray" -f $dstTray
  if (-not [string]::IsNullOrEmpty($cleanHubArg)) {
    $trayLaunchArgs = '{0} --hub "{1}" --code-dir "{2}" --logs-dir "{3}"' -f $trayLaunchArgs, $cleanHubArg, $codeDir, $logsDir
  }
  if (-not [string]::IsNullOrEmpty($cleanStateArg)) {
    $trayLaunchArgs = '{0} --state-dir "{1}"' -f $trayLaunchArgs, $cleanStateArg
  }
  if (-not [string]::IsNullOrWhiteSpace($resolvedLaptopId) -and $resolvedLaptopId -ne "unassigned") {
    $trayLaunchArgs = '{0} --laptop-id "{1}"' -f $trayLaunchArgs, $resolvedLaptopId
  }
  $startupDir = if ($isIsolatedLayout) { $InstallDir } else { [Environment]::GetFolderPath("Startup") }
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
        $shortcut.Arguments = $trayLaunchArgs
        $shortcut.WorkingDirectory = $InstallDir
        $shortcut.Description = "FLUX 10413 Driver Station Tray Agent"
        $shortcut.Save()
        if (-not $isIsolatedLayout) {
          Get-ChildItem -LiteralPath $startupDir -Filter "FluxTray*.lnk" -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -ne "FluxTray 10413.lnk" } | ForEach-Object {
            try { Remove-Item -LiteralPath $_.FullName -Force -ErrorAction SilentlyContinue } catch { }
          }
        }
        Add-CheckResult "startup_shortcut" "REQUIRED" "PASS" "Startup Shortcut" "Ready ($shortcutPath -> $javawExe)." "" (-not $javaOk)
      } catch {
        Add-CheckResult "startup_shortcut" "REQUIRED" "FAIL" "Startup Shortcut" "Could not create shortcut ($($_.Exception.Message))." "Check write permissions to shell:startup and retry." $false
      }
    }
  }

  $desktopDir = if ($isIsolatedLayout) { "" } else { [Environment]::GetFolderPath("Desktop") }
  $desktopShortcutPath = if (-not [string]::IsNullOrWhiteSpace($desktopDir)) { Join-Path $desktopDir "FluxTray 10413.lnk" } else { "" }
  if ((Should-RunCheck "desktop_shortcut") -and (-not [string]::IsNullOrWhiteSpace($desktopShortcutPath))) {
    if (-not (Test-Path $dstTray)) {
      Add-CheckResult "desktop_shortcut" "OPTIONAL" "SKIP" "Desktop Shortcut" "Skipped because FluxTray.jar is not staged yet." "Fix FluxTray.jar first, then retry." $true
    } elseif ($CheckOnly) {
      if (Test-Path $desktopShortcutPath) {
        Add-CheckResult "desktop_shortcut" "OPTIONAL" "PASS" "Desktop Shortcut" "FOUND ($desktopShortcutPath)" "" $false
      } else {
        Add-CheckResult "desktop_shortcut" "OPTIONAL" "WARN" "Desktop Shortcut" "Not created yet ($desktopShortcutPath)." "Run Check & Repair (option 1) to add a Desktop shortcut." $false
      }
    } else {
      try {
        $wshDesk = New-Object -ComObject WScript.Shell
        $deskSc = $wshDesk.CreateShortcut($desktopShortcutPath)
        $deskSc.TargetPath = $javawExe
        $deskSc.Arguments = $trayLaunchArgs
        $deskSc.WorkingDirectory = $InstallDir
        $deskSc.Description = "FLUX 10413 Driver Station Tray Agent"
        $deskSc.Save()
        Add-CheckResult "desktop_shortcut" "OPTIONAL" "PASS" "Desktop Shortcut" "Ready ($desktopShortcutPath)." "" $false
      } catch {
        Add-CheckResult "desktop_shortcut" "OPTIONAL" "WARN" "Desktop Shortcut" "Could not create Desktop shortcut ($($_.Exception.Message))." "You can still launch FluxTray from the Startup folder." $false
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
    $nowTunerMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $tunerAgeMs = $nowTunerMs - [long]$stagedCache.tunerCheckedMs
    $tunerCacheHit = $isQuickMode -and ([long]$stagedCache.tunerCheckedMs -gt [long]0) -and ($tunerAgeMs -ge [long]0) -and ($tunerAgeMs -lt [long]86400000) -and (-not [string]::IsNullOrWhiteSpace($stagedCache.tunerDetail))
    if ($tunerCacheHit) {
      Add-CheckResult "tuner_x" "OPTIONAL" "PASS" "Phoenix Tuner X" "$($stagedCache.tunerDetail) [cached; run option [V] to refresh]" "" $false
    } else {
      $tunerFoundLabel = $null
      $tunerApp = Get-AppxPackage -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -like "*Phoenix*Tuner*" -or $_.Name -like "*TunerX*" -or $_.Name -like "*CTRE*Phoenix*" -or $_.Name -like "*CrossTheRoad*" -or $_.Name -like "*CTRE*Tuner*" } |
        Select-Object -First 1
      if (-not $tunerApp) {
        try {
          $tunerApp = Get-AppxPackage -AllUsers -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like "*Phoenix*Tuner*" -or $_.Name -like "*TunerX*" -or $_.Name -like "*CTRE*Phoenix*" -or $_.Name -like "*CrossTheRoad*" -or $_.Name -like "*CTRE*Tuner*" } |
            Select-Object -First 1
        } catch { }
      }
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
        $shortcutDirs = @(
          (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs"),
          (Join-Path $env:ProgramData "Microsoft\Windows\Start Menu\Programs")
        )
        if (-not [string]::IsNullOrWhiteSpace($desktopDir)) {
          $shortcutDirs += $desktopDir
        }
        foreach ($sm in $shortcutDirs) {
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
        $stagedCache.tunerDetail = "FOUND ($tunerFoundLabel)"
        $stagedCache.tunerCheckedMs = $nowTunerMs
        $stagedCacheDirty = $true
        Add-CheckResult "tuner_x" "OPTIONAL" "PASS" "Phoenix Tuner X" "FOUND ($tunerFoundLabel)" "" $false
      } else {
        if ([long]$stagedCache.tunerCheckedMs -gt [long]0 -or (-not [string]::IsNullOrEmpty($stagedCache.tunerDetail))) {
          $stagedCache.tunerDetail = ""
          $stagedCache.tunerCheckedMs = [long]0
          $stagedCacheDirty = $true
        }
        Add-CheckResult "tuner_x" "OPTIONAL" "WARN" "Phoenix Tuner X" "Not detected in Appx/Program Files/Registry/Start Menu/Desktop." "Install Phoenix Tuner X from Microsoft Store if this laptop will run CAN/firmware diagnostics [MENTOR]." $false
      }
    }
  }

  $dstStable = Join-Path $InstallDir "STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"
  $stagedStableName = ""
  if (Should-RunCheck "stable_package") {
    $bundleStableKey = $null
    if ($activeBundle -and $activeBundle.Valid) {
      $bundleStableKey = $activeBundle.Files.Keys | Where-Object { $_ -match '^STABLE_.*_fluxpkg\.zip$' } | Sort-Object -Descending | Select-Object -First 1
    }
    $stableTier = if ($bundleStableKey) { "REQUIRED" } else { "OPTIONAL" }
    $stableCandidate = $null
    if ($bundleStableKey) {
      $stableCandidate = Get-Item -LiteralPath $activeBundle.Files[$bundleStableKey] -ErrorAction SilentlyContinue
    } elseif ((-not $bundleBlocked) -and (-not $PreferHub) -and (-not (Test-SameFilePath $scriptRootDir $InstallDir))) {
      $stableCandidate = Get-ChildItem -Path $scriptRootDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
    }
    if ((-not $bundleBlocked) -and (-not $stableCandidate) -and $hubExists) {
      $stableCandidate = Get-ChildItem -Path $HubDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
    }
    if ($stableCandidate) {
      $dstStable = Join-Path $InstallDir $stableCandidate.Name
      $stableHubPath = if ($hubExists) { [System.IO.Path]::Combine($HubDir, $stableCandidate.Name) } else { "" }
      $stableSiblingPath = Join-Path $scriptRootDir $stableCandidate.Name
      $expectedStableSha = ""
      if ($bundleStableKey -and $activeBundle.Hashes -and $activeBundle.Hashes.ContainsKey($bundleStableKey)) {
        $expectedStableSha = [string]$activeBundle.Hashes[$bundleStableKey]
      }
      $chosenStable = if ($bundleStableKey) {
        $activeBundle.Files[$bundleStableKey]
      } else {
        Select-StagedSourceFile $stableHubPath $stableSiblingPath $dstStable $stableCandidate.Name
      }
      $stableAlreadyMatches = $false
      if ($chosenStable) {
        if (Test-SameFilePath $chosenStable $dstStable) {
          $stableAlreadyMatches = $true
        } elseif (-not [string]::IsNullOrEmpty($expectedStableSha)) {
          $stableAlreadyMatches = Test-FileMatchesExpectedHash $dstStable $expectedStableSha
        } else {
          $stableAlreadyMatches = Test-SameFileHash $chosenStable $dstStable
        }
      }
      if ($chosenStable -and (-not $CheckOnly) -and (-not $bundleBlocked) -and (-not $stableAlreadyMatches)) {
        $tmpStable = $dstStable + ".tmp"
        $prevStable = $dstStable + ".prev"
        try {
          New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
          Copy-Item -LiteralPath $chosenStable -Destination $tmpStable -Force
          $tmpStOk = if (-not [string]::IsNullOrEmpty($expectedStableSha)) { Test-FileMatchesExpectedHash $tmpStable $expectedStableSha } else { Test-SameFileHash $chosenStable $tmpStable }
          if (-not $tmpStOk) {
            throw "Copied $($stableCandidate.Name) SHA-256 did not match source."
          }
          if (Test-Path -LiteralPath $dstStable -PathType Container) {
            throw "Destination $dstStable is a directory, not a file."
          }
          if (Test-Path -LiteralPath $dstStable -PathType Leaf) {
            Copy-Item -LiteralPath $dstStable -Destination $prevStable -Force
          }
          Move-Item -LiteralPath $tmpStable -Destination $dstStable -Force
          $dstStOk = if (-not [string]::IsNullOrEmpty($expectedStableSha)) { Test-FileMatchesExpectedHash $dstStable $expectedStableSha } else { Test-SameFileHash $chosenStable $dstStable }
          if (-not $dstStOk) {
            throw "Installed $($stableCandidate.Name) SHA-256 did not match source."
          }
          if (Test-Path -LiteralPath $prevStable -PathType Leaf) {
            try { Remove-Item -LiteralPath $prevStable -Force -ErrorAction SilentlyContinue } catch { }
          }
          $stagedStableName = $stableCandidate.Name
          Add-CheckResult "stable_package" $stableTier "PASS" "STABLE Robot Package" "Staged & SHA-256 verified $($stableCandidate.Name) into $InstallDir." "" $false
        } catch {
          $sErr = $_.Exception.Message
          if (Test-Path -LiteralPath $tmpStable) {
            try { Remove-Item -LiteralPath $tmpStable -Force -ErrorAction SilentlyContinue } catch { }
          }
          if (Test-Path -LiteralPath $prevStable -PathType Leaf) {
            try {
              Copy-Item -LiteralPath $prevStable -Destination $dstStable -Force
              if (Test-SameFileHash $prevStable $dstStable) {
                Remove-Item -LiteralPath $prevStable -Force -ErrorAction SilentlyContinue
              }
            } catch { }
          }
          $stagedStableName = ""
          $sStatus = if ($stableTier -eq "REQUIRED") { "FAIL" } else { "WARN" }
          Add-CheckResult "stable_package" $stableTier $sStatus "STABLE Robot Package" "Could not copy/verify $($stableCandidate.Name): $sErr (prior STABLE package preserved)." "Confirm write access to $InstallDir (if standard user, grant permission [ADMIN/MENTOR]) and retry." $false
        }
      } elseif ($chosenStable -and (Test-Path -LiteralPath $dstStable) -and $stableAlreadyMatches) {
        $stagedStableName = $stableCandidate.Name
        Add-CheckResult "stable_package" $stableTier "PASS" "STABLE Robot Package" "Verified $($stableCandidate.Name) (SHA-256 matches)." "" $false
      } elseif ($CheckOnly -and (-not (Test-Path -LiteralPath $dstStable))) {
        Add-CheckResult "stable_package" "OPTIONAL" "WARN" "STABLE Robot Package" "Available at $chosenStable but not yet staged to $dstStable (check-only mode)." "Run Start Practice (option 1) to copy and verify $($stableCandidate.Name)." $false
      } else {
        Add-CheckResult "stable_package" "OPTIONAL" "WARN" "STABLE Robot Package" "Found $($stableCandidate.Name), not verified locally yet." "Run Start Practice (option 1) to stage and verify." $false
      }
    } else {
      $existingStable = if (Test-Path $InstallDir) {
        Get-ChildItem -Path $InstallDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
          Sort-Object LastWriteTime -Descending |
          Select-Object -First 1
      } else { $null }
      if ($existingStable) {
        $dstStable = $existingStable.FullName
        $stagedStableName = $existingStable.Name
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
      $presetsDir = [System.IO.Path]::Combine($codeDir, "configs\presets")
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
  $gitCmd = if ($IncludeSourceCheckout -or (-not $isQuickMode)) { Get-Command git -ErrorAction SilentlyContinue } else { $null }
  if (Should-RunCheck "git") {
    if ($isQuickMode -and (-not $IncludeSourceCheckout)) {
      Add-CheckResult "git" "OPTIONAL" "SKIP" "Git for Windows" "Skipped in quick mode (use option [V] or [3] to check Git)." "" $false
    } elseif ($gitCmd) {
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
      Add-CheckResult "source_repo" "OPTIONAL" "SKIP" "Developer Source Repo (Optional)" "Not needed for routine practice — routine updates need no source checkout (use option [3] Developer setup to clone)." "" $false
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

  $localChecksMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $tLocalStartMs
  $robotDiagStatus = "NOT_CHECKED"
  $robotDiagId = ""
  if ($SkipRobotCheck) {
    $robotStatusLine = "Robot check skipped — Re-run Start Practice without --skip-robot when connected."
  } elseif ((-not $javaOk) -or (-not $trayStaged)) {
    $robotStatusLine = "Robot check blocked — Fix Java and FluxTray.jar first, then retry."
  } else {
    $robotStatusLine = "Robot check blocked — Connect the robot (USB or robot Wi-Fi, Disabled) and retry."
  }
  if ((-not $SkipRobotCheck) -and $javaOk -and $trayStaged -and (Should-RunCheck "robot_diag")) {
    Write-Section "5. Attached Robot Diagnostics (Read-Only, No Motion)"
    $expectedStableForStatus = ""
    if ((-not [string]::IsNullOrWhiteSpace($dstStable)) -and (Test-Path -LiteralPath $dstStable -PathType Leaf)) {
      $expectedStableForStatus = $dstStable
    } elseif ($activeBundle -and $activeBundle.Valid) {
      $bKey = $activeBundle.Files.Keys | Where-Object { $_ -match '^STABLE_.*_fluxpkg\.zip$' } | Sort-Object -Descending | Select-Object -First 1
      if ($bKey -and (Test-Path -LiteralPath $activeBundle.Files[$bKey] -PathType Leaf)) {
        $expectedStableForStatus = $activeBundle.Files[$bKey]
      }
    } elseif (Test-Path -LiteralPath $InstallDir -PathType Container) {
      $localStable = Get-ChildItem -LiteralPath $InstallDir -Filter "STABLE_*_fluxpkg.zip" -File -ErrorAction SilentlyContinue | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
      if ($localStable) { $expectedStableForStatus = $localStable.FullName }
    }
    $robotJsonPath = Join-Path $attemptDir "robot-readiness.json"
    $statusArgs = @("-Djava.awt.headless=true", "-jar", $dstTray, "--robot-status", "--robot", $RobotId, "--roborio", "--state-dir", $StateDir, "--laptop-id", $resolvedLaptopId, "--attempt-id", $attemptId, "--result-file", $robotJsonPath)
    if (-not [string]::IsNullOrWhiteSpace($RobotHost)) {
      $statusArgs += @("--host", $RobotHost.Trim())
    }
    if ($isQuickMode) {
      $statusArgs += "--quick"
    } elseif ($isVerifyMode -or $isInitRepairMode) {
      $statusArgs += @("--verify", "--record-baseline")
    }
    if (-not [string]::IsNullOrEmpty($expectedStableForStatus)) {
      $statusArgs += @("--package", $expectedStableForStatus)
    }
    $tRobotStartMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $rRes = Invoke-NativeCapture "java" $statusArgs
    $robotReadMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $tRobotStartMs
    if ($rRes.ExitCode -eq 2 -or ($rRes.Output -match 'Generation\s*:\s*UNREACHABLE')) {
      $robotDiagStatus = "NOT_CONNECTED"
      $robotStatusLine = "Robot check blocked — Connect the robot (USB or robot Wi-Fi, Disabled) and retry."
      Add-CheckResult "robot_diag" "OPTIONAL" "SKIP" "Attached Robot (Read-Only)" "Robot not connected (USB/radio unreachable)." "Connect robot by USB (172.22.11.2) or robot Wi-Fi (10.104.13.2), Disabled and off-field, to inspect it." $false
    } elseif ($rRes.ExitCode -eq 0 -or $rRes.ExitCode -eq 1) {
      $parsed = Parse-RobotStatusOutput $rRes.RawOutput $RobotId
      $robotDiagId = $parsed.RobotId
      $checkedAt = if (-not [string]::IsNullOrWhiteSpace($parsed.CheckedAt)) { $parsed.CheckedAt } else { (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ") }
      $rjObj = $null
      if (Test-Path -LiteralPath $robotJsonPath -PathType Leaf) {
        try { $rjObj = (Get-Content -LiteralPath $robotJsonPath -Raw -Encoding UTF8 -ErrorAction Stop) | ConvertFrom-Json -ErrorAction Stop } catch { $rjObj = $null }
      }
      if ($null -ne $rjObj) {
        $robotObservedId = if ($null -ne $rjObj.PSObject.Properties['observedRobotId']) { [string]$rjObj.observedRobotId } else { [string]$rjObj.robotId }
        if ($null -ne $rjObj.PSObject.Properties['expectedRobotId'] -and (-not [string]::IsNullOrWhiteSpace([string]$rjObj.expectedRobotId))) { $robotExpectedId = [string]$rjObj.expectedRobotId }
        $robotDiagId = $robotObservedId
        $robotVerificationDepth = [string]$rjObj.verificationDepth
        $robotHardwareHold = [bool]$rjObj.hardwareHold
        $robotHardwareStatus = [string]$rjObj.hardwareClearanceStatus
        if ($null -ne $rjObj.PSObject.Properties['expectedClearanceStatus'] -and (-not [string]::IsNullOrWhiteSpace([string]$rjObj.expectedClearanceStatus))) { $robotExpectedClearanceStatus = [string]$rjObj.expectedClearanceStatus }
        if ($null -ne $rjObj.PSObject.Properties['hardwareClearanceMatches']) { $robotClearanceMatches = [bool]$rjObj.hardwareClearanceMatches }
        $robotNextAction = [string]$rjObj.nextAction
      } elseif (-not [string]::Equals($parsed.RobotId, "UNKNOWN", [System.StringComparison]::OrdinalIgnoreCase)) {
        $robotObservedId = $parsed.RobotId
      }
      if ($rRes.ExitCode -eq 0 -and (-not $robotHardwareHold) -and $parsed.Ok -and ($parsed.VerificationMode -eq "APPROVED_BUNDLE_MATCH") -and ([string]::IsNullOrWhiteSpace($parsed.SetupVerdict) -or $parsed.SetupVerdict -eq "Robot setup verified")) {
        $robotDiagStatus = "CONNECTED_OK"
        $robotStatusLine = "Robot setup verified (settings: $($parsed.EffectiveConfig); recovery: $($parsed.RecoveryCopy); checked $checkedAt) — Robot setup verified is not permission to enable."
        Add-CheckResult "robot_diag" "OPTIONAL" "PASS" "Attached Robot (Read-Only)" $parsed.Summary "" $false
      } elseif ($rRes.ExitCode -eq 0 -and (-not $robotHardwareHold) -and $isQuickMode -and $parsed.Ok -and ($parsed.VerificationMode -eq "QUICK_STAMP_MATCH")) {
        $robotDiagStatus = "CONNECTED_OK"
        $robotStatusLine = "Quick check verified (metadata match, not proof of every byte; settings: $($parsed.EffectiveConfig); recovery: $($parsed.RecoveryCopy); checked $checkedAt) — Robot setup verified is not permission to enable."
        Add-CheckResult "robot_diag" "OPTIONAL" "PASS" "Attached Robot (Read-Only)" "$($parsed.Summary) [quick metadata match]" "" $false
      } elseif ($null -ne $rjObj -and ([string]$rjObj.robotStatus -eq "HARDWARE_HOLD")) {
        $robotDiagStatus = "HARDWARE_HOLD"
        $robotStatusLine = "Hardware hold — $([string]$rjObj.reason) (software repair cannot clear a hardware hold)."
        Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" $robotStatusLine "Stay Disabled and have a mentor record hardware clearance." $false
      } elseif ($parsed.SetupVerdict -eq "Identity only") {
        $robotDiagStatus = "NEEDS_ATTENTION"
        $robotStatusLine = "Identity only (checked $checkedAt) — Run guided Initialize Robot with a clean STABLE package."
        Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" "$($parsed.Summary) [Identity only]" "Keep robot Disabled and run guided Initialize Robot with a clean STABLE package." $false
      } elseif ($parsed.SetupVerdict.StartsWith("Installed, not verified")) {
        $robotDiagStatus = "NEEDS_ATTENTION"
        $robotStatusLine = "$($parsed.SetupVerdict) (checked $checkedAt)"
        Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" "$($parsed.Summary) [$($parsed.SetupVerdict)]" "Keep robot Disabled and review robot status before enabling." $false
      } else {
        $rawRjStatus = if ($null -ne $rjObj) { [string]$rjObj.robotStatus } else { "" }
        $robotDiagStatus = if ($rawRjStatus -in @("BLOCKED", "NEEDS_REPAIR", "MISSING_BASELINE", "INTERRUPTED_SETUP", "NOT_VERIFIED", "HARDWARE_HOLD")) { $rawRjStatus } else { "NEEDS_ATTENTION" }
        $vText = if ($parsed.SetupVerdict.StartsWith("Robot check blocked")) { $parsed.SetupVerdict } else { "Robot check blocked — $($parsed.Issues -join '; ')" }
        $robotStatusLine = "$vText (checked $checkedAt)"
        $rFix = if ($parsed.HasSerialMismatch) { "STOP: Wrong controller hardware serial ($($parsed.SerialMatch)). Check cables or run supervised controller replacement (mentor)." } elseif ($parsed.HasFwMismatch) { "Update mismatched CAN device firmware in Phoenix Tuner X before enabling drive. Do NOT enable." } else { "Review robot status ($($parsed.Issues -join '; ')); keep robot Disabled and run guided Initialize Robot if needed." }
        Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" "$($parsed.Summary) [ATTENTION: $($parsed.Issues -join '; ')]" $rFix $false
      }
    } elseif ($rRes.ExitCode -eq 4) {
      $robotDiagStatus = "NOT_VERIFIED"
      $robotStatusLine = "Not verified — Robot status probe timed out; confirm USB/Wi-Fi connection and retry."
      Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" "NOT_VERIFIED (probe timed out)." "Confirm USB/Wi-Fi connection and retry." $false
    } else {
      $robotDiagStatus = "UNKNOWN"
      $robotStatusLine = "Robot check blocked — Status probe exited $($rRes.ExitCode); confirm USB/Wi-Fi connection and retry."
      Add-CheckResult "robot_diag" "OPTIONAL" "WARN" "Attached Robot (Read-Only)" "UNKNOWN (probe exited $($rRes.ExitCode))." "Confirm USB/Wi-Fi connection and retry." $false
    }
  }

  $preLaunchReqFail = 0
  foreach ($r in $checkResults) {
    if ($r.Tier -eq "REQUIRED" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) { $preLaunchReqFail++ }
  }
  $effectiveLaunchArgs = $trayLaunchArgs
  $setupRequestId = ""
  $setupRequestDispatched = $false
  if ($OpenSetup) {
    $setupRequestId = [Guid]::NewGuid().ToString("N")
    $effectiveLaunchArgs = '{0} --open-setup --robot "{1}" --host "{2}" --setup-request-id "{3}" --attempt-id "{4}"' -f $effectiveLaunchArgs, $RobotId, $RobotHost, $setupRequestId, $trayAttemptId
  }
  $explicitLaunchRetry = ((Should-RunCheck "fluxtray_launch") -or (Should-RunCheck "setup_wizard")) -and (-not (Should-RunCheck "fluxtray_jar"))
  if ((-not $CheckOnly) -and (-not $NoLaunch) -and (-not $trayStopBlocked) -and ((Should-RunCheck "fluxtray_jar") -or (Should-RunCheck "fluxtray_launch") -or (Should-RunCheck "setup_wizard"))) {
    if ($preLaunchReqFail -gt 0 -or (-not $trayStaged) -or (-not $javaOk)) {
      if ($explicitLaunchRetry) {
        Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Cannot retry launch because a required check failed or FluxTray.jar/Java is not ready." "Run full Start Practice (option 1) to stage FluxTray.jar first." $false
      } else {
        Add-CheckResult "fluxtray_launch" "OPTIONAL" "SKIP" "FluxTray Running" "Skipped auto-start because a required check failed or FluxTray.jar is not ready." "Fix the failed required item and re-run Start Practice." $false
      }
    } elseif (@(Get-RunningFluxTrayProcesses $procScopeInst $procScopeState).Count -gt 0) {
      $trayRelaunchVerified = $true
      $alreadyNote = "Already running (left untouched)."
      if ($OpenSetup) {
        try {
          $reqNowMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
          $reqBody = "REQUEST_ID=$setupRequestId`nATTEMPT_ID=$trayAttemptId`nROBOT_ID=$RobotId`nHOST=$RobotHost`nCREATED_EPOCH_MS=$reqNowMs`n"
          Write-TextAtomic (Join-Path $StateDir "open-setup.request") $reqBody
          $setupRequestDispatched = $true
          $alreadyNote = "Already running; sent open-setup request ($setupRequestId)."
        } catch {
          $alreadyNote = "Already running; could not write open-setup request ($($_.Exception.Message))."
        }
      }
      Add-CheckResult "fluxtray_launch" "REQUIRED" "PASS" "FluxTray Running" $alreadyNote "" $false
    } else {
      try {
        $launchExe = Resolve-JavawPath $javawExe
        Start-Process -FilePath $launchExe -ArgumentList $effectiveLaunchArgs -WorkingDirectory $InstallDir -WindowStyle Hidden -ErrorAction Stop | Out-Null
        Start-Sleep -Seconds 2
        if (@(Get-RunningFluxTrayProcesses $procScopeInst $procScopeState).Count -gt 0) {
          $trayRelaunchVerified = $true
          if ($OpenSetup) { $setupRequestDispatched = $true }
          $startedMsg = "Started FluxTray 10413 (check the F icon in the system tray / ^ overflow)."
          Add-CheckResult "fluxtray_launch" "REQUIRED" "PASS" "FluxTray Running" $startedMsg "" $false
        } elseif ($replacedTray -and (Test-Path -LiteralPath $prevBackup -PathType Leaf)) {
          $revMsg = "Reverted to previous local FluxTray.jar."
          try {
            Copy-Item -LiteralPath $prevBackup -Destination $dstTray -Force
            if (-not (Test-SameFileHash $prevBackup $dstTray)) {
              $revMsg = "Revert hash mismatch; kept FluxTray.jar.prev."
            }
          } catch {
            $revMsg = "Could not revert automatically; FluxTray.jar.prev preserved."
          }
          $trayStaged = $false
          Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Updated FluxTray.jar did not stay running after launch. $revMsg" "Inspect %USERPROFILE%\.fluxtray\fluxtray.log and retry." $false
        } else {
          Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Launched FluxTray 10413, but the process did not stay running." "Inspect %USERPROFILE%\.fluxtray\fluxtray.log and retry." $false
        }
      } catch {
        $lErr = $_.Exception.Message
        if ($replacedTray -and (Test-Path -LiteralPath $prevBackup -PathType Leaf)) {
          $revMsg = "reverted to previous FluxTray.jar."
          try {
            Copy-Item -LiteralPath $prevBackup -Destination $dstTray -Force
            if (-not (Test-SameFileHash $prevBackup $dstTray)) {
              $revMsg = "revert hash mismatch; kept FluxTray.jar.prev."
            }
          } catch {
            $revMsg = "could not revert automatically; FluxTray.jar.prev preserved."
          }
          $trayStaged = $false
          Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Could not start updated FluxTray ($lErr); $revMsg" "Inspect %USERPROFILE%\.fluxtray\fluxtray.log and retry." $false
        } else {
          Add-CheckResult "fluxtray_launch" "REQUIRED" "FAIL" "FluxTray Running" "Could not start FluxTray ($lErr)." "Inspect %USERPROFILE%\.fluxtray\fluxtray.log and retry." $false
        }
      }
    }
  }

  if ($OpenSetup) {
    if ($CheckOnly -or $NoLaunch) {
      $wizardStatusLine = "Skipped (-CheckOnly or -NoLaunch)"
      Add-CheckResult "setup_wizard" "OPTIONAL" "SKIP" "Guided Setup Wizard" "Skipped because -CheckOnly or -NoLaunch was passed." "" $false
    } elseif (-not $setupRequestDispatched) {
      $wizardStatusLine = "Blocked — FluxTray was not running or open-setup request could not be sent."
      Add-CheckResult "setup_wizard" "REQUIRED" "FAIL" "Guided Setup Wizard" $wizardStatusLine "Fix laptop checks or FluxTray launch, then retry." $false
    } else {
      $ack = Wait-ForSetupWizardAck $StateDir $setupRequestId $WizardAckTimeoutSec
      $wizardAckStatus = $ack.Status
      if ($ack.Matched -and $ack.Status -eq "OPENED") {
        $wizardStatusLine = "Opened (request acknowledged)"
        Add-CheckResult "setup_wizard" "REQUIRED" "PASS" "Guided Setup Wizard" "Wizard opened and acknowledged (request=$setupRequestId)." "" $false
      } elseif ($ack.Matched -and $ack.Status -eq "BUSY") {
        $ackDetail = if (-not [string]::IsNullOrWhiteSpace($ack.Detail)) { $ack.Detail } else { "another setup is active" }
        $wizardStatusLine = "Blocked — Guided setup wizard is busy ($ackDetail)."
        Add-CheckResult "setup_wizard" "REQUIRED" "FAIL" "Guided Setup Wizard" $wizardStatusLine "Wait for the active setup in FluxTray to finish, then retry." $false
      } else {
        $ackDetail = if (-not [string]::IsNullOrWhiteSpace($ack.Detail)) { $ack.Detail } else { "no acknowledgement received" }
        $wizardStatusLine = "Blocked — Wizard did not confirm opening ($($ack.Status): $ackDetail)."
        Add-CheckResult "setup_wizard" "REQUIRED" "FAIL" "Guided Setup Wizard" $wizardStatusLine "Open right-click F -> Initialize Robot... or retry Start Practice." $false
      }
    }
  }

  if ((-not $CheckOnly) -and (-not $bundleBlocked) -and $trayStaged) {
    try {
      $mWritten = Write-InstalledManifest $InstallDir $stagedStableName
      Add-CheckResult "installed_manifest" "OPTIONAL" "PASS" "Local Verified Manifest" "Wrote $mWritten for offline Get Ready." "" $false
    } catch {
      Add-CheckResult "installed_manifest" "OPTIONAL" "WARN" "Local Verified Manifest" "Could not write installed-manifest.sha256 ($($_.Exception.Message))." "Check write permissions on $InstallDir and retry Initialize/Repair." $false
    }
    if ($isIsolatedLayout) {
      try {
        $envLines = @(
          "# Isolated FLUX 10413 rehearsal paths (generated by Initialize/Repair)",
          ("FLUX_INSTALL_DIR=" + $InstallDir),
          ("FLUX_STATE_DIR=" + $StateDir),
          ("FLUX_HUB_DIR=" + $HubDir)
        )
        Write-TextAtomic ([System.IO.Path]::Combine($InstallDir, "flux-paths.env")) (($envLines -join "`r`n") + "`r`n")
      } catch { }
    }
    try {
      $grLinks = @(Install-GetReadyShortcuts $InstallDir $GetReadyShortcutDir $StateDir $HubDir $isIsolatedLayout)
      if ($grLinks.Count -gt 0) {
        Add-CheckResult "get_ready_shortcut" "OPTIONAL" "PASS" "Get Ready Shortcut" "Ready ($($grLinks -join ', '))." "" $false
      }
    } catch {
      Add-CheckResult "get_ready_shortcut" "OPTIONAL" "WARN" "Get Ready Shortcut" "Could not create Get Ready shortcut ($($_.Exception.Message))." "You can still run check-laptop.cmd --get-ready directly." $false
    }
  }

  if ((-not $CheckOnly) -and (-not $bundleBlocked) -and (Should-RunCheck "staging_cleanup")) {
    $cleaned = @(Remove-ObsoleteOwnedStagingFiles $InstallDir $stagedStableName $trayStaged $trayRelaunchVerified)
    if ($cleaned.Count -gt 0) {
      Add-CheckResult "staging_cleanup" "OPTIONAL" "PASS" "Staging Cleanup" "Removed $($cleaned.Count) obsolete staging file(s): $($cleaned -join ', ') (logs, settings, backups, and repo untouched)." "" $false
    } else {
      Add-CheckResult "staging_cleanup" "OPTIONAL" "PASS" "Staging Cleanup" "No obsolete staging files in $InstallDir (logs, settings, backups, and repo untouched)." "" $false
    }
  }

  $reqFail = 0
  $laptopReqFail = 0
  $optWarn = 0
  $firstFix = ""
  $failedIds = New-Object System.Collections.Generic.List[string]
  $javaFailed = $false
  $jarFailed = $false
  foreach ($r in $checkResults) {
    if ($r.Id -eq "java" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) { $javaFailed = $true }
    if ($r.Id -eq "fluxtray_jar" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) { $jarFailed = $true }
    if ($r.Tier -eq "REQUIRED" -and ($r.Status -eq "FAIL" -or $r.Status -eq "WARN")) {
      $reqFail++
      if ($r.Id -ne "setup_wizard") { $laptopReqFail++ }
      $failedIds.Add($r.Id) | Out-Null
      if ([string]::IsNullOrEmpty($firstFix) -and (-not [string]::IsNullOrWhiteSpace($r.Fix))) {
        $firstFix = $r.Fix
      }
    } elseif ($r.Status -eq "FAIL") {
      $optWarn++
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

  $laptopOnlyPass = ($reqFail -eq 0)
  $robotReady = ($robotDiagStatus -eq "CONNECTED_OK") -and (-not $robotHardwareHold)
  $repairOverallPass = $laptopOnlyPass -and $robotReady
  $repairOutcome = if (-not $laptopOnlyPass) {
    "BLOCKED"
  } elseif ($robotHardwareHold -and $robotDiagStatus -eq "HARDWARE_HOLD") {
    "LAPTOP_PASS_HARDWARE_HOLD"
  } elseif ($robotDiagStatus -in @("NEEDS_ATTENTION", "BLOCKED", "NEEDS_REPAIR", "MISSING_BASELINE", "INTERRUPTED_SETUP", "UNKNOWN", "NOT_VERIFIED")) {
    "LAPTOP_PASS_ROBOT_BLOCKED"
  } elseif ($robotDiagStatus -in @("NOT_CONNECTED", "NOT_CHECKED")) {
    "LAPTOP_ONLY_PASS"
  } elseif ($repairOverallPass) {
    "VERIFIED_RUN_GET_READY"
  } else {
    "LAPTOP_ONLY_PASS"
  }
  if ($laptopOnlyPass) {
    $script:attemptResult = "SUCCESS"
    $script:attemptExitCode = "0"
    $script:attemptSummary = if ($repairOverallPass) {
      "Laptop checks passed and robot verified; run Get Ready before pre-drive checks."
    } elseif ($optWarn -eq 0) {
      "Laptop checks passed (laptop only; robot: $robotDiagStatus; 0 warnings)."
    } else {
      "Laptop checks passed with $optWarn optional warning(s) (laptop only; robot: $robotDiagStatus)."
    }
    $script:attemptNextAction = if ($isInitRepairMode) { "Run Get Ready before starting pre-drive checks. Robot setup verified is not permission to enable." } elseif ($robotReady) { "Robot setup verified is not permission to enable." } else { $robotStatusLine }
    $exitCode = 0
  } else {
    $script:attemptResult = "FAILED"
    $script:attemptExitCode = "1"
    $script:attemptSummary = "$reqFail required check(s) failed/blocked ($($failedIds -join ', '))."
    $script:attemptNextAction = if (-not [string]::IsNullOrWhiteSpace($firstFix)) { $firstFix } else { "Review failed checks ($($failedIds -join ', ')) and retry." }
    $exitCode = 1
  }

  if ((-not $CheckOnly) -and $stagedCacheDirty -and (-not $bundleBlocked)) {
    Write-StagedBundleCache $stagedCachePath $stagedCache
  }

  Write-Section "Summary & Shareable Report"
  if ($laptopReqFail -eq 0) {
    Write-Host "Laptop checks passed (laptop only — review robot status below)" -ForegroundColor Green
    if ($optWarn -gt 0) {
      Write-Host "Optional warnings   : $optWarn (review listed fixes)" -ForegroundColor Yellow
    }
  } else {
    $nextFix = if (-not [string]::IsNullOrWhiteSpace($firstFix)) { $firstFix } else { "Review failed checks ($($failedIds -join ', ')) and retry." }
    Write-Host "Laptop blocked — $nextFix" -ForegroundColor Red
  }
  if ($OpenSetup) {
    Write-Host ("Guided setup wizard : {0}" -f $wizardStatusLine) -ForegroundColor Cyan
  }
  $dispExpectedRep = if (-not [string]::IsNullOrWhiteSpace($robotExpectedId)) { $robotExpectedId } else { "none" }
  $dispObservedRep = if (-not [string]::IsNullOrWhiteSpace($robotObservedId)) { $robotObservedId } else { "unknown" }
  $clrDisplayRep = if ($robotExpectedClearanceStatus -ne $robotHardwareStatus -and (-not [string]::IsNullOrWhiteSpace($robotExpectedClearanceStatus))) { "$robotHardwareStatus (expected $dispExpectedRep clearance: $robotExpectedClearanceStatus)" } else { $robotHardwareStatus }
  Write-Host ("Expected robot      : {0}" -f $dispExpectedRep) -ForegroundColor Cyan
  Write-Host ("Observed robot      : {0}" -f $dispObservedRep) -ForegroundColor Cyan
  Write-Host ("Robot status        : {0}" -f $robotStatusLine) -ForegroundColor Cyan
  Write-Host ("Hardware clearance  : {0}" -f $clrDisplayRep) -ForegroundColor Cyan
  Write-Host ("Outcome             : {0}" -f $repairOutcome) -ForegroundColor Cyan

  $shareText = Build-ShareableReportText $modeLabel $reqFail $optWarn
  $savedSharePath = Write-ShareableReport $shareText
  $checksJsonPath = Join-Path $attemptDir "checks.json"
  $laptopIdFile = Join-Path $InstallDir "laptop-id.txt"
  $laptopIdNote = if (Test-Path -LiteralPath $laptopIdFile) { "stored in $laptopIdFile" } else { "check-only; not written yet" }
  Write-Host "Laptop ID         : $resolvedLaptopId ($laptopIdNote)" -ForegroundColor Cyan
  if (-not [string]::IsNullOrWhiteSpace($savedSharePath)) {
    Write-Host "Shareable report  : $savedSharePath" -ForegroundColor Cyan
  }
  $checksJsonSaved = $false
  try {
    Write-ChecksJson $checksJsonPath
    $checksJsonSaved = $true
  } catch { }

  $pendingChecksDir = Join-Path $StateDir "laptop-checks-pending"
  $verdictTag = if ($reqFail -gt 0) { "FAIL" } else { "PASS" }
  $utcStamp = (Get-Date).ToUniversalTime().ToString("yyyyMMddTHHmmssZ")
  $shortRunId = $attemptId.Substring([Math]::Max(0, $attemptId.Length - 8))
  $baseName = "{0}_{1}_{2}" -f $utcStamp, $verdictTag, $shortRunId
  try {
    if (-not [string]::IsNullOrWhiteSpace($savedSharePath) -and (Test-Path -LiteralPath $savedSharePath)) {
      Write-TextAtomic (Join-Path $pendingChecksDir ($baseName + ".txt")) $shareText
    }
    if ($checksJsonSaved -and (Test-Path -LiteralPath $checksJsonPath)) {
      New-Item -ItemType Directory -Force -Path $pendingChecksDir | Out-Null
      Copy-Item -LiteralPath $checksJsonPath -Destination (Join-Path $pendingChecksDir ($baseName + ".json")) -Force
    }
  } catch { }
  $syncRes = Sync-PendingLaptopChecks $HubDir $resolvedLaptopId $pendingChecksDir
  $syncLine = "[{0}] {1}" -f $syncRes.Status, (ConvertTo-ShareableLine $syncRes.Detail)
  Write-Host ("Evidence status     : {0}" -f $syncLine) -ForegroundColor Cyan
  Record-AttemptPhase "laptop-checks-sync" $syncLine
  if (-not [string]::IsNullOrWhiteSpace($SyncStatusFile)) {
    try { Write-TextAtomic $SyncStatusFile ($syncLine + "`r`n") } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($RobotStatusFile)) {
    try { Write-TextAtomic $RobotStatusFile ((ConvertTo-ShareableLine $robotStatusLine) + "`r`n") } catch { }
  }
  if ((-not [string]::IsNullOrWhiteSpace($WizardStatusFile)) -and (-not [string]::IsNullOrWhiteSpace($wizardStatusLine))) {
    try { Write-TextAtomic $WizardStatusFile ((ConvertTo-ShareableLine $wizardStatusLine) + "`r`n") } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($FailedChecksFile) -and $failedIds.Count -gt 0) {
    try { Write-TextAtomic $FailedChecksFile (($failedIds -join ",") + "`r`n") } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($ReportPointerFile) -and -not [string]::IsNullOrWhiteSpace($savedSharePath)) {
    try { Write-TextAtomic $ReportPointerFile ($savedSharePath + "`r`n") } catch { }
  }
  $totalElapsedMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $attemptStartedMs
  $laptopStateTok = if ($laptopReqFail -eq 0) { "PASS" } else { "BLOCKED" }
  $laptopOnlyTok = if ($laptopOnlyPass) { "true" } else { "false" }
  $overallTok = if ($repairOverallPass) { "true" } else { "false" }
  $hwHoldTok = if ($robotHardwareHold) { "true" } else { "false" }
  $clrMatchTok = if ($robotClearanceMatches) { "true" } else { "false" }
  $repairJson = "{`n  `"schemaVersion`": 1,`n  `"attemptId`": `"$(Escape-JsonString $attemptId)`",`n  `"mode`": `"$(if ($isInitRepairMode) { 'INIT_REPAIR' } else { 'ADVANCED' })`",`n  `"outcome`": `"$repairOutcome`",`n  `"laptopStatus`": `"$laptopStateTok`",`n  `"laptopOnlyPass`": $laptopOnlyTok,`n  `"robotStatus`": `"$(Escape-JsonString $robotDiagStatus)`",`n  `"expectedRobotId`": `"$(Escape-JsonString $robotExpectedId)`",`n  `"observedRobotId`": `"$(Escape-JsonString $robotObservedId)`",`n  `"verificationDepth`": `"$(Escape-JsonString $robotVerificationDepth)`",`n  `"hardwareClearanceStatus`": `"$(Escape-JsonString $robotHardwareStatus)`",`n  `"expectedClearanceStatus`": `"$(Escape-JsonString $robotExpectedClearanceStatus)`",`n  `"hardwareClearanceMatches`": $clrMatchTok,`n  `"hardwareHold`": $hwHoldTok,`n  `"overallPass`": $overallTok,`n  `"timedOut`": false,`n  `"reason`": `"$(Escape-JsonString (ConvertTo-ShareableLine $script:attemptSummary))`",`n  `"nextAction`": `"$(Escape-JsonString (ConvertTo-ShareableLine $script:attemptNextAction))`",`n  `"elapsedMs`": $totalElapsedMs,`n  `"launchMs`": $launchMs,`n  `"localChecksMs`": $localChecksMs,`n  `"robotReadMs`": $robotReadMs,`n  `"displayMs`": 0`n}`n"
  try { Write-TextAtomic (Join-Path $attemptDir "readiness-result.json") $repairJson } catch { }
  if (-not [string]::IsNullOrWhiteSpace($ResultFile)) {
    try { Write-TextAtomic $ResultFile $repairJson } catch { }
  }
  if (-not [string]::IsNullOrWhiteSpace($ReadinessSummaryFile)) {
    $sumLines = @(
      "Mode               : $(ConvertTo-ShareableLine $modeLabel)",
      "Outcome            : $repairOutcome",
      "Laptop status      : $laptopStateTok",
      "Expected robot     : $dispExpectedRep",
      "Observed robot     : $dispObservedRep",
      "Hardware clearance : $clrDisplayRep",
      "Next action        : $(ConvertTo-ShareableLine $script:attemptNextAction)",
      "Elapsed            : ${totalElapsedMs} ms"
    )
    try { Write-TextAtomic $ReadinessSummaryFile (($sumLines -join "`r`n") + "`r`n") } catch { }
  }

  $script:attemptFinished = $true
  Record-AttemptPhase "finish" $script:attemptSummary
  if (-not [string]::IsNullOrEmpty($parentAttemptId)) {
    $linkOutcome = if ($OpenSetup) {
      if ($wizardAckStatus -eq "OPENED") { "WIZARD_OPENED" } elseif ($wizardAckStatus -eq "BUSY") { "WIZARD_BUSY" } elseif ($CheckOnly -or $NoLaunch) { "WIZARD_SKIPPED" } else { "WIZARD_BLOCKED" }
    } elseif ($exitCode -eq 0) { "CHILD_SUCCESS" } else { "CHILD_FAILED" }
    $linkDetail = if ($OpenSetup -and (-not [string]::IsNullOrWhiteSpace($wizardStatusLine))) { $wizardStatusLine } else { $script:attemptSummary }
    Append-LinkedParentOutcome "wizard-open" $linkOutcome $script:attemptNextAction $linkDetail
  }
  }
} catch {
  $script:attemptResult = "FAILED"
  $script:attemptExitCode = "1"
  $errLine = 0
  try { $errLine = [int]$_.InvocationInfo.ScriptLineNumber } catch { $errLine = 0 }
  $errMsg = ConvertTo-SanitizedLine $_.Exception.Message
  $errDetail = if ($errLine -gt 0) { "$errMsg (line $errLine)" } else { $errMsg }
  $script:attemptSummary = $errDetail
  $script:attemptNextAction = "Open the shareable report and fix the reported error, then retry."
  $exitCode = 1
  try {
    try { Write-ChecksJson (Join-Path $attemptDir "checks.json") } catch { }
    $errReport = Build-ShareableReportText $modeLabel 1 $warnings.Count
    $errReport += "`r`nUnexpected Error  : $(ConvertTo-ShareableLine $errDetail)`r`n"
    if (-not [string]::IsNullOrWhiteSpace($_.ScriptStackTrace)) {
      $errReport += "Stack Trace       :`r`n"
      foreach ($stLine in ($_.ScriptStackTrace -split "`r?`n")) {
        if (-not [string]::IsNullOrWhiteSpace($stLine)) {
          $errReport += "  " + (ConvertTo-ShareableLine $stLine) + "`r`n"
        }
      }
    }
    $savedSharePath = Write-ShareableReport $errReport
    if (-not [string]::IsNullOrWhiteSpace($ReportPointerFile) -and -not [string]::IsNullOrWhiteSpace($savedSharePath)) {
      Write-TextAtomic $ReportPointerFile ($savedSharePath + "`n")
    }
    if (-not [string]::IsNullOrWhiteSpace($RobotStatusFile)) {
      $errRobot = if (-not [string]::IsNullOrWhiteSpace($robotStatusLine)) { $robotStatusLine } else { "Robot check blocked — Setup stopped unexpectedly ($errDetail)." }
      try { Write-TextAtomic $RobotStatusFile ((ConvertTo-ShareableLine $errRobot) + "`r`n") } catch { }
    }
    if ($OpenSetup -and (-not [string]::IsNullOrWhiteSpace($WizardStatusFile))) {
      $errWiz = if (-not [string]::IsNullOrWhiteSpace($wizardStatusLine)) { $wizardStatusLine } else { "Blocked — Setup stopped unexpectedly ($errDetail)." }
      try { Write-TextAtomic $WizardStatusFile ((ConvertTo-ShareableLine $errWiz) + "`r`n") } catch { }
    }
    $pendingChecksDir = Join-Path $StateDir "laptop-checks-pending"
    $utcStamp = (Get-Date).ToUniversalTime().ToString("yyyyMMddTHHmmssZ")
    $shortRunId = $attemptId.Substring([Math]::Max(0, $attemptId.Length - 8))
    Write-TextAtomic (Join-Path $pendingChecksDir ("{0}_FAIL_{1}.txt" -f $utcStamp, $shortRunId)) $errReport
    $errSyncRes = if ($isGetReadyMode) {
      [pscustomobject]@{ Status = "QUEUED"; Detail = "Queued locally (Drive upload skipped in Get Ready)." }
    } else {
      Sync-PendingLaptopChecks $HubDir $resolvedLaptopId $pendingChecksDir
    }
    if (-not [string]::IsNullOrWhiteSpace($SyncStatusFile)) {
      try { Write-TextAtomic $SyncStatusFile ("[{0}] {1}`r`n" -f $errSyncRes.Status, (ConvertTo-ShareableLine $errSyncRes.Detail)) } catch { }
    }
  } catch { }
  $script:attemptFinished = $true
  Record-AttemptPhase "failed" $script:attemptSummary
  Append-LinkedParentOutcome "wizard-failed" "FAILED" $script:attemptNextAction $script:attemptSummary ([bool]$isGetReadyMode)
  Write-Host "ERROR: $($script:attemptSummary)" -ForegroundColor Red
} finally {
  try { Write-Progress -Activity "FLUX 10413 - Start Practice" -Completed } catch { }
  if (-not $script:attemptFinished) {
    $script:attemptResult = "INTERRUPTED"
    $script:attemptExitCode = "INTERRUPTED"
    $script:attemptSummary = "Interrupted before setup finished."
    Record-AttemptPhase "interrupted" $script:attemptSummary
    Append-LinkedParentOutcome "wizard-interrupted" "INTERRUPTED" "Re-run Start Practice to verify status." $script:attemptSummary ([bool]$isGetReadyMode)
  }
}

exit $exitCode

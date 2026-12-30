<#
.SYNOPSIS
  Idempotent Windows Driver Station preflight setup for FRC Team 10413 (FLUX Robotics).
.DESCRIPTION
  Verifies WPILib JDK 17, OpenSSH, Git, NI FRC Game Tools, and Phoenix Tuner X; clones or
  fast-forward updates Flux-RoboRIO-2027 with LF line endings (core.autocrlf false); warms the
  Gradle cache; stages FluxTray.jar and the clean STABLE .fluxpkg.zip outside Google Drive;
  creates the shell:startup FluxTray shortcut without launching it; checks Google Drive code/
  has no stray auto-deploy packages; and runs FluxTray --self-test.
#>
[CmdletBinding()]
param(
  [string]$HubDir = "G:\My Drive\FLUX-10413-Hub",
  [string]$InstallDir = "C:\Flux10413",
  [string]$RepoUrl = "https://github.com/FRC-Flux-Robotics/Flux-RoboRIO-2027.git",
  [string]$RobotId = "CHASSIS_3",
  [string]$RobotHost = "172.22.11.2",
  [switch]$SkipGradleWarm
)

$ErrorActionPreference = "Stop"
$warnings = New-Object System.Collections.Generic.List[string]

function Write-Section([string]$Title) {
  Write-Host ""
  Write-Host "== $Title ==" -ForegroundColor Cyan
}

function Add-Warn([string]$Message) {
  Write-Warning $Message
  $warnings.Add($Message) | Out-Null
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

Write-Section "1. Java 17, OpenSSH & Git"
$wpilibJdkBin = "C:\Users\Public\wpilib\2026\jdk\bin"
$javawExe = "javaw.exe"
if (Test-Path (Join-Path $wpilibJdkBin "java.exe")) {
  $env:Path = "$wpilibJdkBin;$env:Path"
  $javawExe = Join-Path $wpilibJdkBin "javaw.exe"
  $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
  if ([string]::IsNullOrWhiteSpace($userPath)) {
    [Environment]::SetEnvironmentVariable("Path", $wpilibJdkBin, "User")
  } elseif ($userPath -notlike "*$wpilibJdkBin*") {
    [Environment]::SetEnvironmentVariable("Path", "$wpilibJdkBin;$userPath", "User")
    Write-Host "Added $wpilibJdkBin to User PATH." -ForegroundColor Green
  }
}

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if (-not $javaCmd) {
  throw "JDK 17 not found. Install WPILib 2026 first (expected $wpilibJdkBin)."
}
$javaVerRes = Invoke-NativeCapture "java" @("-version")
if ($javaVerRes.ExitCode -ne 0) {
  throw "java -version failed (exit $($javaVerRes.ExitCode)): $($javaVerRes.Output)"
}
$javaVerOut = $javaVerRes.Output
Write-Host "Java   : $javaVerOut"
if ($javaVerOut -notmatch '"17\.') {
  Add-Warn "Active java is not JDK 17 ($javaVerOut). Ensure WPILib 2026 JDK 17 is first on PATH."
}

$sshCmd = Get-Command ssh -ErrorAction SilentlyContinue
if (-not $sshCmd) {
  throw "OpenSSH client (ssh.exe) not found. Enable Windows Optional Feature 'OpenSSH Client'."
}
$sshVerRes = Invoke-NativeCapture "ssh" @("-V")
Write-Host "SSH    : $($sshVerRes.Output)"

$gitCmd = Get-Command git -ErrorAction SilentlyContinue
if (-not $gitCmd) {
  throw "Git not found. Install Git for Windows before continuing."
}
$gitVerRes = Invoke-NativeCapture "git" @("--version")
Write-Host "Git    : $($gitVerRes.Output)"

Write-Section "2. FRC Driver Station & Phoenix Tuner X Presence"
$dsExe = "C:\Program Files (x86)\FRC Driver Station\DriverStation.exe"
if (Test-Path $dsExe) {
  Write-Host "NI Driver Station : FOUND ($dsExe)" -ForegroundColor Green
} else {
  Add-Warn "NI FRC Driver Station not found at $dsExe — install NI FRC 2026 Game Tools and reboot."
}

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
  Write-Host "Phoenix Tuner X   : FOUND ($tunerFoundLabel)" -ForegroundColor Green
} else {
  Add-Warn "Phoenix Tuner X not detected in Appx/Program Files/Registry/Start Menu — verify Phoenix Tuner X is installed."
}

Write-Section "3. Clone/Update Flux-RoboRIO-2027 (LF) & Warm Gradle Cache"
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
$repoDir = Join-Path $InstallDir "Flux-RoboRIO-2027"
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
    Add-Warn "Local edits present in $repoDir — skipped git pull --ff-only."
  }
  $headRes = Invoke-NativeCapture "git" @("rev-parse", "--short", "HEAD")
  Write-Host "Repo HEAD         : $($headRes.Output)" -ForegroundColor Green
  if (-not $SkipGradleWarm) {
    Write-Host "Warming Gradle cache (compileJava testClasses spotlessCheck buildFluxPkg)..."
    Invoke-NativeChecked ".\gradlew.bat" @("compileJava", "testClasses", "spotlessCheck", "buildFluxPkg") "gradlew warm-up"
  } else {
    Write-Host "Skipped Gradle warm-up (-SkipGradleWarm)."
  }
} finally {
  Pop-Location
}

Write-Section "4. Stage FluxTray.jar & STABLE Package Outside Google Drive"
if (-not (Test-Path $HubDir)) {
  throw "Google Drive Hub folder not found at '$HubDir'. Verify Google Drive for desktop is mounted."
}
$srcTray = Join-Path $HubDir "FluxTray.jar"
if (-not (Test-Path $srcTray)) {
  throw "Missing $srcTray"
}
$dstTray = Join-Path $InstallDir "FluxTray.jar"
Copy-Item $srcTray $dstTray -Force

$stableCandidate = Get-ChildItem -Path $HubDir -Filter "STABLE_*_roborio-2026_fluxpkg.zip" -File -ErrorAction SilentlyContinue |
  Sort-Object LastWriteTime -Descending |
  Select-Object -First 1
$dstStable = Join-Path $InstallDir "STABLE_v2027.1.0_roborio-2026_fluxpkg.zip"
if ($stableCandidate) {
  $dstStable = Join-Path $InstallDir $stableCandidate.Name
  Copy-Item $stableCandidate.FullName $dstStable -Force
  Write-Host "Staged STABLE ZIP : $dstStable" -ForegroundColor Green
} else {
  Add-Warn "Missing STABLE_*_roborio-2026_fluxpkg.zip in Google Drive Hub ($HubDir)."
}

Invoke-NativeChecked "java" @("-jar", $dstTray, "--version") "FluxTray --version"
Invoke-NativeChecked "java" @("-jar", $dstTray, "--self-test") "FluxTray --self-test"

Write-Section "5. Create Startup Shortcut (Not Launched Yet) & Check Drive code/"
$codeDir = Join-Path $HubDir "code"
$logsDir = Join-Path $HubDir "logs"
$presetsDir = Join-Path $codeDir "configs\presets"

$startupDir = [Environment]::GetFolderPath("Startup")
$shortcutPath = Join-Path $startupDir "FluxTray 10413.lnk"
$wsh = New-Object -ComObject WScript.Shell
$shortcut = $wsh.CreateShortcut($shortcutPath)
$shortcut.TargetPath = $javawExe
$shortcut.Arguments = "-jar `"$dstTray`" --tray --code-dir `"$codeDir`" --logs-dir `"$logsDir`""
$shortcut.WorkingDirectory = $InstallDir
$shortcut.Description = "FLUX 10413 Driver Station Tray Agent"
$shortcut.Save()
Write-Host "Startup Shortcut  : $shortcutPath" -ForegroundColor Green

if (Test-Path $codeDir) {
  $strayZips = Get-ChildItem -Path $codeDir -Filter "*fluxpkg.zip" -File -ErrorAction SilentlyContinue
  if ($strayZips) {
    $names = ($strayZips | ForEach-Object { $_.Name }) -join ", "
    Add-Warn "Stray package(s) in $codeDir ($names) — remove before launching FluxTray so they do not auto-deploy during bring-up."
  } else {
    Write-Host "Drive code/ check : CLEAN (0 stray .fluxpkg.zip)" -ForegroundColor Green
  }
} else {
  Add-Warn "Missing $codeDir"
}

if (Test-Path $presetsDir) {
  $presets = Get-ChildItem -Path $presetsDir -Filter "*.csv" -File -ErrorAction SilentlyContinue
  Write-Host "Presets found     : $(($presets | ForEach-Object { $_.Name }) -join ', ')"
} else {
  Add-Warn "Missing presets folder: $presetsDir"
}

$elasticTest = Join-Path $repoDir "elastic-test.json"
Write-Section "Summary & Next Steps"
if ($warnings.Count -eq 0) {
  Write-Host "PREFLIGHT READY (0 warnings)." -ForegroundColor Green
} else {
  Write-Host "PREFLIGHT COMPLETED WITH $($warnings.Count) WARNING(S) — review above." -ForegroundColor Yellow
}
Write-Host "Next steps:"
Write-Host "  1. Open Elastic (load $elasticTest) and AdvantageScope."
Write-Host "  2. Keep FluxTray CLOSED during Phase 2.3 bring-up; launch '$shortcutPath' before Phase 4 outdoors."
Write-Host "  3. After Tuner X mapping + committing CSVs + '.\gradlew.bat deploy -x test' + '.\gradlew.bat buildFluxPkg -Pchannel=STABLE' (only copy the new STABLE ZIP to $InstallDir if exit code is 0), run:"
Write-Host "     java -jar `"$dstTray`" --bootstrap-roborio $RobotId --host $RobotHost --roborio --package `"$dstStable`""
Write-Host "     Confirm 'Seeded STABLE ... config=<sha>' matches your committed ConfigSHA256 and no 'Config Warning' line appears."

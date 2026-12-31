@echo off
chcp 65001 >nul
setlocal DisableDelayedExpansion

set "SCRIPT_DIR=%~dp0"
set "PS1=%SCRIPT_DIR%setup-ct-laptop.ps1"
set "PS_EXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PS_EXE%" set "PS_EXE=pwsh.exe"

set "WORK_DIR=%TEMP%\FluxTray-Check"
if not exist "%WORK_DIR%" mkdir "%WORK_DIR%" >nul 2>&1
set "RUN_TAG=%RANDOM%%RANDOM%"
set "FAILED_FILE=%WORK_DIR%\failed-%RUN_TAG%.txt"
set "PTR_FILE=%WORK_DIR%\report-%RUN_TAG%.txt"
set "SYNC_FILE=%WORK_DIR%\sync-%RUN_TAG%.txt"
set "ROBOT_FILE=%WORK_DIR%\robot-%RUN_TAG%.txt"
set "LAST_FAILED="
set "LAST_REPORT="
set "LAST_SYNC="
set "LAST_ROBOT="
set "EXTRA_FLAGS="
set "OPT_CHECK=0"
set "OPT_DEV=0"
set "OPT_NOLAUNCH=0"
set "OPT_SKIPROBOT=0"
set "OPT_OPENSETUP=0"
set "OPT_LAPTOP_ID="
set "BUNDLE_DIR="
set "BATCH_MODE=0"

if exist "%SCRIPT_DIR%bundles\" goto :verify_bundle
goto :check_ps1

:verify_bundle
set "VERIFY_PS1=%WORK_DIR%\verify-bundle-%RUN_TAG%.ps1"
set "BUNDLE_FILE=%WORK_DIR%\bundle-%RUN_TAG%.txt"
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
> "%VERIFY_PS1%" echo $ErrorActionPreference = 'Stop'
>> "%VERIFY_PS1%" echo $root = $args[0]
>> "%VERIFY_PS1%" echo $outFile = $args[1]
>> "%VERIFY_PS1%" echo $dirs = @(Get-ChildItem -LiteralPath $root -Directory -Filter 'v*' -ErrorAction SilentlyContinue)
>> "%VERIFY_PS1%" echo if ($dirs.Count -eq 0) { exit 0 }
>> "%VERIFY_PS1%" echo $keys = @()
>> "%VERIFY_PS1%" echo foreach ($d in $dirs) {
>> "%VERIFY_PS1%" echo   $k = '000000.000000.000000.0:' + $d.Name
>> "%VERIFY_PS1%" echo   if ($d.Name -match '^^v(\d+)\.(\d+)\.(\d+)(.*)$') { $rt = '0'; if ([string]::IsNullOrEmpty($matches[4])) { $rt = '1' }; $k = ('{0:D6}.{1:D6}.{2:D6}.{3}:' -f [int]$matches[1],[int]$matches[2],[int]$matches[3],$rt) + $d.Name }
>> "%VERIFY_PS1%" echo   $keys += $k
>> "%VERIFY_PS1%" echo }
>> "%VERIFY_PS1%" echo [Array]::Sort($keys)
>> "%VERIFY_PS1%" echo [Array]::Reverse($keys)
>> "%VERIFY_PS1%" echo $topName = $keys[0].Substring($keys[0].IndexOf(':') + 1)
>> "%VERIFY_PS1%" echo $bDir = [System.IO.Path]::Combine($root, $topName)
>> "%VERIFY_PS1%" echo foreach ($f in @(Get-ChildItem -LiteralPath $bDir -File -ErrorAction SilentlyContinue)) {
>> "%VERIFY_PS1%" echo   if ($f.Name -match '\.(part^|tmp^|gdownload^|partial^|crdownload^|download)$') { Write-Host ('Bundle syncing: ' + $f.Name); exit 3 }
>> "%VERIFY_PS1%" echo }
>> "%VERIFY_PS1%" echo $mPath = [System.IO.Path]::Combine($bDir, 'bundle-manifest.sha256')
>> "%VERIFY_PS1%" echo if (-not (Test-Path -LiteralPath $mPath -PathType Leaf)) { Write-Host ('Missing bundle-manifest.sha256 in ' + $topName); exit 3 }
>> "%VERIFY_PS1%" echo $hasSetup = $false
>> "%VERIFY_PS1%" echo $count = 0
>> "%VERIFY_PS1%" echo foreach ($raw in @(Get-Content -LiteralPath $mPath -Encoding UTF8)) {
>> "%VERIFY_PS1%" echo   $line = ''; if ($null -ne $raw) { $line = $raw.Trim() }
>> "%VERIFY_PS1%" echo   if ([string]::IsNullOrEmpty($line) -or $line.StartsWith('#')) { continue }
>> "%VERIFY_PS1%" echo   if ($line -notmatch '^^([0-9a-fA-F]{64})\s+\*?(.+)$') { Write-Host 'Malformed bundle-manifest.sha256'; exit 3 }
>> "%VERIFY_PS1%" echo   $exp = $matches[1].ToUpperInvariant()
>> "%VERIFY_PS1%" echo   $rel = $matches[2].Trim()
>> "%VERIFY_PS1%" echo   if ($rel.Contains('..') -or $rel.Contains('\') -or $rel.Contains('/') -or $rel.Contains(':')) { Write-Host ('Invalid path: ' + $rel); exit 3 }
>> "%VERIFY_PS1%" echo   $fp = [System.IO.Path]::Combine($bDir, $rel)
>> "%VERIFY_PS1%" echo   if (-not (Test-Path -LiteralPath $fp -PathType Leaf)) { Write-Host ('Missing file: ' + $rel); exit 3 }
>> "%VERIFY_PS1%" echo   $act = (Get-FileHash -LiteralPath $fp -Algorithm SHA256).Hash.ToUpperInvariant()
>> "%VERIFY_PS1%" echo   if ($act -ne $exp) { Write-Host ('Checksum mismatch: ' + $rel); exit 3 }
>> "%VERIFY_PS1%" echo   if ($rel -ieq 'setup-ct-laptop.ps1') { $hasSetup = $true }
>> "%VERIFY_PS1%" echo   $count++
>> "%VERIFY_PS1%" echo }
>> "%VERIFY_PS1%" echo if ($count -eq 0 -or (-not $hasSetup)) { Write-Host 'Bundle manifest missing setup-ct-laptop.ps1'; exit 3 }
>> "%VERIFY_PS1%" echo [System.IO.File]::WriteAllText($outFile, $bDir, (New-Object System.Text.UTF8Encoding($false)))
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%VERIFY_PS1%" "%SCRIPT_DIR%bundles" "%BUNDLE_FILE%" <nul
set "V_RC=%ERRORLEVEL%"
if exist "%VERIFY_PS1%" del /f /q "%VERIFY_PS1%" >nul 2>&1
if not "%V_RC%"=="0" goto :bundle_bad
if exist "%BUNDLE_FILE%" set /p BUNDLE_DIR=<"%BUNDLE_FILE%"
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
if defined BUNDLE_DIR set "PS1=%BUNDLE_DIR%\setup-ct-laptop.ps1"
goto :check_ps1

:bundle_bad
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
echo ====================================================================
echo  FLUX 10413 - Start Practice / Check This Laptop
echo ====================================================================
echo.
echo ERROR: Practice bundle is incomplete or mismatched.
echo Wait for Google Drive to finish syncing, then run Start Practice again.
echo No installed files were changed.
echo.
if "%~1"=="" pause
endlocal & exit /b 1

:check_ps1
if not exist "%PS1%" (
  echo ====================================================================
  echo  FLUX 10413 - Start Practice / Check This Laptop
  echo ====================================================================
  echo.
  echo ERROR: Missing setup-ct-laptop.ps1 next to this launcher.
  echo Keep check-laptop.cmd and setup-ct-laptop.ps1 in the same folder.
  echo.
  pause
  endlocal & exit /b 2
)

:parse_args
if "%~1"=="" goto :args_done
if /i "%~1"=="--check" (
  set "OPT_CHECK=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--repair" (
  set "OPT_CHECK=0"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--developer" (
  set "OPT_DEV=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--no-launch" (
  set "OPT_NOLAUNCH=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--skip-robot" (
  set "OPT_SKIPROBOT=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--open-setup" (
  set "OPT_OPENSETUP=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--laptop-id" goto :parse_laptop_id
if /i "%~1"=="--retry" goto :parse_retry
echo ERROR: Unknown option: "%~1"
echo Usage: check-laptop.cmd [--check] [--repair] [--developer] [--no-launch] [--skip-robot] [--open-setup] [--laptop-id id] [--retry id1,id2]
endlocal & exit /b 2

:parse_laptop_id
shift
if "%~1"=="" (
  echo ERROR: --laptop-id requires a short non-PII identifier such as ct-ds-01.
  endlocal & exit /b 2
)
set "OPT_LAPTOP_ID=%~1"
if "%OPT_LAPTOP_ID:~0,1%"=="-" (
  echo ERROR: --laptop-id requires a short non-PII identifier such as ct-ds-01.
  endlocal & exit /b 2
)
set "BATCH_MODE=1"
shift
goto :parse_args

:parse_retry
shift
if "%~1"=="" (
  echo ERROR: --retry requires a comma-separated list of check IDs.
  endlocal & exit /b 2
)
set "LAST_FAILED=%~1"
if "%LAST_FAILED:~0,1%"=="-" (
  echo ERROR: --retry requires a comma-separated list of check IDs.
  endlocal & exit /b 2
)
set "BATCH_MODE=1"
shift
goto :parse_args

:args_done
if "%OPT_CHECK%"=="1" set "EXTRA_FLAGS=-CheckOnly"
if "%OPT_DEV%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=-CheckOnly -IncludeSourceCheckout"
  ) else (
    set "EXTRA_FLAGS=-IncludeSourceCheckout"
  )
)
if "%OPT_NOLAUNCH%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -NoLaunch"
  ) else (
    set "EXTRA_FLAGS=-NoLaunch"
  )
)
if "%OPT_SKIPROBOT%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -SkipRobotCheck"
  ) else (
    set "EXTRA_FLAGS=-SkipRobotCheck"
  )
)
if "%OPT_OPENSETUP%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -OpenSetup"
  ) else (
    set "EXTRA_FLAGS=-OpenSetup"
  )
)
if "%BATCH_MODE%"=="1" goto :run_checks

:menu
echo.
echo ====================================================================
echo  FLUX 10413 - Start Practice / Check This Laptop
echo  (No Java or robot source checkout required)
echo ====================================================================
echo.
echo  [1] Start Practice - check/repair laptop and inspect robot (recommended)
echo  [2] Check only (make no changes)
echo  [3] Developer setup (also clone/update robot source repo)
echo  [4] Full Initialize Robot - prepare laptop, inspect robot, open guided setup
echo  [Q] Quit
echo.
set "PICK="
set /p "PICK=Choose an option [1/2/3/4/Q] (default 1): "
if not defined PICK set "PICK=1"
if /i "%PICK%"=="1" (
  set "EXTRA_FLAGS="
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="2" (
  set "EXTRA_FLAGS=-CheckOnly"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="3" (
  set "EXTRA_FLAGS=-IncludeSourceCheckout"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="4" (
  set "EXTRA_FLAGS=-OpenSetup"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="Q" goto :cleanup_ok
echo Unrecognized choice.
goto :menu

:run_checks
if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
if exist "%ROBOT_FILE%" del /f /q "%ROBOT_FILE%" >nul 2>&1

if defined OPT_LAPTOP_ID (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -BundleDir "%BUNDLE_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -BundleDir "%BUNDLE_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" <nul
  )
) else (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -BundleDir "%BUNDLE_DIR%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -BundleDir "%BUNDLE_DIR%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" <nul
  )
)
set "PS_RC=%ERRORLEVEL%"

set "LAST_FAILED="
if exist "%FAILED_FILE%" set /p LAST_FAILED=<"%FAILED_FILE%"
set "LAST_REPORT="
if exist "%PTR_FILE%" set /p LAST_REPORT=<"%PTR_FILE%"
set "LAST_SYNC="
if exist "%SYNC_FILE%" set /p LAST_SYNC=<"%SYNC_FILE%"
set "LAST_ROBOT="
if exist "%ROBOT_FILE%" set /p LAST_ROBOT=<"%ROBOT_FILE%"

if "%BATCH_MODE%"=="1" goto :cleanup_exit

echo.
echo --------------------------------------------------------------------
if defined LAST_REPORT echo Shareable report: "%LAST_REPORT%"
if defined LAST_SYNC (
  setlocal EnableDelayedExpansion
  echo Drive report sync: !LAST_SYNC!
  endlocal
)
if defined LAST_ROBOT (
  setlocal EnableDelayedExpansion
  echo Robot status     : !LAST_ROBOT!
  endlocal
)
set "POST_TRIES=0"
if defined LAST_FAILED (
  echo Failed / blocked checks: %LAST_FAILED%
  echo Fix the items listed, then choose [R] to retry only failed checks.
  echo.
  echo  [R] Retry failed checks only
  echo  [O] Open shareable report in Notepad
  echo  [A] Run full check again
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if not "%PS_RC%"=="0" (
  echo Setup stopped unexpectedly with exit code %PS_RC% - see ERROR line in the log.
  echo.
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [O/A/Q]: "
) else (
  echo Laptop required checks passed. Review robot status before enabling drive.
  echo.
  echo  [I] Open guided Initialize Robot wizard ^(no writes until confirmed^)
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [I/O/A/Q]: "
)

:post_dispatch
if /i "%POST%"=="I" (
  if "%PS_RC%"=="0" (
    if not defined LAST_FAILED (
      echo Opening guided Initialize Robot wizard...
      "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" -OnlyChecks "java,fluxtray_jar" -BundleDir "%BUNDLE_DIR%" -OpenSetup -SkipRobotCheck <nul
      set "POST_TRIES=0"
      goto :post_prompt_again
    )
  )
)
if /i "%POST%"=="R" (
  if defined LAST_FAILED goto :run_checks
  goto :menu
)
if /i "%POST%"=="O" (
  if defined LAST_REPORT (
    start "" notepad.exe "%LAST_REPORT%"
  ) else (
    echo No shareable report path was recorded.
  )
  set "POST_TRIES=0"
  goto :post_prompt_again
)
if /i "%POST%"=="A" goto :menu
if /i "%POST%"=="Q" goto :cleanup_exit
set /a "POST_TRIES+=1"
if %POST_TRIES% GEQ 3 goto :cleanup_exit
goto :post_prompt_again

:post_prompt_again
set "POST="
if defined LAST_FAILED (
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if not "%PS_RC%"=="0" (
  set /p "POST=Choose an option [O/A/Q]: "
) else (
  set /p "POST=Choose an option [I/O/A/Q]: "
)
goto :post_dispatch

:cleanup_ok
set "PS_RC=0"
:cleanup_exit
if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
if exist "%ROBOT_FILE%" del /f /q "%ROBOT_FILE%" >nul 2>&1
endlocal & exit /b %PS_RC%

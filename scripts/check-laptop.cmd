@echo off
chcp 65001 >nul <nul
setlocal DisableDelayedExpansion

set "SCRIPT_DIR=%~dp0"
set "FIRST_ARG=%~1"
set "PS1=%SCRIPT_DIR%setup-ct-laptop.ps1"

if defined FLUX_STATE_DIR (
  set "STATE_DIR=%FLUX_STATE_DIR%"
) else (
  set "STATE_DIR=%USERPROFILE%\.fluxtray"
)
if "%STATE_DIR:~-1%"=="\" set "STATE_DIR=%STATE_DIR:~0,-1%"

set "WORK_DIR=%TEMP%\FluxTray-Check"
if not exist "%WORK_DIR%" mkdir "%WORK_DIR%" >nul 2>&1
set "RUN_TAG=%RANDOM%%RANDOM%"
set "FAILED_FILE=%WORK_DIR%\failed-%RUN_TAG%.txt"
set "PTR_FILE=%WORK_DIR%\report-%RUN_TAG%.txt"
set "SYNC_FILE=%WORK_DIR%\sync-%RUN_TAG%.txt"
set "ROBOT_FILE=%WORK_DIR%\robot-%RUN_TAG%.txt"
set "WIZ_FILE=%WORK_DIR%\wizard-%RUN_TAG%.txt"
set "VERIFY_OUT=%WORK_DIR%\verify-%RUN_TAG%.txt"
set "VERIFY_PS1=%WORK_DIR%\verify-bundle-%RUN_TAG%.ps1"
set "BUNDLE_FILE=%WORK_DIR%\bundle-%RUN_TAG%.txt"
set "LAST_FAILED="
set "LAST_REPORT="
set "LAST_SYNC="
set "LAST_ROBOT="
set "LAST_WIZ="
set "EXTRA_FLAGS="
set "OPT_CHECK=0"
set "OPT_DEV=0"
set "OPT_NOLAUNCH=0"
set "OPT_SKIPROBOT=0"
set "OPT_OPENSETUP=0"
set "OPT_QUICK=0"
set "OPT_VERIFY=0"
set "OPT_LAPTOP_ID="
set "BUNDLE_DIR="
set "BATCH_MODE=0"
set "PS_RC=0"
set "ATTEMPT_ID="
set "ATTEMPT_DIR="
set "ATTEMPT_WRITABLE=0"
set "NEED_NEW_ATTEMPT=0"

call :init_attempt

set "PS_EXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PS_EXE%" call :find_pwsh
if not defined PS_EXE goto :missing_ps

if exist "%SCRIPT_DIR%bundles\" goto :verify_bundle
goto :check_ps1

:find_pwsh
where pwsh.exe >nul 2>&1 <nul
if errorlevel 1 (
  set "PS_EXE="
) else (
  set "PS_EXE=pwsh.exe"
)
goto :eof

:missing_ps
call :record_attempt "FAILED" "find-powershell" "2" "PowerShell was not found on this laptop." "Ask a mentor or admin to restore Windows PowerShell, then retry."
echo ====================================================================
echo  FLUX 10413 - Start Practice / Check This Laptop
echo ====================================================================
echo.
echo ERROR: PowerShell was not found on this laptop.
echo Laptop blocked -- Ask a mentor or admin to restore Windows PowerShell, then retry.
call :print_attempt_pointer
echo.
if "%FIRST_ARG%"=="" pause
call :cleanup_files
endlocal & exit /b 2

:verify_bundle
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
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
>> "%VERIFY_PS1%" echo   if ($rel -ieq 'setup-ct-laptop.ps1') {
>> "%VERIFY_PS1%" echo     $act = (Get-FileHash -LiteralPath $fp -Algorithm SHA256).Hash.ToUpperInvariant()
>> "%VERIFY_PS1%" echo     if ($act -ne $exp) { Write-Host ('Checksum mismatch: ' + $rel); exit 3 }
>> "%VERIFY_PS1%" echo     $hasSetup = $true
>> "%VERIFY_PS1%" echo   }
>> "%VERIFY_PS1%" echo   $count++
>> "%VERIFY_PS1%" echo }
>> "%VERIFY_PS1%" echo if ($count -eq 0 -or (-not $hasSetup)) { Write-Host 'Bundle manifest missing setup-ct-laptop.ps1'; exit 3 }
>> "%VERIFY_PS1%" echo [System.IO.File]::WriteAllText($outFile, $bDir, (New-Object System.Text.UTF8Encoding($false)))
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%VERIFY_PS1%" "%SCRIPT_DIR%bundles" "%BUNDLE_FILE%" > "%VERIFY_OUT%" 2>&1 <nul
set "V_RC=%ERRORLEVEL%"
if exist "%VERIFY_OUT%" type "%VERIFY_OUT%"
if exist "%VERIFY_PS1%" del /f /q "%VERIFY_PS1%" >nul 2>&1
if not "%V_RC%"=="0" goto :bundle_bad
if exist "%BUNDLE_FILE%" set /p BUNDLE_DIR=<"%BUNDLE_FILE%"
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
if defined BUNDLE_DIR set "PS1=%BUNDLE_DIR%\setup-ct-laptop.ps1"
if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
goto :check_ps1

:bundle_bad
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
if "%ATTEMPT_WRITABLE%"=="1" (
  if exist "%VERIFY_OUT%" type "%VERIFY_OUT%" >> "%ATTEMPT_DIR%\events.log" 2>nul
)
call :record_attempt "FAILED" "bundle-verify" "1" "Practice bundle is incomplete or mismatched." "Wait for Google Drive to finish syncing, then run Start Practice again."
echo ====================================================================
echo  FLUX 10413 - Start Practice / Check This Laptop
echo ====================================================================
echo.
echo ERROR: Practice bundle is incomplete or mismatched.
echo Laptop blocked -- Wait for Google Drive to finish syncing, then run Start Practice again.
echo No installed files were changed.
call :print_attempt_pointer
echo.
if "%FIRST_ARG%"=="" pause
set "PS_RC=1"
goto :cleanup_exit

:check_ps1
if exist "%PS1%" goto :parse_args
call :record_attempt "FAILED" "find-helper" "2" "Missing setup-ct-laptop.ps1 next to this launcher." "Keep Start-Practice.cmd and setup-ct-laptop.ps1 in the same folder, then retry."
echo ====================================================================
echo  FLUX 10413 - Start Practice / Check This Laptop
echo ====================================================================
echo.
echo ERROR: Missing setup-ct-laptop.ps1 next to this launcher.
echo Laptop blocked -- Keep Start-Practice.cmd and setup-ct-laptop.ps1 in the same folder, then retry.
call :print_attempt_pointer
echo.
if "%FIRST_ARG%"=="" pause
call :cleanup_files
endlocal & exit /b 2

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
if /i "%~1"=="--quick" (
  set "OPT_QUICK=1"
  set "OPT_VERIFY=0"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--verify" (
  set "OPT_VERIFY=1"
  set "OPT_QUICK=0"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--laptop-id" goto :parse_laptop_id
if /i "%~1"=="--retry" goto :parse_retry
call :record_attempt "FAILED" "parse-args" "2" "Unknown launcher command-line option." "Run Start Practice without extra flags or check usage."
echo ERROR: Unknown option: "%~1"
echo Usage: check-laptop.cmd [--check] [--repair] [--developer] [--no-launch] [--skip-robot] [--open-setup] [--quick] [--verify] [--laptop-id id] [--retry id1,id2]
call :print_attempt_pointer
call :cleanup_files
endlocal & exit /b 2

:parse_laptop_id
shift
if "%~1"=="" goto :bad_laptop_id
set "OPT_LAPTOP_ID=%~1"
if "%OPT_LAPTOP_ID:~0,1%"=="-" goto :bad_laptop_id
set "BATCH_MODE=1"
shift
goto :parse_args

:bad_laptop_id
call :record_attempt "FAILED" "parse-args" "2" "Missing or invalid --laptop-id value." "Pass a short non-PII identifier such as ct-ds-01."
echo ERROR: --laptop-id requires a short non-PII identifier such as ct-ds-01.
call :print_attempt_pointer
call :cleanup_files
endlocal & exit /b 2

:parse_retry
shift
if "%~1"=="" goto :bad_retry
set "LAST_FAILED=%~1"
if "%LAST_FAILED:~0,1%"=="-" goto :bad_retry
set "BATCH_MODE=1"
shift
goto :parse_args

:bad_retry
call :record_attempt "FAILED" "parse-args" "2" "Missing or invalid --retry value." "Pass a comma-separated list of check IDs."
echo ERROR: --retry requires a comma-separated list of check IDs.
call :print_attempt_pointer
call :cleanup_files
endlocal & exit /b 2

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
if "%OPT_QUICK%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -Quick"
  ) else (
    set "EXTRA_FLAGS=-Quick"
  )
)
if "%OPT_VERIFY%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -Verify"
  ) else (
    set "EXTRA_FLAGS=-Verify"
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
echo  [1] Start Practice - quick check/repair laptop and inspect robot (recommended)
echo  [2] Check only (make no changes)
echo  [3] Developer setup (also clone/update robot source repo)
echo  [4] Full Initialize Robot - prepare laptop, inspect robot, open guided setup
echo  [V] Full Verify and Repair - deep SHA-256 check of laptop and robot
echo  [Q] Quit
echo.
set "PICK="
set /p "PICK=Choose an option [1/2/3/4/V/Q] (default 1): "
if not defined PICK set "PICK=1"
if /i "%PICK%"=="1" (
  set "OPT_CHECK=0"
  set "OPT_QUICK=1"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-Quick"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="2" (
  set "OPT_CHECK=1"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-CheckOnly"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="3" (
  set "OPT_CHECK=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-IncludeSourceCheckout"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="4" (
  set "OPT_CHECK=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-OpenSetup"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="V" (
  set "OPT_CHECK=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=1"
  set "EXTRA_FLAGS=-Verify"
  set "LAST_FAILED="
  goto :run_checks
)
if /i "%PICK%"=="Q" goto :cleanup_ok
echo Unrecognized choice.
goto :menu

:run_checks
if "%NEED_NEW_ATTEMPT%"=="1" (
  call :init_attempt
  set "NEED_NEW_ATTEMPT=0"
)
if "%ATTEMPT_WRITABLE%"=="0" (
  if not "%OPT_CHECK%"=="1" (
    echo ERROR: Report not saved - cannot write local attempt record to "%STATE_DIR%\attempts".
    echo Laptop blocked -- Free disk space or fix write permissions on "%STATE_DIR%", then retry.
    echo No laptop or robot changes were made.
    set "PS_RC=1"
    if "%BATCH_MODE%"=="0" pause
    goto :cleanup_exit
  )
  echo WARNING: Report not saved - cannot write local attempt record to "%STATE_DIR%\attempts". Continuing in check-only mode.
)

if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
if exist "%ROBOT_FILE%" del /f /q "%ROBOT_FILE%" >nul 2>&1
if exist "%WIZ_FILE%" del /f /q "%WIZ_FILE%" >nul 2>&1

set "RUN_FLAGS=%EXTRA_FLAGS%"
if "%ATTEMPT_WRITABLE%"=="1" (
  2>nul >> "%ATTEMPT_DIR%\events.log" echo %DATE% %TIME% [PHASE] run-start: Starting setup helper after menu selection.
)

if defined OPT_LAPTOP_ID (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" <nul
  )
) else (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" <nul
  )
)
set "PS_RC=%ERRORLEVEL%"
set "NEED_NEW_ATTEMPT=1"

if "%ATTEMPT_WRITABLE%"=="1" (
  findstr /C:"\"result\": \"IN_PROGRESS\"" "%ATTEMPT_DIR%\attempt.json" >nul 2>&1 <nul
  if not errorlevel 1 call :finalize_stale_attempt "%PS_RC%"
)

set "LAST_FAILED="
if exist "%FAILED_FILE%" set /p LAST_FAILED=<"%FAILED_FILE%"
set "LAST_REPORT="
if exist "%PTR_FILE%" set /p LAST_REPORT=<"%PTR_FILE%"
if not defined LAST_REPORT if "%ATTEMPT_WRITABLE%"=="1" set "LAST_REPORT=%ATTEMPT_DIR%\report.txt"
set "LAST_SYNC="
if exist "%SYNC_FILE%" set /p LAST_SYNC=<"%SYNC_FILE%"
set "LAST_ROBOT="
if exist "%ROBOT_FILE%" set /p LAST_ROBOT=<"%ROBOT_FILE%"
set "LAST_WIZ="
if exist "%WIZ_FILE%" set /p LAST_WIZ=<"%WIZ_FILE%"

if "%BATCH_MODE%"=="1" (
  if not "%PS_RC%"=="0" (
    if not exist "%PTR_FILE%" call :print_attempt_pointer
  )
  goto :cleanup_exit
)

echo.
echo --------------------------------------------------------------------
echo Attempt ID         : %ATTEMPT_ID%
if defined LAST_REPORT echo Shareable report   : "%LAST_REPORT%"
if defined LAST_SYNC (
  setlocal EnableDelayedExpansion
  echo Evidence status    : !LAST_SYNC!
  endlocal
)
if defined LAST_ROBOT (
  setlocal EnableDelayedExpansion
  echo Robot status       : !LAST_ROBOT!
  endlocal
)
if defined LAST_WIZ (
  setlocal EnableDelayedExpansion
  echo Guided setup wizard: !LAST_WIZ!
  endlocal
)
set "POST_TRIES=0"
if defined LAST_FAILED (
  if /i "%LAST_FAILED%"=="setup_wizard" (
    echo Laptop checks passed
    echo Guided setup wizard was blocked -- fix the reported wizard issue and choose [R] to retry.
  ) else (
    echo Laptop blocked -- Fix failed checks: %LAST_FAILED%
  )
  echo.
  echo  [R] Retry failed checks only
  echo  [O] Open shareable report in Notepad
  echo  [A] Run full check again
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if not "%PS_RC%"=="0" (
  echo Laptop blocked -- Setup stopped unexpectedly with exit code %PS_RC%. Open the report and retry.
  echo.
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [O/A/Q]: "
) else (
  echo Laptop checks passed
  echo Review robot status. Robot setup verified is not permission to enable.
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
      if exist "%WIZ_FILE%" del /f /q "%WIZ_FILE%" >nul 2>&1
      call :run_open_setup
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

:run_open_setup
if "%ATTEMPT_WRITABLE%"=="0" (
  echo ERROR: Report not saved - cannot write local attempt record to "%STATE_DIR%\attempts".
  echo Guided setup wizard blocked -- Free disk space or fix write permissions on "%STATE_DIR%", then retry.
  set "PS_RC=1"
  goto :eof
)
set "WIZ_ATT_ID=win-wiz-%ATT_TS%-%RANDOM%%RANDOM%"
set "WIZ_ATT_DIR=%STATE_DIR%\attempts\%WIZ_ATT_ID%"
mkdir "%WIZ_ATT_DIR%" >nul 2>&1
call :record_attempt_at "%WIZ_ATT_DIR%" "%WIZ_ATT_ID%" "%ATTEMPT_ID%" "IN_PROGRESS" "wizard-start" "" "Launching guided Initialize Robot wizard." "Wait for wizard acknowledgement."
if not exist "%WIZ_ATT_DIR%\attempt.json" (
  echo ERROR: Report not saved - cannot write child wizard attempt under "%STATE_DIR%\attempts".
  echo Guided setup wizard blocked -- Free disk space or fix write permissions on "%STATE_DIR%", then retry.
  set "PS_RC=1"
  goto :eof
)
set "WIZ_FLAGS=-Quick"
if defined OPT_LAPTOP_ID (
  "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %WIZ_FLAGS% -OnlyChecks "java,fluxtray_jar,setup_wizard" -BundleDir "%BUNDLE_DIR%" -AttemptId "%WIZ_ATT_ID%" -ParentAttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -OpenSetup -SkipRobotCheck -WizardStatusFile "%WIZ_FILE%" <nul
) else (
  "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %WIZ_FLAGS% -OnlyChecks "java,fluxtray_jar,setup_wizard" -BundleDir "%BUNDLE_DIR%" -AttemptId "%WIZ_ATT_ID%" -ParentAttemptId "%ATTEMPT_ID%" -StateDir "%STATE_DIR%" -OpenSetup -SkipRobotCheck -WizardStatusFile "%WIZ_FILE%" <nul
)
set "INIT_RC=%ERRORLEVEL%"
findstr /C:"\"result\": \"IN_PROGRESS\"" "%WIZ_ATT_DIR%\attempt.json" >nul 2>&1 <nul
if not errorlevel 1 call :finalize_stale_child "%INIT_RC%"
findstr /C:"%WIZ_ATT_ID%" "%ATTEMPT_DIR%\events.log" >nul 2>&1 <nul
if errorlevel 1 call :append_parent_wizard_fallback "%INIT_RC%"
set "LAST_WIZ="
if exist "%WIZ_FILE%" set /p LAST_WIZ=<"%WIZ_FILE%"
if defined LAST_WIZ (
  setlocal EnableDelayedExpansion
  echo Guided setup wizard: !LAST_WIZ!
  endlocal
)
if "%INIT_RC%"=="0" (
  echo Opened 'FLUX 10413 - Initialize Robot' window ^(check taskbar or behind this window^).
) else (
  set "PS_RC=%INIT_RC%"
  echo Guided setup wizard failed with exit code %INIT_RC%.
)
goto :eof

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

:init_attempt
set "ATTEMPT_WRITABLE=0"
set "ATT_D=%DATE%"
set "ATT_T=%TIME%"
set "ATT_STARTED_ISO=%ATT_D% %ATT_T%"
set "ATT_STARTED_ISO=%ATT_STARTED_ISO:\=-%"
set "ATT_STARTED_ISO=%ATT_STARTED_ISO:"=%"
set "ATT_TS=%ATT_D%_%ATT_T%"
set "ATT_TS=%ATT_TS: =0%"
set "ATT_TS=%ATT_TS:/=-%"
set "ATT_TS=%ATT_TS:\=-%"
set "ATT_TS=%ATT_TS::=-%"
set "ATT_TS=%ATT_TS:.=-%"
set "ATT_TS=%ATT_TS:,=-%"
set "ATT_TS=%ATT_TS:"=%"
set "ATTEMPT_ID=win-%ATT_TS%-%RANDOM%%RANDOM%"
set "ATTEMPT_DIR=%STATE_DIR%\attempts\%ATTEMPT_ID%"
if not exist "%STATE_DIR%\attempts" mkdir "%STATE_DIR%\attempts" >nul 2>&1
mkdir "%ATTEMPT_DIR%" >nul 2>&1
call :record_attempt "IN_PROGRESS" "launcher-start" "" "Launcher started." "Wait for laptop and robot checks to finish."
if exist "%ATTEMPT_DIR%\attempt.json" if exist "%ATTEMPT_DIR%\report.txt" set "ATTEMPT_WRITABLE=1"
if "%ATTEMPT_WRITABLE%"=="1" set "LAST_REPORT=%ATTEMPT_DIR%\report.txt"
goto :eof

:record_attempt
call :record_attempt_at "%ATTEMPT_DIR%" "%ATTEMPT_ID%" "" "%~1" "%~2" "%~3" "%~4" "%~5"
goto :eof

:record_attempt_at
set "W_DIR=%~1"
set "W_ID=%~2"
set "W_PARENT=%~3"
set "W_RES=%~4"
set "W_PHASE=%~5"
set "W_RC=%~6"
set "W_SUM=%~7"
set "W_NEXT=%~8"
set "W_NOW=%DATE% %TIME%"
set "W_NOW=%W_NOW:\=-%"
set "W_NOW=%W_NOW:"=%"
if not exist "%W_DIR%\" goto :eof
2>nul > "%W_DIR%\attempt.json" echo {
2>nul >> "%W_DIR%\attempt.json" echo   "attemptId": "%W_ID%",
2>nul >> "%W_DIR%\attempt.json" echo   "parentAttemptId": "%W_PARENT%",
2>nul >> "%W_DIR%\attempt.json" echo   "kind": "LAPTOP_SETUP",
2>nul >> "%W_DIR%\attempt.json" echo   "result": "%W_RES%",
2>nul >> "%W_DIR%\attempt.json" echo   "startedAtEpochMs": 0,
2>nul >> "%W_DIR%\attempt.json" echo   "startedAtIso": "%ATT_STARTED_ISO%",
2>nul >> "%W_DIR%\attempt.json" echo   "updatedAtEpochMs": 0,
2>nul >> "%W_DIR%\attempt.json" echo   "finishedAtEpochMs": 0,
2>nul >> "%W_DIR%\attempt.json" echo   "pid": 0,
2>nul >> "%W_DIR%\attempt.json" echo   "processStartEpochMs": 0,
2>nul >> "%W_DIR%\attempt.json" echo   "intendedRobot": "CHASSIS_3",
2>nul >> "%W_DIR%\attempt.json" echo   "observedRobot": "",
2>nul >> "%W_DIR%\attempt.json" echo   "platform": "windows",
2>nul >> "%W_DIR%\attempt.json" echo   "appVersion": "check-laptop.cmd",
2>nul >> "%W_DIR%\attempt.json" echo   "targetVersion": "",
2>nul >> "%W_DIR%\attempt.json" echo   "observedVersion": "",
2>nul >> "%W_DIR%\attempt.json" echo   "lastPhase": "%W_PHASE%",
2>nul >> "%W_DIR%\attempt.json" echo   "lastVerifiedChange": "",
2>nul >> "%W_DIR%\attempt.json" echo   "nextAction": "%W_NEXT%",
2>nul >> "%W_DIR%\attempt.json" echo   "exitCode": "%W_RC%",
2>nul >> "%W_DIR%\attempt.json" echo   "summary": "%W_SUM%"
2>nul >> "%W_DIR%\attempt.json" echo }
2>nul >> "%W_DIR%\events.log" echo %W_NOW% [PHASE] %W_PHASE%: %W_SUM%
2>nul > "%W_DIR%\report.txt" echo FLUX 10413 - FluxTray Attempt Report
2>nul >> "%W_DIR%\report.txt" echo ====================================
2>nul >> "%W_DIR%\report.txt" echo Attempt ID           : %W_ID%
if not "%W_PARENT%"=="" 2>nul >> "%W_DIR%\report.txt" echo Parent Attempt ID    : %W_PARENT%
2>nul >> "%W_DIR%\report.txt" echo Operation            : LAPTOP_SETUP
2>nul >> "%W_DIR%\report.txt" echo Result               : %W_RES%
2>nul >> "%W_DIR%\report.txt" echo Phase                : %W_PHASE%
2>nul >> "%W_DIR%\report.txt" echo Started              : %ATT_STARTED_ISO%
2>nul >> "%W_DIR%\report.txt" echo Updated              : %W_NOW%
2>nul >> "%W_DIR%\report.txt" echo Intended Robot       : CHASSIS_3
2>nul >> "%W_DIR%\report.txt" echo Summary              : %W_SUM%
2>nul >> "%W_DIR%\report.txt" echo Next Action          : %W_NEXT%
2>nul >> "%W_DIR%\report.txt" echo.
2>nul >> "%W_DIR%\report.txt" echo Readable without Java or Google Drive.
goto :eof

:finalize_stale_child
set "STALE_RC=%~1"
if "%STALE_RC%"=="0" (
  call :record_attempt_at "%WIZ_ATT_DIR%" "%WIZ_ATT_ID%" "%ATTEMPT_ID%" "SUCCESS" "wizard-exit" "0" "Wizard helper exited with code 0." "Continue in FluxTray."
) else (
  call :record_attempt_at "%WIZ_ATT_DIR%" "%WIZ_ATT_ID%" "%ATTEMPT_ID%" "FAILED" "wizard-exit" "%STALE_RC%" "Wizard helper exited unexpectedly." "Open the child wizard report or retry."
)
goto :eof

:append_parent_wizard_fallback
set "FB_RC=%~1"
set "FB_NOW=%DATE% %TIME%"
if "%FB_RC%"=="0" (
  2>nul >> "%ATTEMPT_DIR%\events.log" echo %FB_NOW% [PHASE] wizard-open child=%WIZ_ATT_ID%: Helper exited 0.
  2>nul >> "%ATTEMPT_DIR%\report.txt" echo.
  2>nul >> "%ATTEMPT_DIR%\report.txt" echo Linked Wizard Open   : child=%WIZ_ATT_ID% exit=0
) else (
  2>nul >> "%ATTEMPT_DIR%\events.log" echo %FB_NOW% [PHASE] wizard-open child=%WIZ_ATT_ID%: Helper exited with code %FB_RC%.
  2>nul >> "%ATTEMPT_DIR%\report.txt" echo.
  2>nul >> "%ATTEMPT_DIR%\report.txt" echo Linked Wizard Open   : FAILED child=%WIZ_ATT_ID% exit=%FB_RC%
)
goto :eof

:finalize_stale_attempt
set "STALE_RC=%~1"
if "%STALE_RC%"=="0" (
  call :record_attempt "SUCCESS" "helper-exit" "0" "Helper completed with exit code 0." "Review robot status before enabling."
) else (
  call :record_attempt "FAILED" "helper-exit" "%STALE_RC%" "Helper exited unexpectedly." "Open the attempt report or re-run Start Practice."
)
goto :eof

:print_attempt_pointer
echo Attempt ID         : %ATTEMPT_ID%
if "%ATTEMPT_WRITABLE%"=="1" (
  echo Attempt report     : "%ATTEMPT_DIR%\report.txt"
) else (
  echo WARNING: Report not saved - could not write to "%STATE_DIR%\attempts".
)
goto :eof

:cleanup_ok
if "%NEED_NEW_ATTEMPT%"=="0" (
  if "%ATTEMPT_WRITABLE%"=="1" (
    call :record_attempt "CANCELLED" "menu-quit" "0" "Exited launcher menu before running checks." "Run Start Practice when ready."
  )
)
set "PS_RC=0"

:cleanup_exit
call :cleanup_files
endlocal & exit /b %PS_RC%

:cleanup_files
if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
if exist "%ROBOT_FILE%" del /f /q "%ROBOT_FILE%" >nul 2>&1
if exist "%WIZ_FILE%" del /f /q "%WIZ_FILE%" >nul 2>&1
if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
if exist "%VERIFY_PS1%" del /f /q "%VERIFY_PS1%" >nul 2>&1
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
goto :eof

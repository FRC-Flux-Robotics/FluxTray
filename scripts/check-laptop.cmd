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
set "LAST_FAILED="
set "LAST_REPORT="
set "LAST_SYNC="
set "EXTRA_FLAGS="
set "OPT_CHECK=0"
set "OPT_DEV=0"
set "OPT_NOLAUNCH=0"
set "OPT_LAPTOP_ID="
set "BATCH_MODE=0"

if not exist "%PS1%" (
  echo ====================================================================
  echo  FLUX 10413 - Check or Repair This Laptop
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
if /i "%~1"=="--laptop-id" goto :parse_laptop_id
if /i "%~1"=="--retry" goto :parse_retry
echo ERROR: Unknown option: "%~1"
echo Usage: check-laptop.cmd [--check] [--repair] [--developer] [--no-launch] [--laptop-id id] [--retry id1,id2]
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
if "%BATCH_MODE%"=="1" goto :run_checks

:menu
echo.
echo ====================================================================
echo  FLUX 10413 - Check or Repair This Laptop
echo  (No Java or robot source checkout required)
echo ====================================================================
echo.
echo  [1] Check and repair this laptop (stops/restarts FluxTray - recommended)
echo  [2] Check only (make no changes)
echo  [3] Developer setup (also clone/update robot source repo)
echo  [Q] Quit
echo.
set "PICK="
set /p "PICK=Choose an option [1/2/3/Q] (default 1): "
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
if /i "%PICK%"=="Q" goto :cleanup_ok
echo Unrecognized choice.
goto :menu

:run_checks
if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1

if defined OPT_LAPTOP_ID (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -LaptopId "%OPT_LAPTOP_ID%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -LaptopId "%OPT_LAPTOP_ID%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" <nul
  )
) else (
  if defined LAST_FAILED (
    echo.
    echo Retrying failed checks: %LAST_FAILED%
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" <nul
  ) else (
    "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %EXTRA_FLAGS% -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" <nul
  )
)
set "PS_RC=%ERRORLEVEL%"

set "LAST_FAILED="
if exist "%FAILED_FILE%" set /p LAST_FAILED=<"%FAILED_FILE%"
set "LAST_REPORT="
if exist "%PTR_FILE%" set /p LAST_REPORT=<"%PTR_FILE%"
set "LAST_SYNC="
if exist "%SYNC_FILE%" set /p LAST_SYNC=<"%SYNC_FILE%"

if "%BATCH_MODE%"=="1" goto :cleanup_exit

echo.
echo --------------------------------------------------------------------
if defined LAST_REPORT echo Shareable report: "%LAST_REPORT%"
if defined LAST_SYNC (
  setlocal EnableDelayedExpansion
  echo Drive report sync: !LAST_SYNC!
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
  echo All checked required items passed!
  echo.
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [O/A/Q]: "
)

:post_dispatch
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
) else (
  set /p "POST=Choose an option [O/A/Q]: "
)
goto :post_dispatch

:cleanup_ok
set "PS_RC=0"
:cleanup_exit
if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
endlocal & exit /b %PS_RC%

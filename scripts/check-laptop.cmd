@echo off
chcp 65001 >nul <nul
setlocal DisableDelayedExpansion

set "SCRIPT_DIR=%~dp0"
set "SELF_PATH=%~f0"
set "FIRST_ARG=%~1"
set "PS1=%SCRIPT_DIR%setup-ct-laptop.ps1"
set "CMD_START_TIME=%TIME%"
if defined FLUX_CMD_START_TIME set "CMD_START_TIME=%FLUX_CMD_START_TIME%"
set "CLI_INSTALL_DIR="
set "CLI_STATE_DIR="
set "CLI_HUB_DIR="
set "INSTALL_DIR="
set "STATE_DIR="
set "HUB_DIR="
set "PARENT_ATTEMPT_ID="
set "PARENT_ATTEMPT_DIR="
set "IS_DIRECT_GR=0"
set "PATHS_RESOLVED=0"
set "INHERITED_CMD_START=0"
if defined FLUX_CMD_START_TIME set "INHERITED_CMD_START=1"
if defined FLUX_GR_HANDOFF set "INHERITED_CMD_START=1"

set "WORK_DIR=%TEMP%\FluxTray-Check"
if not exist "%WORK_DIR%" mkdir "%WORK_DIR%" >nul 2>&1
set "RUN_TAG=%RANDOM%%RANDOM%"
set "FAILED_FILE=%WORK_DIR%\failed-%RUN_TAG%.txt"
set "PTR_FILE=%WORK_DIR%\report-%RUN_TAG%.txt"
set "SYNC_FILE=%WORK_DIR%\sync-%RUN_TAG%.txt"
set "ROBOT_FILE=%WORK_DIR%\robot-%RUN_TAG%.txt"
set "WIZ_FILE=%WORK_DIR%\wizard-%RUN_TAG%.txt"
set "RESULT_FILE=%WORK_DIR%\result-%RUN_TAG%.txt"
set "RESULT_JSON=%WORK_DIR%\readiness-%RUN_TAG%.json"
set "VERIFY_OUT=%WORK_DIR%\verify-%RUN_TAG%.txt"
set "VERIFY_PS1=%WORK_DIR%\verify-bundle-%RUN_TAG%.ps1"
set "BUNDLE_FILE=%WORK_DIR%\bundle-%RUN_TAG%.txt"
set "LAST_FAILED="
set "LAST_REPORT="
set "LAST_SYNC="
set "LAST_ROBOT="
set "LAST_WIZ="
set "EXTRA_FLAGS="
set "OPT_GETREADY=0"
set "OPT_INITREPAIR=0"
set "OPT_REPAIR=0"
set "OPT_CHECK=0"
set "OPT_DEV=0"
set "OPT_NOLAUNCH=0"
set "OPT_SKIPROBOT=0"
set "OPT_OPENSETUP=0"
set "OPT_QUICK=0"
set "OPT_VERIFY=0"
set "OPT_LAPTOP_ID="
set "OPT_DEADLINE="
set "BUNDLE_DIR="
set "BATCH_MODE=0"
set "STAY_INTERACTIVE=0"
set "PS_RC=0"
set "ATTEMPT_ID="
set "ATTEMPT_DIR="
set "ATTEMPT_WRITABLE=0"
set "NEED_NEW_ATTEMPT=0"

goto :parse_args

:resolve_paths
if "%PATHS_RESOLVED%"=="1" goto :eof
set "CFG_INSTALL_DIR="
set "CFG_STATE_DIR="
set "CFG_HUB_DIR="
if exist "%SCRIPT_DIR%flux-paths.env" call :load_paths_env
set "STATE_DIR=%USERPROFILE%\.fluxtray"
if defined CFG_STATE_DIR set "STATE_DIR=%CFG_STATE_DIR%"
if defined FLUX_STATE_DIR set "STATE_DIR=%FLUX_STATE_DIR%"
if defined CLI_STATE_DIR set "STATE_DIR=%CLI_STATE_DIR%"
call :strip_trailing_slash STATE_DIR "%STATE_DIR%"
set "INSTALL_DIR="
if exist "%SCRIPT_DIR%installed-manifest.sha256" if not exist "%SCRIPT_DIR%bundles\" set "INSTALL_DIR=%SCRIPT_DIR%"
if defined CFG_INSTALL_DIR set "INSTALL_DIR=%CFG_INSTALL_DIR%"
if defined FLUX_INSTALL_DIR set "INSTALL_DIR=%FLUX_INSTALL_DIR%"
if defined CLI_INSTALL_DIR set "INSTALL_DIR=%CLI_INSTALL_DIR%"
if defined INSTALL_DIR call :strip_trailing_slash INSTALL_DIR "%INSTALL_DIR%"
set "HUB_DIR="
if defined CFG_HUB_DIR set "HUB_DIR=%CFG_HUB_DIR%"
if defined FLUX_HUB_DIR set "HUB_DIR=%FLUX_HUB_DIR%"
if defined CLI_HUB_DIR set "HUB_DIR=%CLI_HUB_DIR%"
if defined HUB_DIR call :strip_trailing_slash HUB_DIR "%HUB_DIR%"
set "FLUX_STATE_DIR=%STATE_DIR%"
if defined INSTALL_DIR set "FLUX_INSTALL_DIR=%INSTALL_DIR%"
if defined HUB_DIR set "FLUX_HUB_DIR=%HUB_DIR%"
set "PATHS_RESOLVED=1"
goto :eof

:strip_trailing_slash
set "STS_VAL=%~2"
if not defined STS_VAL goto :eof
if "%STS_VAL:~-1%"=="\" if not "%STS_VAL:~3%"=="" set "%~1=%STS_VAL:~0,-1%"
goto :eof

:load_paths_env
for /f "usebackq eol=# tokens=1,* delims==" %%A in ("%SCRIPT_DIR%flux-paths.env") do (
  if /i "%%~A"=="FLUX_INSTALL_DIR" set "CFG_INSTALL_DIR=%%~B"
  if /i "%%~A"=="FLUX_STATE_DIR" set "CFG_STATE_DIR=%%~B"
  if /i "%%~A"=="FLUX_HUB_DIR" set "CFG_HUB_DIR=%%~B"
)
goto :eof

:ensure_attempt
if defined ATTEMPT_ID goto :eof
call :resolve_paths
if "%OPT_GETREADY%"=="1" goto :ensure_attempt_gr
call :init_attempt
goto :eof

:ensure_attempt_gr
call :init_attempt "win-gr"
goto :eof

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
echo  FLUX 10413 - Get Ready / Initialize-Repair
echo ====================================================================
echo.
echo ERROR: PowerShell was not found on this laptop.
echo Laptop blocked -- Ask a mentor or admin to restore Windows PowerShell, then retry.
call :print_attempt_pointer
echo.
call :pause_if_interactive
call :cleanup_files
endlocal & exit /b 2

:parse_args
if "%~1"=="" goto :args_done
if /i "%~1"=="--get-ready" (
  set "OPT_GETREADY=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--init-repair" (
  set "OPT_INITREPAIR=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--check" (
  set "OPT_CHECK=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--repair" (
  set "OPT_REPAIR=1"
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
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--verify" (
  set "OPT_VERIFY=1"
  set "BATCH_MODE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--interactive" (
  set "STAY_INTERACTIVE=1"
  shift
  goto :parse_args
)
if /i "%~1"=="--laptop-id" goto :parse_laptop_id
if /i "%~1"=="--retry" goto :parse_retry
if /i "%~1"=="--deadline-sec" goto :parse_deadline
if /i "%~1"=="--install-dir" goto :parse_install_dir
if /i "%~1"=="--state-dir" goto :parse_state_dir
if /i "%~1"=="--hub-dir" goto :parse_hub_dir
if /i "%~1"=="--parent-attempt-id" goto :parse_parent_attempt_id
call :record_attempt "FAILED" "parse-args" "2" "Unknown launcher command-line option." "Run without extra flags or check usage."
echo ERROR: Unknown option: "%~1"
echo Usage: check-laptop.cmd [--get-ready ^| --init-repair] [--check] [--repair] [--developer] [--no-launch] [--skip-robot] [--open-setup] [--quick] [--verify] [--interactive] [--deadline-sec N] [--laptop-id id] [--install-dir dir] [--state-dir dir] [--hub-dir dir] [--parent-attempt-id id] [--retry id1,id2]
call :print_attempt_pointer
call :pause_if_interactive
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

:parse_deadline
shift
if "%~1"=="" goto :bad_deadline
set "OPT_DEADLINE=%~1"
echo %OPT_DEADLINE%| findstr /r "^[0-9][0-9]*$" >nul 2>&1
if errorlevel 1 goto :bad_deadline
if "%OPT_DEADLINE%"=="0" goto :bad_deadline
set "BATCH_MODE=1"
shift
goto :parse_args

:bad_deadline
call :record_attempt "FAILED" "parse-args" "2" "Missing or invalid --deadline-sec value." "Pass a positive integer number of seconds, such as 15."
echo ERROR: --deadline-sec requires a positive integer number of seconds.
call :print_attempt_pointer
call :cleanup_files
endlocal & exit /b 2

:parse_install_dir
shift
if "%~1"=="" goto :bad_path_arg
set "CLI_INSTALL_DIR=%~1"
shift
goto :parse_args

:parse_state_dir
shift
if "%~1"=="" goto :bad_path_arg
set "CLI_STATE_DIR=%~1"
shift
goto :parse_args

:parse_hub_dir
shift
if "%~1"=="" goto :bad_path_arg
set "CLI_HUB_DIR=%~1"
shift
goto :parse_args

:parse_parent_attempt_id
shift
if "%~1"=="" goto :bad_path_arg
set "PARENT_ATTEMPT_ID=%~1"
shift
goto :parse_args

:bad_path_arg
call :record_attempt "FAILED" "parse-args" "2" "Missing required value for path or attempt-id option." "Pass a valid directory path or attempt ID after the option."
echo ERROR: Missing required value for --install-dir, --state-dir, --hub-dir, or --parent-attempt-id.
call :print_attempt_pointer
call :pause_if_interactive
call :cleanup_files
endlocal & exit /b 2

:c_gr_ir
set "CONFLICT_MSG=Cannot combine --get-ready and --init-repair."
goto :conflict_error
:c_gr_rep
set "CONFLICT_MSG=Cannot combine --get-ready and --repair."
goto :conflict_error
:c_gr_dev
set "CONFLICT_MSG=Cannot combine --get-ready and --developer."
goto :conflict_error
:c_gr_ver
set "CONFLICT_MSG=Cannot combine --get-ready and --verify."
goto :conflict_error
:c_gr_open
set "CONFLICT_MSG=Cannot combine --get-ready and --open-setup."
goto :conflict_error
:c_gr_retry
set "CONFLICT_MSG=Cannot combine --get-ready and --retry."
goto :conflict_error
:c_chk_ir
set "CONFLICT_MSG=Cannot combine --check and --init-repair."
goto :conflict_error
:c_chk_rep
set "CONFLICT_MSG=Cannot combine --check and --repair."
goto :conflict_error
:c_chk_dev
set "CONFLICT_MSG=Cannot combine --check and --developer."
goto :conflict_error
:c_chk_open
set "CONFLICT_MSG=Cannot combine --check and --open-setup."
goto :conflict_error
:c_qk_ver
set "CONFLICT_MSG=Cannot combine --quick and --verify."
goto :conflict_error

:conflict_error
call :record_attempt "FAILED" "parse-args" "2" "%CONFLICT_MSG%" "Choose either --get-ready, --check, or --init-repair without conflicting switches."
echo ERROR: Conflicting options: %CONFLICT_MSG%
call :print_attempt_pointer
call :pause_if_interactive
call :cleanup_files
endlocal & exit /b 2

:args_done
call :ensure_attempt
if not "%OPT_GETREADY%"=="1" goto :chk_conflict_check
if "%OPT_INITREPAIR%"=="1" goto :c_gr_ir
if "%OPT_REPAIR%"=="1" goto :c_gr_rep
if "%OPT_DEV%"=="1" goto :c_gr_dev
if "%OPT_VERIFY%"=="1" goto :c_gr_ver
if "%OPT_OPENSETUP%"=="1" goto :c_gr_open
if defined LAST_FAILED goto :c_gr_retry
:chk_conflict_check
if not "%OPT_CHECK%"=="1" goto :chk_conflict_quick
if "%OPT_INITREPAIR%"=="1" goto :c_chk_ir
if "%OPT_REPAIR%"=="1" goto :c_chk_rep
if "%OPT_DEV%"=="1" goto :c_chk_dev
if "%OPT_OPENSETUP%"=="1" goto :c_chk_open
:chk_conflict_quick
if "%OPT_QUICK%"=="1" if "%OPT_VERIFY%"=="1" goto :c_qk_ver

set "PS_EXE=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%PS_EXE%" call :find_pwsh
if not defined PS_EXE goto :missing_ps

if "%BATCH_MODE%"=="0" goto :menu

if "%OPT_GETREADY%"=="1" (
  set "OPT_CHECK=1"
  set "EXTRA_FLAGS=-GetReady"
) else if "%OPT_INITREPAIR%"=="1" (
  set "OPT_CHECK=0"
  set "EXTRA_FLAGS=-InitRepair"
) else if "%OPT_CHECK%"=="1" (
  set "EXTRA_FLAGS=-CheckOnly"
) else if "%OPT_REPAIR%"=="1" (
  set "OPT_CHECK=0"
  set "OPT_INITREPAIR=1"
  set "EXTRA_FLAGS=-InitRepair"
)
if "%OPT_DEV%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -IncludeSourceCheckout"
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
  if not "%OPT_GETREADY%"=="1" (
    if defined EXTRA_FLAGS (
      set "EXTRA_FLAGS=%EXTRA_FLAGS% -Quick"
    ) else (
      set "EXTRA_FLAGS=-Quick"
    )
  )
)
if "%OPT_VERIFY%"=="1" (
  if defined EXTRA_FLAGS (
    set "EXTRA_FLAGS=%EXTRA_FLAGS% -Verify"
  ) else (
    set "EXTRA_FLAGS=-Verify"
  )
)
if "%OPT_GETREADY%"=="1" (
  if "%INHERITED_CMD_START%"=="0" set "IS_DIRECT_GR=1"
  goto :prepare_get_ready
)
goto :prepare_kit_or_local

:menu
set "PARENT_ATTEMPT_ID="
set "PARENT_ATTEMPT_DIR="
echo.
echo ====================================================================
echo  FLUX 10413 - Prepare for Practice
echo  (No Java or robot source checkout required)
echo ====================================================================
echo.
echo  [1] Get Ready - check this laptop and robot for practice (default, no changes)
echo  [2] Initialize/Repair - set up a new laptop/robot or fix a problem
echo  [A] Advanced - check only, developer setup, or full verify
echo  [Q] Quit
echo.
set "PICK="
set /p "PICK=Choose an option [1/2/A/Q] (default 1): "
if not defined PICK set "PICK=1"
if /i "%PICK%"=="1" (
  set "OPT_GETREADY=1"
  set "OPT_INITREPAIR=0"
  set "OPT_REPAIR=0"
  set "OPT_CHECK=1"
  set "OPT_DEV=0"
  set "OPT_OPENSETUP=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-GetReady"
  set "LAST_FAILED="
  set "CMD_START_TIME=%TIME%"
  set "FLUX_CMD_START_TIME="
  set "FLUX_GR_HANDOFF="
  set "FLUX_LAUNCH_EPOCH_MS="
  set "IS_DIRECT_GR=0"
  goto :prepare_get_ready
)
if /i "%PICK%"=="2" (
  set "OPT_GETREADY=0"
  set "OPT_INITREPAIR=1"
  set "OPT_REPAIR=1"
  set "OPT_CHECK=0"
  set "OPT_DEV=0"
  set "OPT_OPENSETUP=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-InitRepair"
  set "LAST_FAILED="
  goto :prepare_kit_or_local
)
if /i "%PICK%"=="A" goto :advanced_menu
if /i "%PICK%"=="Q" goto :cleanup_ok
echo Unrecognized choice.
goto :menu

:advanced_menu
echo.
echo ====================================================================
echo  FLUX 10413 - Advanced Options
echo ====================================================================
echo.
echo  [1] Check only (make no changes)
echo  [2] Developer setup (also clone/update robot source repo)
echo  [4] Full Initialize Robot - prepare laptop, inspect robot, open guided setup
echo  [V] Full Verify and Repair - deep SHA-256 check of laptop and robot
echo  [B] Back to main menu
echo  [Q] Quit
echo.
set "APICK="
set /p "APICK=Choose an option [1/2/4/V/B/Q] (default B): "
if not defined APICK set "APICK=B"
if /i "%APICK%"=="1" (
  set "OPT_GETREADY=0"
  set "OPT_INITREPAIR=0"
  set "OPT_REPAIR=0"
  set "OPT_CHECK=1"
  set "OPT_DEV=0"
  set "OPT_OPENSETUP=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-CheckOnly"
  set "LAST_FAILED="
  goto :prepare_kit_or_local
)
if /i "%APICK%"=="2" (
  set "OPT_GETREADY=0"
  set "OPT_INITREPAIR=1"
  set "OPT_REPAIR=0"
  set "OPT_CHECK=0"
  set "OPT_DEV=1"
  set "OPT_OPENSETUP=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-IncludeSourceCheckout"
  set "LAST_FAILED="
  goto :prepare_kit_or_local
)
if /i "%APICK%"=="4" (
  set "OPT_GETREADY=0"
  set "OPT_INITREPAIR=1"
  set "OPT_REPAIR=0"
  set "OPT_CHECK=0"
  set "OPT_DEV=0"
  set "OPT_OPENSETUP=1"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=0"
  set "EXTRA_FLAGS=-InitRepair -OpenSetup"
  set "LAST_FAILED="
  goto :prepare_kit_or_local
)
if /i "%APICK%"=="V" (
  set "OPT_GETREADY=0"
  set "OPT_INITREPAIR=1"
  set "OPT_REPAIR=1"
  set "OPT_CHECK=0"
  set "OPT_DEV=0"
  set "OPT_OPENSETUP=0"
  set "OPT_QUICK=0"
  set "OPT_VERIFY=1"
  set "EXTRA_FLAGS=-InitRepair -Verify"
  set "LAST_FAILED="
  goto :prepare_kit_or_local
)
if /i "%APICK%"=="B" goto :menu
if /i "%APICK%"=="Q" goto :cleanup_ok
echo Unrecognized choice.
goto :advanced_menu

:prepare_get_ready
rem Get Ready stays strictly local and never inspects Drive bundles\.
call :resolve_paths
set "BUNDLE_DIR="
set "PS1=%SCRIPT_DIR%setup-ct-laptop.ps1"
if not exist "%PS1%" (
  if defined INSTALL_DIR (
    set "LOCAL_GR_DIR=%INSTALL_DIR%"
  ) else (
    set "LOCAL_GR_DIR=C:\Flux10413"
  )
  goto :handoff_local_get_ready
)
if exist "%SCRIPT_DIR%installed-manifest.sha256" goto :verify_local_manifest
if exist "%SCRIPT_DIR%bundle-manifest.sha256" goto :verify_flat_bundle_manifest
goto :check_ps1

:handoff_local_get_ready
if "%NEED_NEW_ATTEMPT%"=="1" (
  call :init_attempt "win-gr"
  set "NEED_NEW_ATTEMPT=0"
)
if defined LOCAL_GR_DIR call :strip_trailing_slash LOCAL_GR_DIR "%LOCAL_GR_DIR%"
set "LOCAL_GR_CMD=%LOCAL_GR_DIR%\check-laptop.cmd"
if /i "%LOCAL_GR_CMD%"=="%SELF_PATH%" goto :check_ps1
if not exist "%LOCAL_GR_CMD%" goto :get_ready_not_installed
findstr /C:"--get-ready" "%LOCAL_GR_CMD%" >nul 2>&1 <nul
if errorlevel 1 goto :get_ready_upgrade_needed
findstr /C:"--interactive" "%LOCAL_GR_CMD%" >nul 2>&1 <nul
if errorlevel 1 goto :get_ready_upgrade_needed
if not exist "%LOCAL_GR_DIR%\installed-manifest.sha256" goto :get_ready_upgrade_needed
set "FLUX_INSTALL_DIR=%LOCAL_GR_DIR%"
set "FLUX_STATE_DIR=%STATE_DIR%"
if defined HUB_DIR set "FLUX_HUB_DIR=%HUB_DIR%"
set "FLUX_CMD_START_TIME=%CMD_START_TIME%"
set "FLUX_GR_HANDOFF=1"
set "HANDOFF_ARGS=--get-ready"
if "%BATCH_MODE%"=="0" set "HANDOFF_ARGS=%HANDOFF_ARGS% --interactive"
if "%BATCH_MODE%"=="1" if "%STAY_INTERACTIVE%"=="1" set "HANDOFF_ARGS=%HANDOFF_ARGS% --interactive"
if "%OPT_NOLAUNCH%"=="1" set "HANDOFF_ARGS=%HANDOFF_ARGS% --no-launch"
if "%OPT_SKIPROBOT%"=="1" set "HANDOFF_ARGS=%HANDOFF_ARGS% --skip-robot"
if defined OPT_DEADLINE set "HANDOFF_ARGS=%HANDOFF_ARGS% --deadline-sec %OPT_DEADLINE%"
if defined OPT_LAPTOP_ID set "HANDOFF_ARGS=%HANDOFF_ARGS% --laptop-id %OPT_LAPTOP_ID%"
if defined PARENT_ATTEMPT_ID set "HANDOFF_ARGS=%HANDOFF_ARGS% --parent-attempt-id %PARENT_ATTEMPT_ID%"
echo Handing off Get Ready to local install: "%LOCAL_GR_CMD%"
call "%LOCAL_GR_CMD%" %HANDOFF_ARGS%
set "PS_RC=%ERRORLEVEL%"
set "NEED_NEW_ATTEMPT=1"
if "%PS_RC%"=="0" (
  call :record_attempt "SUCCESS" "handoff-local" "0" "Local Get Ready launcher finished with exit 0." "Review the local Get Ready report."
) else (
  call :record_attempt "FAILED" "handoff-local" "%PS_RC%" "Local Get Ready launcher exited with code %PS_RC%." "Review the local Get Ready report."
)
goto :cleanup_exit

:get_ready_upgrade_needed
if "%NEED_NEW_ATTEMPT%"=="1" (
  call :init_attempt "win-gr"
  set "NEED_NEW_ATTEMPT=0"
)
call :record_attempt "FAILED" "older-install" "1" "Local install is an older version without verified Get Ready support." "Run [2] Initialize/Repair from a verified practice kit to update first."
echo ====================================================================
echo  FLUX 10413 - Update Local Install Before Get Ready
echo ====================================================================
echo.
echo Local install at "%LOCAL_GR_DIR%" is an older version without verified Get Ready support.
echo Laptop blocked -- Run [2] Initialize/Repair from a verified practice kit to update it first.
echo No installed files were changed.
call :print_attempt_pointer
echo.
call :pause_if_interactive
set "PS_RC=1"
set "NEED_NEW_ATTEMPT=1"
goto :cleanup_exit

:get_ready_not_installed
if "%NEED_NEW_ATTEMPT%"=="1" (
  call :init_attempt "win-gr"
  set "NEED_NEW_ATTEMPT=0"
)
call :record_attempt "FAILED" "not-installed" "1" "Local Get Ready install not found." "Run [2] Initialize/Repair from a verified practice kit first."
echo ====================================================================
echo  FLUX 10413 - Get Ready Not Installed Yet
echo ====================================================================
echo.
echo Local Get Ready is not installed at "%LOCAL_GR_DIR%\check-laptop.cmd".
echo Laptop blocked -- Run [2] Initialize/Repair first to install and verify tools.
echo No installed files were changed.
call :print_attempt_pointer
echo.
call :pause_if_interactive
set "PS_RC=1"
goto :cleanup_exit

:prepare_kit_or_local
set "BUNDLE_DIR="
set "PS1=%SCRIPT_DIR%setup-ct-laptop.ps1"
if exist "%SCRIPT_DIR%bundles\" goto :verify_bundle
if exist "%SCRIPT_DIR%bundle-manifest.sha256" goto :verify_flat_bundle_manifest
if exist "%SCRIPT_DIR%installed-manifest.sha256" goto :verify_local_manifest
goto :check_ps1

:verify_local_manifest
call :verify_single_manifest "%SCRIPT_DIR%installed-manifest.sha256" "%SCRIPT_DIR:~0,-1%" "installed-manifest.sha256"
if not "%V_RC%"=="0" goto :manifest_bad
goto :check_ps1

:verify_flat_bundle_manifest
call :verify_single_manifest "%SCRIPT_DIR%bundle-manifest.sha256" "%SCRIPT_DIR:~0,-1%" "bundle-manifest.sha256"
if not "%V_RC%"=="0" goto :bundle_bad
set "BUNDLE_DIR=%SCRIPT_DIR:~0,-1%"
goto :check_ps1

:verify_single_manifest
set "M_FILE=%~1"
set "M_DIR=%~2"
set "M_LABEL=%~3"
if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
> "%VERIFY_PS1%" echo $ErrorActionPreference = 'Stop'
>> "%VERIFY_PS1%" echo $mPath = $args[0]
>> "%VERIFY_PS1%" echo $bDir = $args[1]
>> "%VERIFY_PS1%" echo if (-not (Test-Path -LiteralPath $mPath -PathType Leaf)) { Write-Host ('Missing manifest: ' + $mPath); exit 3 }
>> "%VERIFY_PS1%" echo $hasSetup = $false
>> "%VERIFY_PS1%" echo $count = 0
>> "%VERIFY_PS1%" echo foreach ($raw in @(Get-Content -LiteralPath $mPath -Encoding UTF8)) {
>> "%VERIFY_PS1%" echo   $line = ''; if ($null -ne $raw) { $line = $raw.Trim() }
>> "%VERIFY_PS1%" echo   if ([string]::IsNullOrEmpty($line) -or $line.StartsWith('#')) { continue }
>> "%VERIFY_PS1%" echo   if ($line -notmatch '^^([0-9a-fA-F]{64})\s+\*?(.+)$') { Write-Host 'Malformed manifest line'; exit 3 }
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
>> "%VERIFY_PS1%" echo if ($count -eq 0 -or (-not $hasSetup)) { Write-Host 'Manifest missing setup-ct-laptop.ps1'; exit 3 }
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%VERIFY_PS1%" "%M_FILE%" "%M_DIR%" > "%VERIFY_OUT%" 2>&1 <nul
set "V_RC=%ERRORLEVEL%"
if exist "%VERIFY_OUT%" type "%VERIFY_OUT%"
if exist "%VERIFY_PS1%" del /f /q "%VERIFY_PS1%" >nul 2>&1
if "%V_RC%"=="0" if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
goto :eof

:manifest_bad
if "%ATTEMPT_WRITABLE%"=="1" (
  if exist "%VERIFY_OUT%" type "%VERIFY_OUT%" >> "%ATTEMPT_DIR%\events.log" 2>nul
)
call :record_attempt "FAILED" "manifest-verify" "1" "Installed local tools failed manifest verification." "Run Initialize/Repair from a verified practice kit. No installed files were changed."
echo ====================================================================
echo  FLUX 10413 - Get Ready Blocked
echo ====================================================================
echo.
echo ERROR: Installed local tools are missing or mismatched against installed-manifest.sha256.
echo Laptop blocked -- Run Initialize/Repair from a verified practice kit.
echo No installed files were changed.
call :print_attempt_pointer
echo.
call :pause_if_interactive
set "PS_RC=1"
goto :cleanup_exit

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
call :record_attempt "FAILED" "bundle-verify" "1" "Practice bundle is incomplete or mismatched." "Wait for Google Drive to finish syncing, then run Initialize/Repair again."
echo ====================================================================
echo  FLUX 10413 - Bundle Verification Blocked
echo ====================================================================
echo.
echo ERROR: Practice bundle is incomplete or mismatched.
echo Laptop blocked -- Wait for Google Drive to finish syncing, then run Initialize/Repair again.
echo No installed files were changed.
call :print_attempt_pointer
echo.
call :pause_if_interactive
set "PS_RC=1"
goto :cleanup_exit

:check_ps1
if exist "%PS1%" goto :run_checks
call :record_attempt "FAILED" "find-helper" "2" "Missing setup-ct-laptop.ps1 next to this launcher." "Run Initialize/Repair from a verified practice kit, or keep check-laptop.cmd and setup-ct-laptop.ps1 together."
echo ====================================================================
echo  FLUX 10413 - Missing Setup Helper
echo ====================================================================
echo.
echo ERROR: Missing setup-ct-laptop.ps1 next to this launcher.
echo Laptop blocked -- Run Initialize/Repair from a verified practice kit, or keep check-laptop.cmd and setup-ct-laptop.ps1 together.
call :print_attempt_pointer
echo.
call :pause_if_interactive
call :cleanup_files
endlocal & exit /b 2

:run_checks
if "%NEED_NEW_ATTEMPT%"=="1" (
  if "%OPT_GETREADY%"=="1" (
    call :init_attempt "win-gr"
  ) else (
    call :init_attempt
  )
  set "NEED_NEW_ATTEMPT=0"
)
if "%OPT_GETREADY%"=="1" (
  set "OPT_CHECK=1"
  set "LAST_FAILED="
  set "RUN_FLAGS=-GetReady"
  if "%OPT_NOLAUNCH%"=="1" set "RUN_FLAGS=-GetReady -NoLaunch"
  if "%OPT_SKIPROBOT%"=="1" set "RUN_FLAGS=-GetReady -SkipRobotCheck"
  if "%OPT_NOLAUNCH%"=="1" if "%OPT_SKIPROBOT%"=="1" set "RUN_FLAGS=-GetReady -NoLaunch -SkipRobotCheck"
) else (
  set "RUN_FLAGS=%EXTRA_FLAGS%"
)
if "%OPT_GETREADY%"=="1" if "%IS_DIRECT_GR%"=="1" set "RUN_FLAGS=%RUN_FLAGS% -LaunchedDirectly"
if defined OPT_DEADLINE (
  if defined RUN_FLAGS (
    set "RUN_FLAGS=%RUN_FLAGS% -DeadlineSec %OPT_DEADLINE%"
  ) else (
    set "RUN_FLAGS=-DeadlineSec %OPT_DEADLINE%"
  )
)

if "%ATTEMPT_WRITABLE%"=="0" (
  if not "%OPT_CHECK%"=="1" (
    echo ERROR: Report not saved - cannot write local attempt record to "%STATE_DIR%\attempts".
    echo Laptop blocked -- Free disk space or fix write permissions on "%STATE_DIR%", then retry.
    echo No laptop or robot changes were made.
    set "PS_RC=1"
    call :pause_if_interactive
    goto :cleanup_exit
  )
  echo WARNING: Report not saved - cannot write local attempt record to "%STATE_DIR%\attempts". Continuing in check-only mode.
)

if exist "%FAILED_FILE%" del /f /q "%FAILED_FILE%" >nul 2>&1
if exist "%PTR_FILE%" del /f /q "%PTR_FILE%" >nul 2>&1
if exist "%SYNC_FILE%" del /f /q "%SYNC_FILE%" >nul 2>&1
if exist "%ROBOT_FILE%" del /f /q "%ROBOT_FILE%" >nul 2>&1
if exist "%WIZ_FILE%" del /f /q "%WIZ_FILE%" >nul 2>&1
if exist "%RESULT_FILE%" del /f /q "%RESULT_FILE%" >nul 2>&1
if exist "%RESULT_JSON%" del /f /q "%RESULT_JSON%" >nul 2>&1

if "%ATTEMPT_WRITABLE%"=="1" (
  2>nul >> "%ATTEMPT_DIR%\events.log" echo %DATE% %TIME% [PHASE] run-start: Starting setup helper after menu selection.
)

set "PASS_CMD_START="
if "%OPT_GETREADY%"=="1" set "PASS_CMD_START=%CMD_START_TIME%"
if defined OPT_LAPTOP_ID if defined LAST_FAILED goto :run_ps_lid_retry
if defined OPT_LAPTOP_ID goto :run_ps_lid
if defined LAST_FAILED goto :run_ps_retry
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -ParentAttemptId "%PARENT_ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -CmdStartTime "%PASS_CMD_START%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" -ReadinessSummaryFile "%RESULT_FILE%" -ResultFile "%RESULT_JSON%" <nul
goto :run_ps_done

:run_ps_retry
echo.
echo Retrying failed checks: %LAST_FAILED%
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -ParentAttemptId "%PARENT_ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -CmdStartTime "%PASS_CMD_START%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" -ReadinessSummaryFile "%RESULT_FILE%" -ResultFile "%RESULT_JSON%" <nul
goto :run_ps_done

:run_ps_lid
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -ParentAttemptId "%PARENT_ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -CmdStartTime "%PASS_CMD_START%" -LaptopId "%OPT_LAPTOP_ID%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" -ReadinessSummaryFile "%RESULT_FILE%" -ResultFile "%RESULT_JSON%" <nul
goto :run_ps_done

:run_ps_lid_retry
echo.
echo Retrying failed checks: %LAST_FAILED%
"%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %RUN_FLAGS% -BundleDir "%BUNDLE_DIR%" -AttemptId "%ATTEMPT_ID%" -ParentAttemptId "%PARENT_ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -CmdStartTime "%PASS_CMD_START%" -LaptopId "%OPT_LAPTOP_ID%" -OnlyChecks "%LAST_FAILED%" -FailedChecksFile "%FAILED_FILE%" -ReportPointerFile "%PTR_FILE%" -SyncStatusFile "%SYNC_FILE%" -RobotStatusFile "%ROBOT_FILE%" -WizardStatusFile "%WIZ_FILE%" -ReadinessSummaryFile "%RESULT_FILE%" -ResultFile "%RESULT_JSON%" <nul

:run_ps_done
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

if "%BATCH_MODE%"=="1" if not "%STAY_INTERACTIVE%"=="1" (
  if not "%PS_RC%"=="0" (
    if not exist "%PTR_FILE%" call :print_attempt_pointer
  )
  goto :cleanup_exit
)

echo.
echo --------------------------------------------------------------------
echo Attempt ID         : %ATTEMPT_ID%
if exist "%RESULT_FILE%" type "%RESULT_FILE%"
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
if "%OPT_GETREADY%"=="1" (
  if "%PS_RC%"=="0" (
    echo Get Ready passed -- Start pre-drive checks ^(never permission to enable^).
  ) else (
    echo Get Ready did not pass -- No files or robot settings were changed.
  )
  echo.
  echo  [R] Retry Get Ready ^(no changes^)
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu ^(choose Initialize/Repair there if needed^)
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [R/O/A/Q]: "
  goto :post_dispatch
)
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
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if not "%PS_RC%"=="0" (
  echo Laptop blocked -- Setup stopped with exit code %PS_RC%. Open the report and retry.
  echo.
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  set /p "POST=Choose an option [O/A/Q]: "
) else (
  echo Laptop checks passed ^(laptop only; review the listed robot status^)
  if "%OPT_INITREPAIR%"=="1" (
    echo Next action: Run Get Ready before starting pre-drive checks.
  )
  echo Review robot status. Robot setup verified is not permission to enable.
  echo.
  if "%OPT_INITREPAIR%"=="1" echo  [G] Run Get Ready now ^(check only^)
  echo  [I] Open guided Initialize Robot wizard ^(no writes until confirmed^)
  echo  [O] Open shareable report in Notepad
  echo  [A] Back to menu
  echo  [Q] Quit
  set "POST="
  if "%OPT_INITREPAIR%"=="1" (
    set /p "POST=Choose an option [G/I/O/A/Q]: "
  ) else (
    set /p "POST=Choose an option [I/O/A/Q]: "
  )
)

:post_dispatch
if /i "%POST%"=="G" (
  if "%OPT_INITREPAIR%"=="1" if "%PS_RC%"=="0" goto :post_run_get_ready
)
if /i "%POST%"=="I" (
  if not "%OPT_GETREADY%"=="1" if "%PS_RC%"=="0" if not defined LAST_FAILED (
    echo Opening guided Initialize Robot wizard...
    if exist "%WIZ_FILE%" del /f /q "%WIZ_FILE%" >nul 2>&1
    call :run_open_setup
    set "POST_TRIES=0"
    goto :post_prompt_again
  )
)
if /i "%POST%"=="R" (
  if "%OPT_GETREADY%"=="1" (
    set "LAST_FAILED="
    set "CMD_START_TIME=%TIME%"
    set "FLUX_CMD_START_TIME="
    set "FLUX_GR_HANDOFF="
    set "FLUX_LAUNCH_EPOCH_MS="
    set "IS_DIRECT_GR=0"
    goto :run_checks
  )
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

:post_run_get_ready
set "PARENT_ATTEMPT_ID=%ATTEMPT_ID%"
set "PARENT_ATTEMPT_DIR=%ATTEMPT_DIR%"
set "OPT_GETREADY=1"
set "OPT_INITREPAIR=0"
set "OPT_REPAIR=0"
set "OPT_CHECK=1"
set "EXTRA_FLAGS=-GetReady"
set "LAST_FAILED="
set "NEED_NEW_ATTEMPT=0"
set "CMD_START_TIME=%TIME%"
set "FLUX_CMD_START_TIME="
set "FLUX_GR_HANDOFF="
set "FLUX_LAUNCH_EPOCH_MS="
set "IS_DIRECT_GR=0"
call :init_attempt "win-gr"
if "%ATTEMPT_WRITABLE%"=="1" if defined PARENT_ATTEMPT_DIR if exist "%PARENT_ATTEMPT_DIR%\" (
  2>nul >> "%PARENT_ATTEMPT_DIR%\events.log" echo %DATE% %TIME% [PHASE] post-repair-get-ready child=%ATTEMPT_ID%: Starting Get Ready after Initialize/Repair.
  2>nul >> "%PARENT_ATTEMPT_DIR%\report.txt" echo.
  2>nul >> "%PARENT_ATTEMPT_DIR%\report.txt" echo Linked Get Ready     : child=%ATTEMPT_ID%
)
goto :prepare_get_ready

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
  "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %WIZ_FLAGS% -OnlyChecks "java,fluxtray_jar,setup_wizard" -BundleDir "%BUNDLE_DIR%" -AttemptId "%WIZ_ATT_ID%" -ParentAttemptId "%ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -LaptopId "%OPT_LAPTOP_ID%" -OpenSetup -SkipRobotCheck -WizardStatusFile "%WIZ_FILE%" <nul
) else (
  "%PS_EXE%" -InputFormat None -NoProfile -ExecutionPolicy Bypass -File "%PS1%" %WIZ_FLAGS% -OnlyChecks "java,fluxtray_jar,setup_wizard" -BundleDir "%BUNDLE_DIR%" -AttemptId "%WIZ_ATT_ID%" -ParentAttemptId "%ATTEMPT_ID%" -InstallDir "%INSTALL_DIR%" -StateDir "%STATE_DIR%" -HubDir "%HUB_DIR%" -OpenSetup -SkipRobotCheck -WizardStatusFile "%WIZ_FILE%" <nul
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
if "%OPT_GETREADY%"=="1" (
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if defined LAST_FAILED (
  set /p "POST=Choose an option [R/O/A/Q]: "
) else if not "%PS_RC%"=="0" (
  set /p "POST=Choose an option [O/A/Q]: "
) else (
  if "%OPT_INITREPAIR%"=="1" (
    set /p "POST=Choose an option [G/I/O/A/Q]: "
  ) else (
    set /p "POST=Choose an option [I/O/A/Q]: "
  )
)
goto :post_dispatch

:init_attempt
set "ATT_PREFIX=%~1"
if "%ATT_PREFIX%"=="" set "ATT_PREFIX=win"
call :resolve_paths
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
set "ATTEMPT_ID=%ATT_PREFIX%-%ATT_TS%-%RANDOM%%RANDOM%"
set "ATTEMPT_DIR=%STATE_DIR%\attempts\%ATTEMPT_ID%"
if not exist "%STATE_DIR%\attempts" mkdir "%STATE_DIR%\attempts" >nul 2>&1
mkdir "%ATTEMPT_DIR%" >nul 2>&1
call :record_attempt_at "%ATTEMPT_DIR%" "%ATTEMPT_ID%" "%PARENT_ATTEMPT_ID%" "IN_PROGRESS" "launcher-start" "" "Launcher started." "Wait for laptop and robot checks to finish."
if exist "%ATTEMPT_DIR%\attempt.json" if exist "%ATTEMPT_DIR%\report.txt" set "ATTEMPT_WRITABLE=1"
if "%ATTEMPT_WRITABLE%"=="1" set "LAST_REPORT=%ATTEMPT_DIR%\report.txt"
goto :eof

:record_attempt
call :ensure_attempt
call :record_attempt_at "%ATTEMPT_DIR%" "%ATTEMPT_ID%" "%PARENT_ATTEMPT_ID%" "%~1" "%~2" "%~3" "%~4" "%~5"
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
rem Never treat exit 0 without a finalized attempt record as success.
if "%STALE_RC%"=="0" (
  call :record_attempt_at "%WIZ_ATT_DIR%" "%WIZ_ATT_ID%" "%ATTEMPT_ID%" "FAILED" "wizard-exit" "1" "Not verified - wizard helper exited 0 without recording a final result." "Open the child wizard report or retry."
  set "INIT_RC=1"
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
rem Never treat exit 0 without a finalized attempt record as readiness.
if "%STALE_RC%"=="0" (
  call :record_attempt "FAILED" "helper-exit" "1" "Not verified - helper exited 0 without recording a final result." "Open the attempt report or retry."
  set "PS_RC=1"
) else (
  call :record_attempt "FAILED" "helper-exit" "%STALE_RC%" "Helper exited unexpectedly." "Open the attempt report or retry."
)
goto :eof

:pause_if_interactive
if "%BATCH_MODE%"=="0" (
  pause
) else if "%STAY_INTERACTIVE%"=="1" (
  pause
)
goto :eof

:print_attempt_pointer
call :ensure_attempt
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
    call :record_attempt "CANCELLED" "menu-quit" "0" "Exited launcher menu before running checks." "Run Get Ready when ready."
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
if exist "%RESULT_FILE%" del /f /q "%RESULT_FILE%" >nul 2>&1
if exist "%RESULT_JSON%" del /f /q "%RESULT_JSON%" >nul 2>&1
if exist "%VERIFY_OUT%" del /f /q "%VERIFY_OUT%" >nul 2>&1
if exist "%VERIFY_PS1%" del /f /q "%VERIFY_PS1%" >nul 2>&1
if exist "%BUNDLE_FILE%" del /f /q "%BUNDLE_FILE%" >nul 2>&1
goto :eof

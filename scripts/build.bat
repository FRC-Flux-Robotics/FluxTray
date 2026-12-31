@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0\.."
set "ROOT_DIR=%CD%"

set "JDK_BIN="
where javac >nul 2>nul
if %ERRORLEVEL% equ 0 (
    set "JAVAC_CMD=javac"
    set "JAVA_CMD=java"
    set "JAR_CMD=jar"
) else (
    for %%Y in (2027 2026 2025) do (
        if exist "C:\Users\Public\wpilib\%%Y\jdk\bin\javac.exe" (
            set "JDK_BIN=C:\Users\Public\wpilib\%%Y\jdk\bin"
            goto :found_jdk
        )
    )
    echo [ERROR] Could not find JDK 17+ in PATH or C:\Users\Public\wpilib\202*\jdk\bin
    exit /b 1
)

:found_jdk
if defined JDK_BIN (
    set "JAVAC_CMD=%JDK_BIN%\javac.exe"
    set "JAVA_CMD=%JDK_BIN%\java.exe"
    set "JAR_CMD=%JDK_BIN%\jar.exe"
)

if not exist "libs" mkdir "libs"
if exist "build\classes\main" rmdir /s /q "build\classes\main"
if exist "build\classes\test" rmdir /s /q "build\classes\test"
mkdir "build\classes\main"
mkdir "build\classes\test"
if not exist "build\libs" mkdir "build\libs"
if not exist "dist" mkdir "dist"

if exist "..\FluxFig\dist\fluxfig.jar" copy /y "..\FluxFig\dist\fluxfig.jar" "libs\fluxfig-1.0.0.jar" >nul

echo [1/3] Compiling FluxTray (Java 17+ compatible bytecode)...
rem Forward slashes avoid backslash escape sequences inside quoted javac @argfile entries.
if exist "build\sources.txt" del /f /q "build\sources.txt"
for /r "src\main\java" %%F in (*.java) do (
    set "SRC_PATH=%%~fF"
    set "SRC_PATH=!SRC_PATH:\=/!"
    >> "build\sources.txt" echo "!SRC_PATH!"
)
"%JAVAC_CMD%" --release 17 -encoding UTF-8 -Xlint:all,-serial -Werror -cp "libs\fluxfig-1.0.0.jar" -d "build\classes\main" @"build\sources.txt"
if errorlevel 1 exit /b 1

if exist "build\test-sources.txt" del /f /q "build\test-sources.txt"
for /r "src\test\java" %%F in (*.java) do (
    set "SRC_PATH=%%~fF"
    set "SRC_PATH=!SRC_PATH:\=/!"
    >> "build\test-sources.txt" echo "!SRC_PATH!"
)
"%JAVAC_CMD%" --release 17 -encoding UTF-8 -Xlint:all,-serial -Werror -cp "build\classes\main;libs\fluxfig-1.0.0.jar" -d "build\classes\test" @"build\test-sources.txt"
if errorlevel 1 exit /b 1

echo [2/3] Running FluxTray unit, MockRobotServer ^& SystemCore Watch Metric tests...
"%JAVA_CMD%" -ea -Djava.awt.headless=true -cp "build\classes\main;build\classes\test;src\test\resources;libs\fluxfig-1.0.0.jar" frc.flux.tray.FluxTrayTest
if errorlevel 1 exit /b 1

echo [3/3] Packaging executable build\libs\FluxTray.jar ^& dist\FluxTray.jar...
pushd "build\classes\main"
"%JAR_CMD%" xf "%ROOT_DIR%\libs\fluxfig-1.0.0.jar" frc
if errorlevel 1 (
    popd
    exit /b 1
)
popd

set "RESOLVED_VERSION=%FLUXTRAY_VERSION%"
if not defined RESOLVED_VERSION (
    for /f "delims=" %%V in ('git describe --tags --abbrev=0 2^>nul') do set "RESOLVED_VERSION=%%V"
)
if defined RESOLVED_VERSION (
    if /i "!RESOLVED_VERSION:~0,1!"=="v" set "RESOLVED_VERSION=!RESOLVED_VERSION:~1!"
)
if not defined RESOLVED_VERSION set "RESOLVED_VERSION=2027.1.0"

(
    echo Manifest-Version: 1.0
    echo Main-Class: frc.flux.tray.FluxTrayMain
    echo Implementation-Title: FluxTray
    echo Implementation-Version: !RESOLVED_VERSION!
) > "build\MANIFEST.MF"

"%JAR_CMD%" --create --date=1980-01-01T00:00:02Z --file "build\libs\FluxTray.jar" --manifest "build\MANIFEST.MF" -C "build\classes\main" .
if errorlevel 1 exit /b 1
copy /y "build\libs\FluxTray.jar" "dist\FluxTray.jar" >nul
"%JAVA_CMD%" -Djava.awt.headless=true -jar "dist\FluxTray.jar" --self-test
if errorlevel 1 exit /b 1

echo Done! Executable JAR: %ROOT_DIR%\dist\FluxTray.jar (version=!RESOLVED_VERSION!)

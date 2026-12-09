@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

set "SETNAME=%~1"
if /I "%SETNAME%"=="adaptive" set "SETNAME=custom"
if /I "%SETNAME%"=="custom" goto apply
if /I "%SETNAME%"=="google" goto apply

:menu
echo.
echo  1. Custom green icon  (default, safe to ship)
echo  2. Google Task Manager icon  (local personal use only, do not ship)
echo.
set /p "CHOICE=Select [1/2]: "
if "%CHOICE%"=="2" (set "SETNAME=google") else (set "SETNAME=custom")

:apply
if /I not "%SETNAME%"=="custom" if /I not "%SETNAME%"=="google" (
    echo Unknown set: %SETNAME%
    echo Usage: apply-icon.bat [custom^|adaptive^|google]
    echo   adaptive is an alias of custom
    pause
    exit /b 2
)

if not exist "%SETNAME%\res" (
    echo Missing icon set: %SETNAME%\res
    pause
    exit /b 1
)

if not exist "%SETNAME%\res\drawable\ic_stat_taskmanager.xml" (
    echo Missing notification small icon: %SETNAME%\res\drawable\ic_stat_taskmanager.xml
    pause
    exit /b 1
)

echo Applying %SETNAME% icon set (launcher + notification)...
xcopy /E /I /Y "%SETNAME%\res\*" "..\..\app\src\main\res\" >nul
if errorlevel 1 (
    echo Failed to copy icon resources.
    pause
    exit /b 1
)

echo Done. Now rebuild the app, for example:
echo   gradlew.bat :app:assembleDebug
echo.
echo If the launcher still shows the old icon, clear the launcher cache or reboot.
pause

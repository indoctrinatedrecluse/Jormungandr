@echo off
setlocal
set "PID=%~1"
set "TARGET_DIR=%~2"
set "STAGING_DIR=%~3"
set "RELAUNCH_CMD=%~4"

if "%PID%"=="" set "PID=0"
echo %PID%| findstr /R "^[0-9][0-9]*$" >nul || set "PID=0"

title Jormungandr Auto-Updater
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0jormungandr-updater.ps1" -PidToWait %PID% -TargetDir "%TARGET_DIR%" -StagingDir "%STAGING_DIR%" -RelaunchCmd "%RELAUNCH_CMD%"
endlocal

@echo off
set "VBS_OLD=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\NEXORA_Siri_AutoStart.vbs"
set "VBS_FILE=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\NEXORA_Mipu_AutoStart.vbs"
if exist "%VBS_OLD%" del /f /q "%VBS_OLD%"
if exist "%VBS_FILE%" del /f /q "%VBS_FILE%"
schtasks /Delete /TN "NEXORA_Mipu_24x7" /F >nul 2>&1
call "%~dp0stop_siri_background.bat"
echo [OK] Da go tu dong khoi dong Mipu cung Windows.
pause

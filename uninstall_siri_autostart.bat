@echo off
set "VBS_FILE=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\NEXORA_Siri_AutoStart.vbs"
if exist "%VBS_FILE%" del /f /q "%VBS_FILE%"
call "%~dp0stop_siri_background.bat"
echo [OK] Da go tu dong khoi dong Mipu cung Windows.
pause

@echo off
set "STARTUP_DIR=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup"
set "OLD_VBS=%STARTUP_DIR%\NEXORA_Siri_AutoStart.vbs"
set "VBS_FILE=%STARTUP_DIR%\NEXORA_Mipu_AutoStart.vbs"
set "APP_DIR=%~dp0"

if exist "%OLD_VBS%" del /f /q "%OLD_VBS%"

copy /y "%APP_DIR%launch_mipu_silent.vbs" "%VBS_FILE%" >nul
(
echo Set WshShell = CreateObject^("WScript.Shell"^)
echo WshShell.CurrentDirectory = "%APP_DIR%"
echo WshShell.Run """%APP_DIR%.venv\Scripts\pythonw.exe"" ""%APP_DIR%siri_desktop_daemon.py""", 0, False
) > "%VBS_FILE%"

powershell -NoProfile -Command "$a=New-ScheduledTaskAction -Execute 'wscript.exe' -Argument '\"%APP_DIR%launch_mipu_silent.vbs\"' -WorkingDirectory '%APP_DIR%'; $t=New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME; $s=New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable -ExecutionTimeLimit (New-TimeSpan -Seconds 0) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1); Register-ScheduledTask -TaskName 'NEXORA_Mipu_24x7' -Action $a -Trigger $t -Settings $s -Force | Out-Null; Start-ScheduledTask -TaskName 'NEXORA_Mipu_24x7'" >nul 2>&1

echo ==============================================================
echo [OK] DA BAT TU DONG KHOI DONG MIPU CUNG WINDOWS (DOC LAP 24/7)!
echo Tu gio moi khi ban bat may tinh len (ke ca TAT SERVER & TAT TRINH DUYET),
echo Mipu se tu dong chay ngam doc lap va nghe lenh "Hey Mipu" / "Mipu".
echo ==============================================================
echo File khoi dong: %VBS_FILE%
echo Task Scheduler: NEXORA_Mipu_24x7
echo.
pause

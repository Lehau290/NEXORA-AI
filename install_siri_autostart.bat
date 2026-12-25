@echo off
set "STARTUP_DIR=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup"
set "OLD_VBS=%STARTUP_DIR%\NEXORA_Siri_AutoStart.vbs"
set "VBS_FILE=%STARTUP_DIR%\NEXORA_Mipu_AutoStart.vbs"
set "APP_DIR=%~dp0"

if exist "%OLD_VBS%" del /f /q "%OLD_VBS%"

(
echo Set WshShell = CreateObject^("WScript.Shell"^)
echo WshShell.CurrentDirectory = "%APP_DIR%"
echo WshShell.Run """%APP_DIR%.venv\Scripts\pythonw.exe"" ""%APP_DIR%siri_desktop_daemon.py""", 0, False
) > "%VBS_FILE%"

echo ==============================================================
echo [OK] DA BAT TU DONG KHOI DONG MIPU CUNG WINDOWS!
echo Tu gio moi khi ban bat may tinh len (ke ca TAT SERVER & TAT TRINH DUYET),
echo Mipu se tu dong chay ngam doc lap va nghe lenh "Hey Mipu" / "Mipu".
echo ==============================================================
echo File khoi dong: %VBS_FILE%
echo.
call "%~dp0start_siri_background.bat"
pause

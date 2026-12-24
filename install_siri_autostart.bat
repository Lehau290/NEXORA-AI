@echo off
set "STARTUP_DIR=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup"
set "VBS_FILE=%STARTUP_DIR%\NEXORA_Siri_AutoStart.vbs"
set "APP_DIR=%~dp0"

(
echo Set WshShell = CreateObject^("WScript.Shell"^)
echo WshShell.CurrentDirectory = "%APP_DIR%"
echo WshShell.Run """%APP_DIR%.venv\Scripts\pythonw.exe"" ""%APP_DIR%siri_desktop_daemon.py""", 0, False
) > "%VBS_FILE%"

echo ==============================================================
echo [OK] DA BAT TU DONG KHOI DONG MIPU CUNG WINDOWS!
echo Tu gio moi khi ban bat may tinh len (ke ca chua mo trinh duyet),
echo Mipu se tu dong chay ngam va nghe lenh "Hey Mipu" / "Mipu".
echo ==============================================================
echo File khoi dong: %VBS_FILE%
echo.
call "%~dp0start_siri_background.bat"
pause

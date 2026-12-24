@echo off
cd /d "%~dp0"
if exist ".venv\Scripts\pythonw.exe" (
    start "" ".venv\Scripts\pythonw.exe" "%~dp0siri_desktop_daemon.py"
) else (
    start "" pythonw "%~dp0siri_desktop_daemon.py"
)
echo [OK] NEXORA Mipu dang chay ngam 24/7! Ban co the dong cua so nay va tat trinh duyet.
echo Chi can noi "Hey Mipu" hoac "Mipu" bat cu luc nao!
timeout /t 4 >nul

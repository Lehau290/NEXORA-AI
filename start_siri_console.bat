@echo off
title NEXORA Siri - Che Do Chay Ngam (Console Log)
cd /d "%~dp0"
if exist ".venv\Scripts\python.exe" (
    ".venv\Scripts\python.exe" siri_desktop_daemon.py
) else (
    python siri_desktop_daemon.py
)
pause

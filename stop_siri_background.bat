@echo off
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.Name -like 'python*' -and $_.CommandLine -like '*siri_desktop_daemon.py*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }"
echo [OK] Da tat tro ly Mipu chay ngam.
timeout /t 2 >nul

@echo off
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "stop-all.ps1" %*
pause

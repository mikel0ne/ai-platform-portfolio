@echo off
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "status.ps1" %*
pause

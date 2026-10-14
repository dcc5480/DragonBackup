@echo off
rem Runs dragonbackup-test.ps1 (next to this file) without changing PowerShell's settings.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dragonbackup-test.ps1" %*
pause

@echo off
setlocal
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\bootstrap-gradle.ps1"
if errorlevel 1 exit /b %ERRORLEVEL%
call "%USERPROFILE%\.gradle\watch-talkie\gradle-8.11.1\bin\gradle.bat" %*
exit /b %ERRORLEVEL%

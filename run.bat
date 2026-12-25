@echo off
setlocal
cd /d "%~dp0"
python "%~dp0app\server.py" --open-incognito --replace %*
if errorlevel 1 (
  echo.
  echo Startup failed. Check Python 3 and files in runtime\sdcpp\ and models\.
  pause
)

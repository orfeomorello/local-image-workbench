@echo off
setlocal
cd /d "%~dp0"
python "%~dp0app\server.py"
if errorlevel 1 (
  echo.
  echo Avvio fallito. Verificare Python 3 e i file in runtime\sdcpp\ e models\.
  pause
)

@echo off
setlocal
cd /d "%~dp0"
python setup.py %*
if errorlevel 1 (
  echo.
  echo Setup non riuscito. Verificare la connessione e lo spazio su disco.
  pause
)

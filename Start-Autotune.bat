@echo off
cd /d "%~dp0"
if exist "runtime\bin\javaw.exe" (
  start "" "runtime\bin\javaw.exe" -jar AutotuneMic.jar
  exit /b 0
)
where javaw >nul 2>nul
if errorlevel 1 (
  echo Der Ordner "runtime" fehlt und Java wurde nicht gefunden.
  echo Bitte das ZIP komplett entpacken (nicht direkt aus dem ZIP starten^).
  pause
  exit /b 1
)
start "" javaw -jar AutotuneMic.jar

@echo off
setlocal
call "%~dp0start-local.cmd" --group %*
if errorlevel 1 (
  if "%~1"=="" pause
  exit /b 1
)
exit /b 0

@echo off
setlocal
title Qingyu - local chat
python -B -X utf8 "%~dp0lab\demo.py" %*
if errorlevel 1 (
  echo Check Java, Python, Chrome, MySQL 8.0 and the executable JAR. See README.
  if "%~1"=="" pause
  exit /b 1
)
exit /b 0

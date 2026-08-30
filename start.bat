@echo off
title WebShell
cd /d "%~dp0"

rem ---- Prefer bundled JDK21 (system Java may be older than 21) ----
set "JDK21=%~dp0..\.tools\jdk-21.0.12.1+1\bin\java.exe"
if exist "%JDK21%" (
  set "JAVA=%JDK21%"
) else (
  set "JAVA=java"
)

echo ============================================
echo   WebShell   http://localhost:8080
echo   Login:     admin / admin123
echo   Data dir:  %~dp0data
echo   Press Ctrl+C to stop
echo ============================================

"%JAVA%" -jar target\webshell.jar --server.port=8080
pause

@echo off
chcp 65001 >nul
cd /d "%~dp0"
call config.bat

for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":%PORT% " ^| findstr LISTENING') do (
  taskkill /f /pid %%a >nul 2>&1
  echo 已停止进程 %%a
)
echo 考勤系统已停止。
timeout /t 3 /nobreak >nul

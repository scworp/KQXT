@echo off
chcp 65001 >nul
cd /d "%~dp0"
call config.bat
if not exist logs mkdir logs

for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":%PORT% " ^| findstr LISTENING') do (
  echo [错误] 端口 %PORT% 已被进程 %%a 占用，请先运行 stop.bat
  pause
  exit /b 1
)

echo 正在启动考勤系统...
start "" /min cmd /c "java %JAVA_OPTS% -jar attendance.jar --server.port=%PORT% > logs\app.log 2>&1"

echo 启动命令已发出，等待服务就绪（约10秒）...
timeout /t 10 /nobreak >nul
echo.
echo 访问地址: http://localhost:%PORT%
echo 日志文件: %~dp0logs\app.log
echo 停止服务: 运行 stop.bat
pause

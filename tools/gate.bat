@echo off
setlocal
cd /d "%~dp0.."
python "%~dp0gate.py" %*
exit /b %ERRORLEVEL%

# 考勤系统启动脚本（SQLite轻量部署，无需MySQL/Redis）
# 用法: .\start.ps1

Write-Host "=== 考勤系统启动（SQLite轻量版）===" -ForegroundColor Cyan

# 1. 初始化数据库（首次运行）
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dbFile = Join-Path $root 'att.db'
if (-not (Test-Path $dbFile)) {
    Write-Host "[1/2] 初始化SQLite数据库..." -ForegroundColor Yellow
    # 使用后端启动时自动建表，或手动用sqlite3执行
    # 这里通过后端自动初始化
} else {
    Write-Host "[1/2] 数据库已存在，跳过初始化" -ForegroundColor Green
}

# 2. 启动后端
Write-Host "[2/2] 启动后端 (8082)..." -ForegroundColor Yellow
Start-Process -FilePath "java" -WorkingDirectory $root -ArgumentList "-jar", (Join-Path $root 'att-backend/target/att-backend-1.0.0.jar') -WindowStyle Hidden
Write-Host "  后端已启动" -ForegroundColor Green

Write-Host ""
Write-Host "=== 启动完成 ===" -ForegroundColor Cyan
Write-Host "  前端: http://localhost:81"
Write-Host "  后端: http://localhost:8082"
Write-Host ""

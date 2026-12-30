param(
  [string]$BackupFile = '',
  [string]$DbPath = '',
  [string]$BackupDir = ''
)
# 考勤系统 · 数据库恢复脚本（Windows 部署包通用）
# 用法：
#   powershell -ExecutionPolicy Bypass -File restore.ps1
#   powershell -ExecutionPolicy Bypass -File restore.ps1 -BackupFile D:\attendance\backup\att-20261217-020000.db
# 重要：执行前请先停止考勤服务（stop.bat / scripts\stop.ps1 / docker compose stop），
#       脚本会检测数据库文件是否仍被占用，占用时直接中止，避免恢复到一半。
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path

function Write-Step([string]$msg) { Write-Host ">>> $msg" -ForegroundColor Cyan }
function Write-Ok([string]$msg) { Write-Host "    [OK] $msg" -ForegroundColor Green }
function Write-Warn2([string]$msg) { Write-Host "    [WARN] $msg" -ForegroundColor Yellow }
function Write-Err2([string]$msg) { Write-Host "    [ERR] $msg" -ForegroundColor Red }

# 读取部署目录 .env（若存在；不覆盖进程里已有的同名环境变量）
$envFile = Join-Path $root '.env'
if (Test-Path -LiteralPath $envFile) {
  $text = [Text.Encoding]::UTF8.GetString([IO.File]::ReadAllBytes($envFile))
  foreach ($line in ($text -split "`r?`n")) {
    $l = $line.Trim()
    if ($l -eq '' -or $l.StartsWith('#') -or -not $l.Contains('=')) { continue }
    $i = $l.IndexOf('=')
    $k = $l.Substring(0, $i).Trim()
    $v = $l.Substring($i + 1).Trim()
    if ($v.Length -ge 2 -and $v.StartsWith('"') -and $v.EndsWith('"')) { $v = $v.Substring(1, $v.Length - 2) }
    if ($k -and -not (Test-Path -LiteralPath ("Env:" + $k))) { Set-Item -Path ("Env:" + $k) -Value $v }
  }
}

if (-not $DbPath) { $DbPath = $env:ATT_DB }
if (-not $DbPath) { $DbPath = Join-Path $root 'att.db' }
if (-not $BackupDir) { $BackupDir = $env:ATT_BACKUP_DIR }
if (-not $BackupDir) { $BackupDir = Join-Path (Split-Path -Parent $DbPath) 'backup' }

if (-not $BackupFile) {
  $latest = Get-ChildItem -LiteralPath $BackupDir -Filter 'att-*.db' -File -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
  if (-not $latest) {
    Write-Err2 "备份目录中没有可用备份：$BackupDir（可用 -BackupFile 指定文件）"
    exit 1
  }
  $BackupFile = $latest.FullName
}
if (-not (Test-Path -LiteralPath $BackupFile)) { Write-Err2 "备份文件不存在：$BackupFile"; exit 1 }
$BackupFile = (Resolve-Path -LiteralPath $BackupFile).Path
$size = (Get-Item -LiteralPath $BackupFile).Length
if ($size -le 0) { Write-Err2 "备份文件为空：$BackupFile"; exit 1 }

Write-Step "恢复数据库"
Write-Host ("    备份文件：{0}（{1:N2} MB）" -f $BackupFile, ($size / 1MB))
Write-Host ("    目标数据库：{0}" -f $DbPath)

# 1) 若同目录有备份清单，核对 SHA-256 与完整性标记（清单缺失则仅提示，不阻断手工恢复）
$manifest = Join-Path (Split-Path -Parent $BackupFile) 'backup-manifest.txt'
if (Test-Path -LiteralPath $manifest) {
  $name = Split-Path -Leaf $BackupFile
  $line = Get-Content -LiteralPath $manifest -Encoding UTF8 -ErrorAction SilentlyContinue |
    Where-Object { $_.Contains($name) } | Select-Object -Last 1
  if ($line) {
    if ($line -notmatch 'integrity=ok') { Write-Warn2 "备份清单未标记 integrity=ok，请确认该备份来源" }
    if ($line -match 'sha256=([0-9a-fA-F]{64})') {
      $expect = $Matches[1].ToLowerInvariant()
      $actual = (Get-FileHash -LiteralPath $BackupFile -Algorithm SHA256).Hash.ToLowerInvariant()
      if ($actual -ne $expect) {
        Write-Err2 "备份文件 SHA-256 与备份清单不一致，文件可能损坏，已中止恢复"
        exit 1
      }
      Write-Ok "SHA-256 与备份清单一致"
    }
  } else {
    Write-Warn2 "备份清单中没有该文件的记录，跳过校验和核对"
  }
} else {
  Write-Warn2 "未找到 backup-manifest.txt，跳过校验和核对（仅建议恢复本系统生成的备份）"
}

# 2) 目标库若被占用（服务仍在运行）直接中止
if (Test-Path -LiteralPath $DbPath) {
  $fs = $null
  try {
    $fs = [IO.File]::Open($DbPath, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
  } catch {
    Write-Err2 "数据库文件正被占用：$DbPath"
    Write-Err2 "请先停止考勤服务（stop.bat / scripts\stop.ps1 / docker compose stop）后再执行恢复"
    exit 1
  } finally {
    if ($fs) { $fs.Close() }
  }
}

# 3) 保留当前库为安全副本（含 -wal/-shm），再覆盖
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$safety = Join-Path $BackupDir ("pre-restore-" + $stamp)
New-Item -ItemType Directory -Path $safety -Force | Out-Null
if (Test-Path -LiteralPath $DbPath) {
  Copy-Item -LiteralPath $DbPath -Destination $safety -Force
  foreach ($s in @('-wal', '-shm')) {
    $f = $DbPath + $s
    if (Test-Path -LiteralPath $f) { Copy-Item -LiteralPath $f -Destination $safety -Force }
  }
  Write-Ok ("已保留恢复前数据库副本：{0}" -f $safety)
}
foreach ($s in @('-wal', '-shm')) {
  $f = $DbPath + $s
  if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force }
}
$dbDir = Split-Path -Parent $DbPath
if ($dbDir -and -not (Test-Path -LiteralPath $dbDir)) { New-Item -ItemType Directory -Path $dbDir -Force | Out-Null }
Copy-Item -LiteralPath $BackupFile -Destination $DbPath -Force
# 同时清理恢复目标旧日志文件，避免旧 WAL 被套用到已恢复的库上
foreach ($s in @('-wal', '-shm')) {
  $f = $DbPath + $s
  if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force }
}
Write-Ok "数据库已恢复为新文件"

Write-Step "下一步"
Write-Host "  1) 重新启动考勤服务（start.bat / scripts\start.ps1 / docker compose up -d）"
Write-Host "  2) 打开页面或运行 health.ps1 核验；若需回退，将 $safety 中的 att.db（连同 -wal/-shm）复制回原位置"
exit 0

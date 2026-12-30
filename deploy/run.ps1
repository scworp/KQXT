# 考勤系统后台运行脚本（供任务计划/开机自启调用）
# 密钥不写在本脚本中：
#   - 未设置 ATT_TOKEN_SECRET 时，程序首次启动自动生成并持久化到 .\.att-token-secret
#   - 如需显式指定，请在同目录 .env 中配置，本脚本会自动载入
$ErrorActionPreference = 'Stop'
$deploy = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $deploy

$env:ATT_DB = Join-Path $deploy 'att.db'
$env:ATT_LOG_LEVEL = 'info'

# 从 .env 载入可选的密钥配置（文件不存在则跳过，交由程序自动生成）
$envFile = Join-Path $deploy '.env'
if (Test-Path $envFile) {
    Get-Content $envFile -Encoding UTF8 | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
            $idx = $line.IndexOf('=')
            $k = $line.Substring(0, $idx).Trim()
            $v = $line.Substring($idx + 1).Trim()
            if ($k) { [Environment]::SetEnvironmentVariable($k, $v, 'Process') }
        }
    }
}

$java = 'java'

# 堆内存上调到 1G：导入大 Excel / 导出长区间更稳（仍建议单文件 < 20MB）
& $java -Xms128m -Xmx1024m -jar "$deploy\attendance.jar" --server.port=8082 *>> "$deploy\logs\app.log"

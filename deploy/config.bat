@echo off
rem ====== 考勤系统部署配置（修改后重启生效）======
rem
rem 【安全说明】密钥不再硬编码在本文件中。
rem   ATT_TOKEN_SECRET 留空 → 程序首次启动自动生成随机密钥并持久化到
rem                    本目录 .att-token-secret（勿提交/外发该文件）
rem   设备密钥留空     → webhook 仅允许本机调用；/iclock 仅信任内网段与反代真机 IP
rem
rem 需要显式指定密钥时，在本目录新建 .env（已被 .gitignore 忽略）：
rem   ATT_TOKEN_SECRET=<32位以上随机串>
rem   ATT_WEBHOOK_SECRET=<随机串>
rem   ATT_ICLOCK_SECRET=<随机串>
rem 并把下面这段的注释打开：
rem if exist "%~dp0.env" for /f "usebackq tokens=1,* delims==" %%a in ("%~dp0.env") do set "%%a=%%b"

rem 服务端口
set PORT=8082
rem 数据库文件（相对本部署目录，也可改为绝对路径）
set ATT_DB=%~dp0att.db
rem 日志级别：info / debug
set ATT_LOG_LEVEL=info
rem 中控设备在其他网段时追加信任IP前缀（逗号分隔），如 set ATT_ICLOCK_ALLOW_PREFIXES=172.12.
set ATT_ICLOCK_ALLOW_PREFIXES=
rem JVM内存（导入较大 Excel 或查询长区间时建议 -Xmx1024m）
set JAVA_OPTS=-Xms128m -Xmx1024m

轻量考勤系统 · 飞牛OS（fnOS）安装说明
========================================

【方式一：SSH 命令行一键安装（推荐）】
1. 把本压缩包上传到飞牛OS的共享文件夹，例如 /vol1/1000/downloads
2. 打开飞牛OS的「终端」或使用 SSH 登录
3. 执行：
     cd /vol1/1000/downloads
     tar -xzf attendance-fnos.tar.gz
     cd attendance-fnos
     sudo sh install.sh
4. 首次会自动拉取 Java 运行环境，稍等片刻
5. 浏览器访问：http://飞牛OS的IP:8082
   默认账号：admin
   首次登录默认密码：admin123（manager=manager123，viewer=viewer123，由 schema.sql 初始化，登录后请立即修改）

【方式二：Docker Compose 图形界面】
1. 解开压缩包，得到 attendance.jar 与 docker-compose.yml
2. 打开飞牛OS「Docker」→「Compose」→「新建项目」
3. 项目目录选择存放两个文件的文件夹（需先创建 data 子目录）
4. 将 docker-compose.yml 内容粘贴进去，创建并启动
5. 访问 http://飞牛OS的IP:8082
   注意：图形界面方式不会自动写入 .env 密钥；程序首次启动仅在 data/ 下
   自动生成 .att-token-secret（登录 Token 签名）并持久化（重启不失效）。
   为保证设备推送安全，建议先在 .env 中手工配置 ATT_WEBHOOK_SECRET 与
   ATT_ICLOCK_SECRET；否则 webhook 仅接受本机调用、/iclock 仅回退内网段信任。

【注意事项】
1. 需要先在飞牛OS应用中心安装 Docker。
   若首次拉取运行环境较慢，可在 Docker 设置中配置镜像加速器后重试。
2. 端口冲突：编辑 .env 中 PORT=8082 改为其他端口后重新启动。
3. 数据位置：安装目录下 data/att.db，备份复制该文件即可
   （若存在 att.db-wal、att.db-shm 请一并复制）。
   系统每日 02:00 自动备份到 data/backup（启动时也备份一次），保留最近 14 份，
   每份备份都会做完整性校验并写入 data/backup/backup-manifest.txt（大小/SHA-256）。
   恢复：停止容器（docker compose stop attendance）后执行
     sudo sh restore.sh                     # 取最新备份
     sudo sh restore.sh data/backup/att-20261217-020000.db
   脚本会核对清单 SHA-256、停止服务、把当前库另存到 data/backup/pre-restore-<时间>/、
   覆盖 data/att.db、重启并等待就绪。
   可选异地副本：在 .env 设置 ATT_BACKUP_REPLICA_DIR（容器内可见路径）可另存一份，
   保留 ATT_BACKUP_REPLICA_KEEP（默认 7）份。
4. 从 Windows 迁移数据：停止服务后，把原来的 att.db 覆盖到 data/ 目录再启动。
5. 修改端口/密钥：编辑 .env 后执行 docker compose up -d 使其生效。
   密钥缺失时执行 sudo sh install.sh 会自动补齐。
6. 卸载：sudo sh uninstall.sh（数据库保留在 data 目录，不会误删）。

【安全须知】
  .env 与 data/.att-token-secret 含敏感密钥，请勿提交仓库、勿随包外发。
  install.sh 会在首次运行时为以下三项分别生成独立随机密钥并写入 .env：
    ATT_TOKEN_SECRET（登录Token签名）
    ATT_WEBHOOK_SECRET（/api/record/webhook 设备密钥）
    ATT_ICLOCK_SECRET（/iclock 高级设备密钥，可选）

【设备对接】
  1) 中控 ADMS/Push 人脸终端（需配置设备密钥）：
     设备菜单【云考勤/ADMS】→ 服务器地址填 http://飞牛OS的IP:8082/iclock/
     在 .env 中配置 ATT_ICLOCK_SECRET（32 位随机串，勿公开）后，/iclock 强制校验密钥，
     不再按来源 IP 放行：请求头携带 X-Device-Key: <你的 ATT_ICLOCK_SECRET 值>
     或在地址后追加 ?key=<同值>；缺失或密钥错误一律返回 401。首次握手后自动注册、上报打卡流水。
     - 仅当未配置 ATT_ICLOCK_SECRET（本机联调/回归环境）时，才回退信任内网私有网段
       (10.x/172.16-31.x/192.168.x)；其他网段可在 .env 设置
       ATT_ICLOCK_ALLOW_PREFIXES=对应IP前缀(逗号分隔)后 docker compose up -d 重启生效。
       生产环境务必配置密钥。
     - 个别固件只接受 80 端口：可在飞牛OS上用 nginx/端口转发把 80 转发到 8082
  2) 自定义 webhook 设备（必须带密钥）：
     POST http://飞牛OS的IP:8082/api/record/webhook?key=<你的 ATT_WEBHOOK_SECRET 值>
     未配置密钥时仅接受本机(127.0.0.1)调用。
  3) 安全边界：已配置 ATT_ICLOCK_SECRET 时 /iclock 只认密钥（内网与公网一视同仁），
     缺失或错误密钥返回 401；未配置密钥时才回退内网 IP 信任，若前置 Nginx 等反向代理，
     系统按代理传递的真实来源 IP 判断，不会因代理地址是本机而误放行公网请求。
  4) D-15 设备凭据静态加密：设备通讯密码/Web密码以 AES-256-GCM 密文落库
     （前缀 enc:v1:），密钥取 ATT_CRED_KEY 或 data/.att-cred-key。
     请将 data/.att-cred-key 与 data/att.db 一并妥善保存/备份；若更换或丢失密钥，
     已存设备密码将无法解密，需要到设备管理重新填写。
     数据库每日备份与启动备份目录/文件已收紧为仅服务账号可读（POSIX 下 700/600）；
     升级前的旧备份仍可能含历史明文设备密码，建议限制备份目录访问权限或及时清理旧备份。

  5) 外部考勤接口同步（中控智慧云考勤，默认关闭）：
     登录后在「系统设置」页最下方「外部考勤同步」填写接口地址、账号、密码，
     保存后先点「测试连接」确认成功，再打开同步开关；也可点「立即同步」手动拉取。
     密码以 AES-256-GCM 密文存入数据库（att_config），页面不回显；
     外部判定状态仅写记录备注 raw_status，记录类型仍按本系统规则重算。
     未匹配工号会自动建立占位人员（标记 source=ZK_SYNC，不覆盖已有姓名/部门，不恢复已删除人员），请及时维护人员档案。
     修改接口地址或登录账号时需重新填写密码；测试连接/同步失败仅显示脱敏提示；
     镜像表按「镜像保留天数」（默认 180 天，0=不清理）清理，只清镜像不删考勤记录。
     默认拒绝环回/链路本地等接口地址（防 SSRF）；仅本机联调模拟服务时用环境变量 ATT_ZK_ALLOW_LOOPBACK=true 临时放开。
     ★ 凭据密钥：容器重建后若 data/.att-cred-key 丢失（或 .env 未固定 ATT_CRED_KEY），
       已保存的密码会解密失败，页面会提示"无法解密，请重新填写"——重新填一次密码保存即可。
       请务必把 data/.att-cred-key 与 data/att.db 一起备份，切勿丢失（见【注意事项】第 3 条）。
     ★ 静态令牌模式：密码方式无法登录时，可在「访问令牌」栏粘贴浏览器 F12 抓包得到的
       Bearer Token 兜底（跳过密码登录）；令牌约 10 小时过期需重新抓取，填 CLEAR 清除改回密码登录。

【后台任务与数据保留】
  1) 「系统设置 → 后台任务健康」显示各定时任务最近执行/成功时间、连续失败次数与
     「超计划时间未执行」提示；数据库备份、日终汇总、审计日志清理失败会写入操作审计并在页面标红。
  2) 若 00:05 时服务未运行/正在重启，启动时会自动补算最近 7 天缺失的日终汇总
     （ATT_TASK_CATCHUP_DAYS 可调，0=关闭）。
  3) 「系统设置 → 数据保留策略」可配置操作审计日志保留天数（默认 730 天，0=不清理），
     每日 03:40 自动清理更早记录，清理前写入 OPLOG_PURGE 汇总审计。

【常见问题】
  - 打不开页面：查看 docker compose logs -f 是否启动完成；
    确认飞牛OS防火墙已放行 8082 端口。
  - 忘记密码：联系管理员在「用户管理」重置，或用 sqlite3 直接改写 att_user 表。

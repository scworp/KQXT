考勤系统 · 一键部署说明
================================

一、启动
  双击 start.bat，等待约10秒，浏览器打开 http://localhost:8082
  （前后端已合并为一个包，无需单独启动前端）

二、默认账号
  admin
  首次登录默认密码：admin123（manager=manager123，viewer=viewer123，由 schema.sql 初始化）
  登录后请立刻在「用户管理」中修改默认密码。

三、停止
  双击 stop.bat

四、配置（config.bat）
  PORT              服务端口，默认 8082
  ATT_DB            数据库路径，默认当前部署目录下的 att.db
  ATT_LOG_LEVEL     日志级别，默认 info；排查问题可改 debug
  JAVA_OPTS         JVM内存参数

  密钥不在 config.bat 中硬编码：
    ATT_TOKEN_SECRET 未设置时，首次启动自动生成随机密钥并保存为
                     本目录 .att-token-secret（勿外发/勿提交版本库）
    ATT_WEBHOOK_SECRET / ATT_ICLOCK_SECRET 未设置时：
                     webhook 仅允许本机调用；/iclock 仅回退信任内网段与反代真机 IP
                     （生产环境务必配置 ATT_ICLOCK_SECRET，配置后强制校验密钥、不再按 IP 放行）
  如需显式指定，在本目录新建 .env（已被 .gitignore 忽略）：
    ATT_TOKEN_SECRET=...
    ATT_WEBHOOK_SECRET=...
    ATT_ICLOCK_SECRET=...
  并按 config.bat 顶部注释打开 .env 载入开关。

五、数据备份与恢复
  系统每天 02:00 自动 VACUUM 备份到数据库同目录的 backup 子目录（启动时也备份一次），保留最近 14 份
  （可选环境变量 ATT_BACKUP_KEEP 调整份数；ATT_BACKUP_DIR 可改目录）。
  每份备份写入后立即做完整性校验（PRAGMA integrity_check）并把大小与 SHA-256 记入
  同目录 backup-manifest.txt；校验失败按备份失败处理，会写入操作审计（BACKUP_FAIL），
  并在「系统设置 → 后台任务健康」显示失败。
  可选异地副本：设置 ATT_BACKUP_REPLICA_DIR 指向另一块盘/共享目录（如 \\nas\share\attendance-backup），
  每次备份后复制一份并校验大小一致，保留最近 7 份（ATT_BACKUP_REPLICA_KEEP）。
  恢复：先停止服务，再在部署目录执行
    powershell -ExecutionPolicy Bypass -File restore.ps1
  默认取最新一份备份；也可 restore.ps1 -BackupFile <备份文件>。
  脚本会核对清单 SHA-256、确认数据库未被占用、把当前库（含 -wal/-shm）存到
  backup\pre-restore-<时间>\，再覆盖 data\att.db 并清理旧 -wal/-shm；完成后重新启动服务核验。
  手工恢复：停服务 → 复制/覆盖 att.db（若同名 -wal/-shm 存在一并处理或先删除）→ 启动。

六、设备对接
  1) 中控 ADMS/Push 人脸终端（需配置设备密钥）：
     设备菜单【云考勤/ADMS】→ 服务器地址填 http://<本机IP>:8082/iclock/
     在 .env 中配置 ATT_ICLOCK_SECRET（32 位随机串，勿公开）后，/iclock 强制校验密钥，
     不再按来源 IP 放行：请求头携带 X-Device-Key: <你的 ATT_ICLOCK_SECRET 值>
     或在地址后追加 ?key=<同值>；缺失或密钥错误一律返回 401。首次握手后自动注册、上报打卡流水。
     - 仅当未配置 ATT_ICLOCK_SECRET（本机联调/回归环境）时，才回退信任内网私有网段
       (10.x/172.16-31.x/192.168.x)；其他网段可在 config.bat 设置
       ATT_ICLOCK_ALLOW_PREFIXES=对应IP前缀(逗号分隔)。生产环境务必配置密钥。
     - 个别固件只接受 80 端口：可在服务器执行
       netsh interface portproxy add v4tov4 listenport=80 connectaddress=127.0.0.1 connectport=8082
       （并放行防火墙80端口）
  2) 自定义 webhook 设备（必须带密钥）：
     POST http://<本机IP>:8082/api/record/webhook?key=<你的 ATT_WEBHOOK_SECRET 值>
     未配置密钥时仅接受本机(127.0.0.1)调用。
  3) 安全边界：已配置 ATT_ICLOCK_SECRET 时 /iclock 只认密钥（内网与公网一视同仁），
     缺失或错误密钥返回 401；未配置密钥时才回退内网 IP 信任，并按代理传递的真实来源 IP 判断，
     不会因代理地址是本机而误放行公网请求。

  4) 外部考勤接口同步（中控智慧云考勤，默认关闭）：
     登录后在「系统设置」页最下方「外部考勤同步」中填写接口地址、账号、密码，
     保存后先点「测试连接」，确认成功再打开同步开关并按需点「立即同步」。
     密码以 AES-256-GCM 密文存入数据库，页面不会回显；定时同步按设置的回看天数与间隔执行。
     外部判定状态仅留档到记录备注（raw_status），记录类型仍按本系统规则重算。
     未匹配考勤号码会自动建立占位人员（标记 source=ZK_SYNC，不覆盖已有姓名/部门，不恢复已删除人员），请及时维护人员档案。
     修改接口地址或登录账号时需重新填写密码；测试连接/同步失败仅显示脱敏提示；
     镜像表按「镜像保留天数」（默认 180 天，0=不清理）清理，只清镜像不删考勤记录。
     默认拒绝环回/链路本地等接口地址（防 SSRF）；仅本机联调模拟服务时用环境变量 ATT_ZK_ALLOW_LOOPBACK=true 临时放开。
     ★ 凭据密钥（重要）：密码/令牌用 AES-256-GCM 加密，密钥优先取环境变量 ATT_CRED_KEY，
       未设置时自动生成并持久化到 data/.att-cred-key（Windows 包为程序目录下的 .att-cred-key）。
       密钥一旦丢失或更换，已保存的密码会解密失败，页面会明确提示"无法解密，请重新填写"——
       此时只需在系统设置重新填一次密码保存即可；请务必把密钥文件与 att.db 一起备份，切勿丢失。
     ★ 静态令牌模式（密码方式无法登录时兜底）：可在「访问令牌」栏粘贴浏览器 F12 抓包得到的
       Bearer Token，保存后优先用它鉴权（跳过账号密码登录），界面显示"当前鉴权方式：静态令牌"。
       令牌有效期约 10 小时，过期需重新抓取更新；填 CLEAR 可清除令牌改回密码登录。

七、开机自启
  已创建计划任务 KqAttendance（登录时自动启动本系统）。
  如不需要自启，管理员命令行执行：schtasks /Delete /TN KqAttendance /F

八、常见问题
  1) 端口被占用：先运行 stop.bat，或修改 config.bat 中 PORT。
  2) 启动失败：查看 logs\app.log 末尾的异常信息。
  3) 忘记管理员密码：在「用户管理」重置，或用 sqlite3 直接改写 att_user 表。
  4) 导入大文件报内存不足：把 config.bat 中 JAVA_OPTS 的 -Xmx 调到 1024m 或更高。

九、后台任务健康与数据保留
  1) 「系统设置 → 后台任务健康」列出各定时任务（数据库备份、日终汇总、次年节假日同步、
     审计日志清理、设备离线检查、白名单视同出勤、4370 设备拉取）的最近执行结果、最近成功时间、
     连续失败次数与「超计划时间未执行」提示；点击「刷新」更新。
     日终汇总、数据库备份、审计日志清理失败除标红外，还会写入操作审计（TASK_FAIL / BACKUP_FAIL）。
  2) 日终汇总除每日 00:05 执行外，服务启动时会自动补算最近 7 天里「有打卡记录但没有汇总快照」
     的非节假日（幂等；环境变量 ATT_TASK_CATCHUP_DAYS 可调，0=关闭）。
  3) 「系统设置 → 数据保留策略」可设置操作审计日志保留天数（默认 730 天，0=不清理）。
     每日 03:40 自动清理更早的审计记录，清理到数据时先写入 OPLOG_PURGE 汇总审计。

十、设备抓取总开关与自动同步开关
  1) 「设备管理 → 抓取与同步设置」有两个开关，层级不同：
     - 抓取总开关：所有拉取操作（手动 + 自动）的总闸，默认关闭。关闭期间本系统完全不连接设备，
       「立即拉取全部」「单台拉取」「测试连接」都会被拒绝，适合让中控自带软件或其他系统导数据。
     - 自动同步：仅在总开关打开后可用，默认开启。关闭后定时任务不再自动连接设备，
       但仍可在设备列表里手动拉取，适合"只要手动抓、不要定时抓"的场景。
  2) 自动同步关闭时，同步方式/时刻/间隔/时间窗的设置会保留但暂不生效；下次自动同步时间不再显示。
  3) 开关均为即时生效，点击后立刻写库，无需再点「保存设置」；存量库升级后自动同步默认为开，行为不变。

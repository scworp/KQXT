-- 考勤系统建表脚本（SQLite）
-- 数据库文件默认: ./att.db（可由环境变量 ATT_DB 覆盖）

-- 1. 人员信息表
CREATE TABLE IF NOT EXISTS att_person (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT NOT NULL,
    att_number  TEXT NOT NULL UNIQUE,
    department  TEXT,
    status      INTEGER DEFAULT 1,
    deleted     INTEGER DEFAULT 0,
    source      TEXT,               -- 建档来源：ZK_SYNC=外部考勤同步自动占位（手工/设备/导入为空）
    -- 离职日期（status=0 时区分"离职"与"暂停停用"）：统计口径按天判断，
    -- 离职日期当天（含）之前的日期仍计入日汇总/导出/缺勤补行，之后的不再纳入
    leave_date  TEXT,
    -- 入职日期：花名册台账用，不参与考勤判定
    hire_date   TEXT,
    -- 免考勤（经领导批准不参与日常打卡考核）：启用且日期处于 [exempt_start, exempt_end] 区间内时，
    -- 不计入应出勤（日汇总/看板/异常/出勤率均跳过），但不改变在职身份与人数统计
    attendance_exempt INTEGER DEFAULT 0,
    exempt_start      TEXT,
    exempt_end        TEXT,
    exempt_reason     TEXT,
    create_time TEXT DEFAULT (datetime('now','localtime')),
    update_time TEXT DEFAULT (datetime('now','localtime'))
);

-- 2. 考勤规则表
CREATE TABLE IF NOT EXISTS att_rule (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    rule_name   TEXT NOT NULL,
    scope_type  TEXT DEFAULT 'GLOBAL',
    scope_value TEXT,
    enabled     INTEGER DEFAULT 1,
    version     INTEGER DEFAULT 1,
    deleted     INTEGER DEFAULT 0,
    create_time TEXT DEFAULT (datetime('now','localtime')),
    update_time TEXT DEFAULT (datetime('now','localtime'))
);

-- 3. 规则时段明细表
CREATE TABLE IF NOT EXISTS att_rule_period (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    rule_id     INTEGER NOT NULL,
    period_no  INTEGER NOT NULL,
    period_name TEXT,
    in_start    TEXT,
    in_end      TEXT,
    out_start   TEXT,
    out_end     TEXT,
    no_judge    INTEGER DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_rule_period_rule ON att_rule_period(rule_id);

-- 4. 终端设备表
-- 注意：所有列必须在此完整声明。历史版本曾依赖 DbInitConfig 的 ALTER 逐列补齐，
-- 导致新建库与迁移库结构不一致（且 SQLite 的 ALTER 无法加 UNIQUE，sn 的唯一约束曾长期缺失）。
CREATE TABLE IF NOT EXISTS att_device (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    machine_no        TEXT NOT NULL UNIQUE,
    sn                TEXT UNIQUE,             -- 中控设备序列号（Push协议识别用，如 AJA82019600123）
    device_ip         TEXT,
    model             TEXT,
    online            INTEGER DEFAULT 0,
    last_heartbeat    TEXT,
    pull_mode         TEXT DEFAULT 'push',     -- push=设备推送 / 4370=服务器主动拉取
    pull_interval_min INTEGER,                 -- 4370 拉取间隔（分钟），空则用全局默认
    last_pull_time    TEXT,                    -- 最近一次拉取时间
    last_pull_punch   TEXT,                    -- 拉取水位：设备侧已入库的最大打卡时间（增量过滤用）
    comm_key          TEXT,                    -- 设备通信密码（十六进制），响应中不下发
    auto_registered   INTEGER DEFAULT 0,       -- 1=设备首次推送自动注册（未经审核）
    pull_enabled      INTEGER DEFAULT 1,       -- 该设备是否参与自动抓取：1=抓取 0=暂停
    create_time       TEXT DEFAULT (datetime('now','localtime'))
);

-- 5. 考勤原始记录表
CREATE TABLE IF NOT EXISTS att_record (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    person_id      INTEGER,
    person_name    TEXT NOT NULL,
    att_number     TEXT NOT NULL,
    department     TEXT,
    punch_time     TEXT NOT NULL,
    punch_type     TEXT,
    raw_status     TEXT,
    machine_no     TEXT,
    compare_method TEXT,
    has_mask       INTEGER DEFAULT 0,
    temperature    INTEGER DEFAULT 0,
    source         TEXT DEFAULT 'DEVICE',
    serial_no      TEXT,
    -- 外部系统记录主键（如智慧云考勤 attendanceId）：仅 source=ZK_API 的行写入，
    -- 用于补卡/申诉后按外部 ID 幂等更新同一条投影记录，而非按人+时间重新插入
    external_id    TEXT,
    import_batch   TEXT,
    -- 手动导入的上传人账号（批次归属：非超管只能看到/撤销/纠正自己批次）
    import_user    TEXT,
    create_time    TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_record_person_time ON att_record(person_id, punch_time);
-- 注意：att_number 单列索引已删除——uq_record_person_time(att_number, punch_time) 的最左前缀即可覆盖，
-- 单列索引只是白占写入与磁盘（存量库由 DbInitConfig 启动期 DROP 收敛）
CREATE INDEX IF NOT EXISTS idx_record_source ON att_record(source);
-- 日期范围查询（默认近 7 天列表/看板/导出）的前导索引：没有它只能全表扫
CREATE INDEX IF NOT EXISTS idx_record_punch_time ON att_record(punch_time);
-- 并发写入兜底：同一人同一时刻只允许一条打卡记录
CREATE UNIQUE INDEX IF NOT EXISTS uq_record_person_time ON att_record(att_number, punch_time);

-- 考勤记录删除回收站（30 天可恢复；删除前把原记录整行归档，不影响现有查询与唯一约束）
CREATE TABLE IF NOT EXISTS att_record_recycle (
    id             INTEGER PRIMARY KEY,
    person_id      INTEGER,
    person_name    TEXT,
    att_number     TEXT,
    department     TEXT,
    punch_time     TEXT,
    punch_type     TEXT,
    raw_status     TEXT,
    machine_no     TEXT,
    compare_method TEXT,
    has_mask       INTEGER DEFAULT 0,
    temperature    INTEGER DEFAULT 0,
    source         TEXT,
    serial_no      TEXT,
    external_id    TEXT,
    import_batch   TEXT,
    import_user    TEXT,
    create_time    TEXT,
    recycle_time   TEXT NOT NULL,
    deleted_by     TEXT,
    delete_reason  TEXT
);
CREATE INDEX IF NOT EXISTS idx_record_recycle_time ON att_record_recycle(recycle_time);
-- 外部考勤投影幂等索引 uq_record_external_id 由 DbInitConfig 在 ALTER 补齐 external_id 后创建：
-- 存量库此时尚无 external_id 列，放这里会在启动建表阶段直接报 no such column。

-- 5.1 外部考勤接口镜像表（智慧云考勤接口 attendanceId 唯一，全字段留档 + 原始 JSON）
-- 数据流：定时/手动拉取 → 按 attendanceId upsert 本表 → 有效实际打卡投影到 att_record(source=ZK_API)
-- 本表是外部数据的完整镜像（含外部判定状态/handleStatus），列表与日汇总仍按本系统规则实时计算。
CREATE TABLE IF NOT EXISTS att_zk_attendance (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    attendance_id         TEXT NOT NULL UNIQUE,   -- 外部唯一记录 ID（upsert 键）
    user_id               TEXT,
    user_code             TEXT,                   -- 外部工号（对应本系统 att_number）
    user_name             TEXT,
    department_id         TEXT,
    department_name       TEXT,
    attendance_year_month TEXT,                   -- 考勤日期（通常 yyyy-MM-dd 00:00:00）
    attendance_week       TEXT,
    attendance_date       TEXT,                   -- 应打卡时间
    work_attendance_date  TEXT,                   -- 实际打卡时间（0001-01-01 表示未打卡）
    check_type            TEXT,                   -- 时段代码，如 AM_OnDuty
    check_type_name       TEXT,
    attendance_status     TEXT,                   -- 外部判定：Normal/Late/Early/NotSigned
    attendance_status_name TEXT,
    handle_status         TEXT,
    update_mode           TEXT,
    attendance_times      TEXT,
    punch_times           TEXT,
    remark                TEXT,
    org_id                TEXT,
    role_name             TEXT,
    raw_json              TEXT,                   -- 接口返回的完整原始行（留档）
    projected_record_id   INTEGER,               -- 当前投影到 att_record 的行 ID（空=未投影）
    project_state         TEXT,                   -- PROJECTED/NO_PUNCH/DUPLICATE/CONFLICT/ERROR
    project_note          TEXT,
    synced_at             TEXT,                   -- 最近一次同步/投影时间
    create_time           TEXT DEFAULT (datetime('now','localtime')),
    update_time           TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_zk_att_year_month ON att_zk_attendance(attendance_year_month);
CREATE INDEX IF NOT EXISTS idx_zk_att_user_date ON att_zk_attendance(user_code, attendance_date);
CREATE INDEX IF NOT EXISTS idx_zk_att_work_date ON att_zk_attendance(work_attendance_date);
CREATE INDEX IF NOT EXISTS idx_zk_att_synced_at ON att_zk_attendance(synced_at);

-- 外部考勤工号 -> 本系统人员 显式映射（人员匹配治理；不改人员考勤号，投影时优先按映射归属）
CREATE TABLE IF NOT EXISTS att_zk_user_map (
    external_code TEXT PRIMARY KEY,
    person_id     INTEGER NOT NULL,
    create_time   TEXT DEFAULT (datetime('now','localtime')),
    update_time   TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_zk_user_map_person ON att_zk_user_map(person_id);

-- 6. 考勤日汇总表
CREATE TABLE IF NOT EXISTS att_daily (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    person_id        INTEGER NOT NULL,
    person_name      TEXT NOT NULL,
    att_number       TEXT NOT NULL,
    department       TEXT,
    date             TEXT NOT NULL,
    morning_status   TEXT,
    afternoon_status TEXT,
    late_count       INTEGER DEFAULT 0,
    early_count      INTEGER DEFAULT 0,
    missing_count    INTEGER DEFAULT 0,
    rule_version     INTEGER DEFAULT 1,
    handled          INTEGER DEFAULT 0,
    handle_type      TEXT,
    handle_remark    TEXT,
    handle_time      TEXT,
    handle_ref       TEXT,
    create_time      TEXT,
    UNIQUE(person_id, date)
);
CREATE INDEX IF NOT EXISTS idx_daily_date ON att_daily(date);
CREATE INDEX IF NOT EXISTS idx_daily_dept ON att_daily(department);

-- 7. 白名单表
CREATE TABLE IF NOT EXISTS att_whitelist (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    person_id    INTEGER NOT NULL,
    person_name  TEXT NOT NULL,
    att_number   TEXT NOT NULL,
    cover_period TEXT DEFAULT 'ALL',
    random_start TEXT,
    random_end   TEXT,
    enabled      INTEGER DEFAULT 1,
    create_time  TEXT DEFAULT (datetime('now','localtime')),
    update_time  TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_whitelist_person ON att_whitelist(person_id);

-- 8. 休息日配置表
CREATE TABLE IF NOT EXISTS att_holiday (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    date        TEXT NOT NULL UNIQUE,
    type        TEXT DEFAULT 'REST',
    remark      TEXT,
    create_time TEXT DEFAULT (datetime('now','localtime'))
);

-- 9. 系统用户表
CREATE TABLE IF NOT EXISTS att_user (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    username    TEXT NOT NULL UNIQUE,
    password    TEXT NOT NULL,
    role        TEXT DEFAULT 'VIEWER',
    display_name TEXT,
    att_number  TEXT,             -- EMPLOYEE角色关联的考勤号码
    enabled     INTEGER DEFAULT 1,
    token_version INTEGER DEFAULT 0,
    create_time TEXT DEFAULT (datetime('now','localtime'))
);

-- 12. 操作审计日志表
CREATE TABLE IF NOT EXISTS att_op_log (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id       INTEGER,
    username      TEXT,
    operator_role TEXT,
    action        TEXT NOT NULL,
    target        TEXT,
    detail        TEXT,
    ip            TEXT,
    create_time   TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_op_log_time ON att_op_log(create_time);

-- 初始化默认全局规则
-- 时段种子必须带显式id，否则INSERT OR IGNORE无约束可依，每次启动都会重复插入
INSERT OR IGNORE INTO att_rule (id, rule_name, scope_type, enabled, version) VALUES (1, '默认全局规则', 'GLOBAL', 1, 1);
INSERT OR IGNORE INTO att_rule_period (id, rule_id, period_no, period_name, in_start, in_end, out_start, out_end, no_judge) VALUES
(1, 1, 1, '上午', '00:00:00', '09:00:00', NULL, NULL, 0),
(2, 1, 2, '下午', '13:00:00', '13:30:00', '17:00:00', '21:00:00', 0);

-- 初始化设备
INSERT OR IGNORE INTO att_device (id, machine_no, online) VALUES
(1, '1', 1), (2, '2', 1), (3, '3', 1), (4, '4', 1), (5, '5', 1),
(6, '8', 1), (7, '9', 1), (8, '10', 1), (9, '11', 1);

-- 初始化默认用户（密码: admin123）
INSERT OR IGNORE INTO att_user (id, username, password, role, display_name, enabled) VALUES
(1, 'admin', 'admin123', 'ADMIN', '管理员', 1),
(2, 'manager', 'manager123', 'MANAGER', '考勤管理员', 1),
(3, 'viewer', 'viewer123', 'VIEWER', '查看员', 1);

-- 10. 角色可访问菜单表
CREATE TABLE IF NOT EXISTS att_role_menu (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    role        TEXT NOT NULL,
    menu_key    TEXT NOT NULL,
    UNIQUE(role, menu_key)
);

-- 初始化角色默认菜单（ADMIN固定全量，无需配置记录）
INSERT OR IGNORE INTO att_role_menu (role, menu_key) VALUES
('MANAGER', 'dashboard'), ('MANAGER', 'record'), ('MANAGER', 'daily'), ('MANAGER', 'exception'),
('MANAGER', 'person'), ('MANAGER', 'device'), ('MANAGER', 'rule'), ('MANAGER', 'whitelist'),
('MANAGER', 'holiday'), ('MANAGER', 'import'), ('MANAGER', 'oplog'),
('VIEWER', 'dashboard'), ('VIEWER', 'record'), ('VIEWER', 'daily'), ('VIEWER', 'exception');

-- 角色权限模板（角色=常用权限组合预设，账号可在此基础上单独加授/禁止）
CREATE TABLE IF NOT EXISTS att_role_perm (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    role      TEXT NOT NULL,
    perm_code TEXT NOT NULL,
    UNIQUE(role, perm_code)
);

-- 账号级权限差异：GRANT=额外加授，DENY=禁止（DENY优先）
CREATE TABLE IF NOT EXISTS att_user_perm (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id   INTEGER NOT NULL,
    perm_code TEXT NOT NULL,
    effect    TEXT NOT NULL,
    UNIQUE(user_id, perm_code, effect)
);

-- 11. 考勤状态修正表（人工把异常状态修正为正常）
CREATE TABLE IF NOT EXISTS att_status_fix (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    att_number  TEXT NOT NULL,
    date        TEXT NOT NULL,
    period      TEXT NOT NULL,        -- 兼容列：morning / afternoon（旧）或 1_IN / 2_OUT（新）
    period_no   INTEGER,              -- 时段序号（新粒度）
    kind        TEXT,                 -- IN=签到 / OUT=签退 / *=该时段全部方向
    fix_user    TEXT,
    remark      TEXT,
    fix_time    TEXT DEFAULT (datetime('now','localtime')),
    handle_ref  TEXT,                 -- 异常处置写入时的引用号，撤销处置按此回滚
    origin      TEXT,                 -- 修正来源：RECORD_FIX/BATCH_IMPORT/OUTGOING/ADMIN_EDIT/EXCEPTION_HANDLE
    UNIQUE(att_number, date, period)
);

-- 12. 系统配置表（键值对，用于抓取开关 / 同步时机等运行期可改的策略）
CREATE TABLE IF NOT EXISTS att_config (
    k           TEXT PRIMARY KEY,
    v           TEXT,
    update_time TEXT DEFAULT (datetime('now','localtime'))
);

-- 抓取总开关默认关闭：中控设备被任一台服务器抓取后，其他服务器可能拿不到历史流水，
-- 因此首次接入前需人工确认后手动打开，避免未配置就抢占设备数据。
INSERT OR IGNORE INTO att_config (k, v) VALUES
('device.pull.enabled', '0'),
('device.pull.auto_enabled', '1'),
('device.pull.mode', 'INTERVAL'),
('device.pull.times', '08:30,12:30,17:30,21:00'),
('device.pull.window', ''),
('device.pull.default_interval_min', '15'),
-- 外部考勤接口同步（中控智慧云考勤）：默认关闭，密码由系统设置页保存时 AES-GCM 加密落库
('zk.sync.enabled', '0'),
('zk.sync.base_url', 'http://192.0.2.10:5016'),
('zk.sync.username', ''),
('zk.sync.password', ''),
('zk.sync.token', ''),
('zk.sync.lookback_days', '2'),
('zk.sync.interval_min', '10'),
('zk.sync.last_run', ''),
('zk.sync.last_success', ''),
('zk.sync.last_result', ''),
('zk.sync.retention_days', '180'),
-- 操作审计日志保留天数（每日 03:40 清理更早记录；0=不清理）
('log.oplog.retention_days', '730'),
-- 打卡时刻按需查看开关（默认关闭）：开启后考勤管理员可在考勤记录页逐条点击查看单条精确时刻；
-- 批量接口与导出对非超管恒定不含精确时刻，不随本开关放开
('record.punch.time.visible', '0');

-- 13. 部门表（部门统一管理：导入/抓取的部门数据以本表与人员档案为准）
-- 支持一级/二级两层：parent_id 为空=一级部门；指向一级部门 id=二级部门（不允许三级）。
-- 人员档案 att_person.department 仍存叶子部门名称（挂二级即存二级名），兼容既有规则/汇总/导入导出。
CREATE TABLE IF NOT EXISTS att_department (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT NOT NULL,
    sort        INTEGER DEFAULT 1,      -- 排序号，从 1 开始，小者靠前
    enabled     INTEGER DEFAULT 1,      -- 1=启用 0=停用（停用后不可再选，历史人员保留）
    parent_id   INTEGER DEFAULT NULL,   -- 上级部门 id；NULL=一级，非 NULL=二级
    create_time TEXT DEFAULT (datetime('now','localtime'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_department_name ON att_department(name);
-- parent_id 索引由 DbInitConfig 在 ALTER 迁移之后统一创建（存量库表已存在，不能在 schema.sql 直接建索引）

-- 14. 后台任务执行台账（定时任务每次执行结果留痕；系统设置页「后台任务健康」读取）
-- 写入与清理见 TaskRunService：每任务保留最近 500 条，整体保留 30 天
CREATE TABLE IF NOT EXISTS att_task_run (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    task_name   TEXT NOT NULL,        -- 任务代码：DB_BACKUP/DAILY_SUMMARY/OPLOG_PURGE 等
    start_time  TEXT NOT NULL,        -- 开始时间 yyyy-MM-dd HH:mm:ss
    end_time    TEXT,
    duration_ms INTEGER,
    status      TEXT NOT NULL,        -- SUCCESS / FAILED / SKIPPED
    message     TEXT,
    create_time TEXT DEFAULT (datetime('now','localtime'))
);
CREATE INDEX IF NOT EXISTS idx_task_run_name_time ON att_task_run(task_name, start_time);

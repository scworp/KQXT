package com.att.config;

import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.util.CredentialCipher;
import com.att.util.PasswordUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.util.List;

@Configuration
public class DbInitConfig {

    private static final Logger log = LoggerFactory.getLogger(DbInitConfig.class);

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public ApplicationRunner dbInitRunner(DataSource dataSource, AttUserMapper userMapper,
                                         CredentialCipher credentialCipher,
                                         com.att.service.BackupService backupService) {
        return args -> {
            try {
                ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
                populator.addScript(new ClassPathResource("schema.sql"));
                populator.setContinueOnError(false);
                populator.execute(dataSource);
                log.info("SQLite数据库初始化完成");
            } catch (Exception e) {
                // 建表失败必须终止启动，否则后续所有业务会以莫名其妙的500暴露问题
                log.error("数据库初始化失败", e);
                throw new IllegalStateException("数据库初始化失败，应用终止启动", e);
            }
            // 存量库补齐异常处置字段（列已存在时SQLite报错，逐条忽略即幂等）
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            String[] alters = {
                "ALTER TABLE att_daily ADD COLUMN handled INTEGER DEFAULT 0",
                "ALTER TABLE att_daily ADD COLUMN handle_type TEXT",
                "ALTER TABLE att_daily ADD COLUMN handle_remark TEXT",
                "ALTER TABLE att_daily ADD COLUMN handle_time TEXT",
                "ALTER TABLE att_daily ADD COLUMN handle_ref TEXT",
                "ALTER TABLE att_status_fix ADD COLUMN handle_ref TEXT",
                "ALTER TABLE att_user ADD COLUMN att_number TEXT",
                "ALTER TABLE att_user ADD COLUMN token_version INTEGER DEFAULT 0",
                "ALTER TABLE att_device ADD COLUMN sn TEXT",
                "ALTER TABLE att_device ADD COLUMN pull_mode TEXT DEFAULT 'push'",
                "ALTER TABLE att_device ADD COLUMN pull_interval_min INTEGER",
                "ALTER TABLE att_device ADD COLUMN last_pull_time TEXT",
                "ALTER TABLE att_device ADD COLUMN comm_key TEXT",
                "ALTER TABLE att_device ADD COLUMN auto_registered INTEGER DEFAULT 0",
                "ALTER TABLE att_device ADD COLUMN last_pull_punch TEXT",
                "ALTER TABLE att_device ADD COLUMN pull_enabled INTEGER DEFAULT 1",
                "ALTER TABLE att_person ADD COLUMN leave_date TEXT",
                "ALTER TABLE att_person ADD COLUMN hire_date TEXT",
                "ALTER TABLE att_status_fix ADD COLUMN period_no INTEGER",
                "ALTER TABLE att_status_fix ADD COLUMN kind TEXT",
                "ALTER TABLE att_status_fix ADD COLUMN fix_type TEXT",
                "ALTER TABLE att_rule_period ADD COLUMN late_grace_min INTEGER DEFAULT 0",
                "ALTER TABLE att_rule_period ADD COLUMN early_grace_min INTEGER DEFAULT 0",
                "ALTER TABLE att_rule_period ADD COLUMN late_match_max_min INTEGER DEFAULT 120",
                "ALTER TABLE att_rule_period ADD COLUMN earliest_punch INTEGER DEFAULT 240",
                "ALTER TABLE att_op_log ADD COLUMN operator_role TEXT",
                "ALTER TABLE att_device ADD COLUMN http_port INTEGER",
                "ALTER TABLE att_device ADD COLUMN http_user TEXT",
                "ALTER TABLE att_device ADD COLUMN http_pass TEXT",
                "ALTER TABLE att_device ADD COLUMN http_path TEXT",
                "ALTER TABLE att_rule ADD COLUMN effective_from TEXT",
                "ALTER TABLE att_rule ADD COLUMN effective_to TEXT",
                "ALTER TABLE att_record ADD COLUMN import_user TEXT",
                "ALTER TABLE att_record ADD COLUMN external_id TEXT",
                "ALTER TABLE att_person ADD COLUMN source TEXT",
                // 免考勤（经批准不打卡）：存量库补列，默认 0 不影响既有人员
                "ALTER TABLE att_person ADD COLUMN attendance_exempt INTEGER DEFAULT 0",
                "ALTER TABLE att_person ADD COLUMN exempt_start TEXT",
                "ALTER TABLE att_person ADD COLUMN exempt_end TEXT",
                "ALTER TABLE att_person ADD COLUMN exempt_reason TEXT",
                // 修正来源标记：区分记录页手工修正与核销导入/集体外出/异常处置/直接编辑
                "ALTER TABLE att_status_fix ADD COLUMN origin TEXT"
            };
            for (String sql : alters) {
                try { jdbc.execute(sql); } catch (Exception ignored) { /* 列已存在 */ }
            }
            // 审计日志角色回填
            try {
                int backfilled = jdbc.update("UPDATE att_op_log SET operator_role = " +
                    "(SELECT u.role FROM att_user u WHERE u.id = att_op_log.user_id) " +
                    "WHERE operator_role IS NULL AND user_id IS NOT NULL");
                if (backfilled > 0) log.info("审计日志操作者角色回填: {} 行", backfilled);
            } catch (Exception e) {
                log.error("审计日志角色回填失败: {}", e.getMessage());
            }
            // 权限模板种子：仅当表为空时写入，保证升级后行为与升级前一致（幂等）
            try {
                Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM att_role_perm", Integer.class);
                if (cnt == null || cnt == 0) {
                    java.util.Map<String, java.util.List<String>> defaults = com.att.common.Perms.defaultTemplates();
                    int total = 0;
                    for (java.util.Map.Entry<String, java.util.List<String>> e : defaults.entrySet()) {
                        for (String code : e.getValue()) {
                            total += jdbc.update("INSERT OR IGNORE INTO att_role_perm(role, perm_code) VALUES (?,?)",
                                e.getKey(), code);
                        }
                    }
                    log.info("权限模板初始化完成: {} 条", total);
                }
            } catch (Exception e) {
                log.error("权限模板初始化失败: {}", e.getMessage());
            }
            // 新增权限点补齐到 ADMIN 模板（ADMIN 固定全量；不进其他角色默认模板，须按账号单独授权）
            try {
                jdbc.update("INSERT OR IGNORE INTO att_role_perm(role, perm_code) VALUES ('ADMIN', ?)",
                    com.att.common.Perms.FIX_MARK_HIDE);
            } catch (Exception e) {
                log.error("权限模板补齐 fix.mark.hide 失败: {}", e.getMessage());
            }
            // 人员删除权收敛：从考勤管理员模板移除 person.delete（一次性迁移）。
            // att_config 打标防止每次启动重放——否则 ADMIN 事后通过权限抽屉人工授回的删除权会被重启抹掉。
            // 迁移后 MANAGER 既删不了人、也无法把删除权转授他人（"不能授出自己没有的权限"红线自动闭环）
            try {
                Integer migrated = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM att_config WHERE k = 'perm.mgr.person.delete.removed'", Integer.class);
                if (migrated == null || migrated == 0) {
                    int removed = jdbc.update(
                        "DELETE FROM att_role_perm WHERE role = 'MANAGER' AND perm_code = 'person.delete'");
                    jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('perm.mgr.person.delete.removed', '1')");
                    if (removed > 0) {
                        log.info("权限迁移: 已从考勤管理员模板移除人员删除权限({} 条)", removed);
                    }
                }
            } catch (Exception e) {
                log.error("权限迁移(人员删除权收敛)失败: {}", e.getMessage());
            }
            // 原始记录写操作收敛：从考勤管理员模板移除 record.delete / exception.fix（一次性迁移）。
            // 背景：这两个权限点此前既在 MANAGER 模板里、后端接口又硬编码 if(role==ADMIN) 拒绝，
            //   形成"页面显示按钮 → 点击必 403"的矛盾。收敛方式统一为「权限点即真相」：
            //   接口只看 @RequirePerm，模板不再给考勤管理员这两个点（要放开由 ADMIN 在权限抽屉显式授出）。
            // att_config 打标防止每次启动重放。
            try {
                Integer migrated = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM att_config WHERE k = 'perm.mgr.record.ops.removed'", Integer.class);
                if (migrated == null || migrated == 0) {
                    int removed = jdbc.update(
                        "DELETE FROM att_role_perm WHERE role = 'MANAGER' AND perm_code IN ('record.delete','exception.fix')");
                    jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('perm.mgr.record.ops.removed', '1')");
                    if (removed > 0) {
                        log.info("权限迁移: 已从考勤管理员模板移除记录删除/状态修正权限({} 条)", removed);
                    }
                }
            } catch (Exception e) {
                log.error("权限迁移(记录删除/状态修正权收敛)失败: {}", e.getMessage());
            }
            // 考勤管理员模板对齐默认（一次性迁移，2026-12-23 用户确认口径）：
            //   把存量库 MANAGER 角色权限整体对齐到 Perms.defaultTemplates() 的 MANAGER 列表
            //   （补齐 person.delete / department.edit，收回 device.edit / device.pull / whitelist.* /
            //    holiday.edit / user.delete / user.grant）。att_config 打标防止重启重放，避免覆盖
            //   管理员事后在「角色权限模板」里的人工调整。
            try {
                Integer done = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM att_config WHERE k = 'perm.mgr.template.sync.v2'", Integer.class);
                if (done == null || done == 0) {
                    List<String> desired = com.att.common.Perms.defaultTemplates().get("MANAGER");
                    java.util.Set<String> want = new java.util.HashSet<>(desired);
                    List<String> have = jdbc.queryForList(
                        "SELECT perm_code FROM att_role_perm WHERE role = 'MANAGER'", String.class);
                    int removed = 0;
                    for (String code : have) {
                        if (!want.contains(code)) {
                            removed += jdbc.update(
                                "DELETE FROM att_role_perm WHERE role = 'MANAGER' AND perm_code = ?", code);
                        }
                    }
                    java.util.Set<String> had = new java.util.HashSet<>(have);
                    int added = 0;
                    for (String code : desired) {
                        if (!had.contains(code)) {
                            added += jdbc.update(
                                "INSERT OR IGNORE INTO att_role_perm(role, perm_code) VALUES ('MANAGER', ?)", code);
                        }
                    }
                    jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('perm.mgr.template.sync.v2', '1')");
                    log.info("权限迁移: 考勤管理员模板对齐默认（新增 {} 项，收回 {} 项）", added, removed);
                }
            } catch (Exception e) {
                log.error("权限迁移(考勤管理员模板对齐)失败: {}", e.getMessage());
            }
            // 部门二级层级迁移：存量库补 parent_id 列（NULL=一级部门，不影响既有数据）
            try {
                jdbc.execute("ALTER TABLE att_department ADD COLUMN parent_id INTEGER DEFAULT NULL");
                log.info("部门迁移: att_department 已新增 parent_id 列");
            } catch (Exception ignored) { /* 列已存在 */ }
            try {
                jdbc.execute("CREATE INDEX IF NOT EXISTS idx_department_parent ON att_department(parent_id)");
            } catch (Exception ignored) { /* 索引已存在 */ }
            // 部门表种子：把人员档案中现存的部门一次性导入部门管理（幂等，配合唯一索引 INSERT OR IGNORE）
            // 新导入部门排在现有最大序号之后，避免与已有 1..N 冲突或插到最前
            try {
                Integer maxSort = jdbc.queryForObject("SELECT COALESCE(MAX(sort), 0) FROM att_department", Integer.class);
                int seedSort = (maxSort == null ? 0 : maxSort) + 1;
                int n = jdbc.update("INSERT OR IGNORE INTO att_department(name, sort) " +
                    "SELECT DISTINCT department, ? FROM att_person WHERE department IS NOT NULL AND department != ''",
                    seedSort);
                if (n > 0) log.info("部门初始化: 从人员档案导入 {} 个部门", n);
            } catch (Exception ignored) { /* 表刚建好或已初始化 */ }
            // 「数据保留人员」固定档案部门：存量补登记离职（一次性，打标防重放）
            // 口径：归入该部门的人员不再纳入打卡考勤统计——按既有「离职登记」口径补齐 status=0 + 离职日期
            // （离职日期之前的历史报表照常保留，之后不再产生缺勤行）。已登记过离职日期的保留原日期。
            try {
                Integer done = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM att_config WHERE k = 'archive.dept.leave.backfill.v1'", Integer.class);
                if (done == null || done == 0) {
                    int n = jdbc.update("UPDATE att_person SET status = 0, " +
                        "leave_date = COALESCE(NULLIF(TRIM(leave_date), ''), date('now','localtime')) " +
                        "WHERE TRIM(COALESCE(department, '')) = ? " +
                        "AND (status <> 0 OR leave_date IS NULL OR TRIM(leave_date) = '')",
                        com.att.service.AttStatusService.ARCHIVE_DEPT);
                    jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('archive.dept.leave.backfill.v1', '1')");
                    log.info("人员迁移: 「{}」部门存量补登记离职 {} 人（不再纳入考勤统计）",
                        com.att.service.AttStatusService.ARCHIVE_DEPT, n);
                }
            } catch (Exception e) {
                log.error("「数据保留人员」部门存量离职补登记失败: {}", e.getMessage());
            }
            // 部门排序号一次性重编号（幂等打标）：
            // 历史种子 sort 全为 0，按「小者靠前」用户把某部门设为 1 反而排到所有 0 之后，且 :min=0 无法排出更前。
            // 按当前展示顺序 (sort, name) 给一级、二级各自重新编号 1..N，展示顺序不变、之后设 1 即排最前；
            // att_config 打标防止重启重放覆盖用户后续手工调整。
            try {
                Integer done = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM att_config WHERE k = 'dept.sort.renumbered.v1'", Integer.class);
                if (done == null || done == 0) {
                    List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT id, parent_id FROM att_department ORDER BY sort, name");
                    java.util.Map<Long, Integer> seq = new java.util.HashMap<>();
                    int n = 0;
                    for (java.util.Map<String, Object> r : rows) {
                        Object pid = r.get("parent_id");
                        Long key = pid == null ? -1L : ((Number) pid).longValue();
                        int next = seq.getOrDefault(key, 0) + 1;
                        seq.put(key, next);
                        n += jdbc.update("UPDATE att_department SET sort = ? WHERE id = ?", next, r.get("id"));
                    }
                    jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('dept.sort.renumbered.v1', '1')");
                    if (n > 0) log.info("部门排序号重编号完成: {} 个部门", n);
                }
            } catch (Exception e) {
                log.error("部门排序号重编号迁移失败: {}", e.getMessage());
            }
            // 设备 SN 去重 + 唯一索引：历史库 sn 列由 ALTER 添加，未带 UNIQUE 约束，
            // 自动注册/测试数据可能写出重复 SN，导致 selectOne 抛 TooManyResultsException
            try {
                int dup = jdbc.update("UPDATE att_device SET sn = NULL WHERE sn IS NOT NULL AND id NOT IN " +
                    "(SELECT MIN(id) FROM att_device WHERE sn IS NOT NULL GROUP BY sn)");
                if (dup > 0) log.warn("设备SN重复清理: {} 条置空（保留最早一条）", dup);
                jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_device_sn ON att_device(sn) WHERE sn IS NOT NULL");
                log.info("设备SN唯一索引就绪");
            } catch (Exception e) {
                log.error("设备SN唯一索引创建失败: {}", e.getMessage());
            }
            // 清理重复/冗余索引（幂等）：
            //   idx_record_time 与 idx_record_punch_time 同为 punch_time 单列索引，白占写入开销；
            //   idx_record_att(att_number) 被 uq_record_person_time(att_number, punch_time) 最左前缀完全覆盖
            //   （EXPLAIN 验证：删后 "att_number=?" 仍 SEARCH USING uq_record_person_time）
            try { jdbc.execute("DROP INDEX IF EXISTS idx_record_time"); } catch (Exception ignored) { }
            try { jdbc.execute("DROP INDEX IF EXISTS idx_record_att"); } catch (Exception ignored) { }
            // ===== 时间格式归一化（幂等）=====
            // SQLite 无原生时间类型，时间以 TEXT 存储，范围查询/唯一索引/ORDER BY 全靠字符串比较，
            // 因此必须保证格式一致。历史数据存在三种格式：
            //   2026-12-09T08:30:00（Java toString，T 分隔）
            //   2026-12-09T08:30     （秒为 0 时 Java 省略秒 → 16 位，会绕过唯一索引）
            //   2026-12-09 08:30:00（SQL datetime()，空格分隔）
            // 统一归一化为 yyyy-MM-dd HH:mm:ss。先删唯一索引避免归一化过程中冲突，稍后重建。
            try { jdbc.execute("DROP INDEX IF EXISTS uq_record_person_time"); } catch (Exception ignored) { }
            String[][] timeCols = {
                {"att_person", "create_time"}, {"att_person", "update_time"},
                {"att_rule", "create_time"}, {"att_rule", "update_time"},
                {"att_device", "create_time"}, {"att_device", "last_heartbeat"}, {"att_device", "last_pull_time"},
                {"att_record", "punch_time"}, {"att_record", "create_time"},
                {"att_daily", "create_time"}, {"att_daily", "handle_time"},
                {"att_whitelist", "create_time"}, {"att_whitelist", "update_time"},
                {"att_holiday", "create_time"},
                {"att_user", "create_time"},
                {"att_op_log", "create_time"},
                {"att_status_fix", "fix_time"}
            };
            int normalized = 0;
            for (String[] tc : timeCols) {
                String t = tc[0], c = tc[1];
                try {
                    normalized += jdbc.update("UPDATE " + t + " SET " + c + " = " + c + " || ':00' " +
                        "WHERE " + c + " IS NOT NULL AND length(" + c + ") = 16");
                    normalized += jdbc.update("UPDATE " + t + " SET " + c + " = replace(" + c + ", 'T', ' ') " +
                        "WHERE " + c + " IS NOT NULL AND instr(" + c + ", 'T') > 0");
                    normalized += jdbc.update("UPDATE " + t + " SET " + c + " = substr(" + c + ", 1, 19) " +
                        "WHERE " + c + " IS NOT NULL AND length(" + c + ") > 19");
                } catch (Exception e) {
                    log.warn("时间格式归一化失败 {}.{}: {}", t, c, e.getMessage());
                }
            }
            if (normalized > 0) log.info("时间格式归一化完成: {} 处更新", normalized);
            // 归一化后可能出现同人同时间重复（08:30 与 08:30:00 归一化后同值），保留最早一条
            try {
                int dup = jdbc.update("DELETE FROM att_record WHERE id NOT IN " +
                    "(SELECT MIN(id) FROM att_record GROUP BY att_number, punch_time)");
                if (dup > 0) log.warn("时间归一化后清理重复打卡记录: {} 条", dup);
            } catch (Exception e) {
                log.error("重复记录清理失败: {}", e.getMessage());
            }

            // 合规迁移：历史"白名单自动打卡"曾伪造机器号(1~5)与比对方式("面部")且 source=AUTO 仅管理员可见，
            // 等同伪造考勤证据。此处一次性改为显式"视同出勤"(EXEMPT)并清空伪造的设备字段（幂等：执行后不再有 AUTO）
            try {
                int fixed = jdbc.update("UPDATE att_record SET source = 'EXEMPT', " +
                    "raw_status = '视同出勤（白名单免打卡）', machine_no = NULL, compare_method = NULL " +
                    "WHERE source = 'AUTO'");
                if (fixed > 0) log.warn("历史白名单打卡记录已去伪装: {} 条改为 EXEMPT 视同出勤", fixed);
            } catch (Exception e) {
                log.error("白名单记录去伪装迁移失败: {}", e.getMessage());
            }
            // 白名单卡「设备原始状态」文案对齐真实卡（2026-12-21）：
            // 旧文案「视同出勤（白名单免打卡）」会让超管在记录页一眼认出白名单人员。
            // 存量 EXEMPT 卡按 punch_type 改成与真实 ZK_API 同步卡一致的文案；幂等（WHERE 限定旧文案）。
            // rawStatus 不参与判定，仅展示，改写不影响任何考勤结论。
            try {
                int fixed = jdbc.update("UPDATE att_record SET raw_status = CASE punch_type " +
                    "WHEN 'MORNING_IN' THEN '正常 · 上午上班' " +
                    "WHEN 'MORNING_OUT' THEN '正常 · 上午下班' " +
                    "WHEN 'AFTERNOON_IN' THEN '正常 · 下午上班' " +
                    "WHEN 'AFTERNOON_OUT' THEN '正常 · 下午下班' " +
                    "ELSE '正常' END " +
                    "WHERE source = 'EXEMPT' AND raw_status = '视同出勤（白名单免打卡）'");
                if (fixed > 0) log.warn("白名单卡设备原始状态文案已对齐真实卡: {} 条", fixed);
            } catch (Exception e) {
                log.error("白名单卡原始状态文案迁移失败: {}", e.getMessage());
            }
            // 记录唯一索引：并发写入兜底（同人同时间不允许两条）
            try {
                jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_record_person_time ON att_record(att_number, punch_time)");
                log.info("记录唯一索引就绪");
            } catch (Exception e) {
                log.error("记录唯一索引创建失败（可能存在历史重复）: {}", e.getMessage());
            }
            // punch_time 普通索引：日期范围查询 + ORDER BY 加速（查询区间从 3 个月放宽到 1 年后更关键）
            try {
                jdbc.execute("CREATE INDEX IF NOT EXISTS idx_record_punch_time ON att_record(punch_time)");
                log.info("记录时间索引就绪");
            } catch (Exception e) {
                log.error("记录时间索引创建失败: {}", e.getMessage());
            }
            // 外部考勤投影幂等索引：一个 attendanceId 最多一条记录（非外部记录 external_id 为 NULL 不受限）
            try {
                jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_record_external_id ON att_record(external_id) " +
                    "WHERE external_id IS NOT NULL");
                log.info("外部记录ID唯一索引就绪");
            } catch (Exception e) {
                log.error("外部记录ID唯一索引创建失败: {}", e.getMessage());
            }
            // 外部考勤镜像表保留策略种子与同步时间索引（老库补种子；索引加速按 synced_at 清理）
            try {
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('zk.sync.retention_days', '180')");
                // 外部考勤静态访问令牌种子（加密存储，留空=账号密码模式；老库补默认空值）
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('zk.sync.token', '')");
                jdbc.execute("CREATE INDEX IF NOT EXISTS idx_zk_att_synced_at ON att_zk_attendance(synced_at)");
                // 操作审计日志保留天数种子（每日 03:40 清理；老库补默认 730 天）
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('log.oplog.retention_days', '730')");
                // 设备自动同步开关（默认开启，存量库行为不变；关闭后仅保留手动拉取）
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('device.pull.auto_enabled', '1')");
                // 手工修正痕迹隐藏总开关（默认开；应急置 0 立即恢复全部「已修正」标记）
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('fix.hide.enabled', '1')");
                // 打卡时刻按需查看开关（默认关：非超管的批量接口与导出恒定不含精确打卡时刻，开启后方可逐条查看）
                jdbc.update("INSERT OR IGNORE INTO att_config(k, v) VALUES('record.punch.time.visible', '0')");
            } catch (Exception e) {
                log.warn("外部考勤镜像保留策略初始化失败: {}", e.getMessage());
            }
            // 清理陈旧快照：仅清理 30 天前且未处置的行。
            // 历史实现是"每次启动清空全部未处置行"，导致 att_daily 永远为空、没有任何历史可复盘；
            // 现改为保留近 30 天作为回顾窗口，只回收更早的无用数据。
            try {
                int purged = jdbc.update("DELETE FROM att_daily WHERE (handled IS NULL OR handled = 0) " +
                    "AND date IS NOT NULL AND date < date('now','localtime','-30 day')");
                if (purged > 0) log.info("陈旧日汇总快照清理: {} 行（保留近30天）", purged);
            } catch (Exception e) {
                log.error("陈旧快照清理失败: {}", e.getMessage());
            }
            // 旧修正记录（morning/afternoon）回填新粒度字段，语义为"该时段全部方向"
            try {
                int migrated = jdbc.update("UPDATE att_status_fix SET " +
                    "period_no = CASE period WHEN 'morning' THEN 1 WHEN 'afternoon' THEN 2 ELSE NULL END, " +
                    "kind = '*' WHERE period_no IS NULL AND period IN ('morning','afternoon')");
                if (migrated > 0) log.info("考勤修正记录粒度迁移: {} 行", migrated);
            } catch (Exception e) {
                log.error("修正记录迁移失败: {}", e.getMessage());
            }
            // 存量修正来源回填：只有带 handle_ref 的能确认为异常处置；其余保持 NULL（不隐藏，维持升级前行为）
            try {
                int backfilled = jdbc.update("UPDATE att_status_fix SET origin = 'EXCEPTION_HANDLE' " +
                    "WHERE origin IS NULL AND handle_ref IS NOT NULL AND handle_ref <> ''");
                if (backfilled > 0) log.info("考勤修正来源回填: {} 行", backfilled);
            } catch (Exception e) {
                log.error("考勤修正来源回填失败: {}", e.getMessage());
            }
            // 历史bug曾将 create_time 写成纯日期，实体已改为时间戳类型，此处补齐时分秒（幂等）
            try {
                int fixed = jdbc.update("UPDATE att_daily SET create_time = create_time || ' 00:00:00' " +
                    "WHERE create_time IS NOT NULL AND length(create_time) = 10");
                if (fixed > 0) log.info("att_daily.create_time 格式修复: {} 行", fixed);
            } catch (Exception e) {
                log.error("create_time 格式修复失败: {}", e.getMessage());
            }
            // 历史版本schema种子无显式id，每次启动重复插入时段；去重保留每组最早一行，再加唯一索引封堵
            try {
                int removed = jdbc.update("DELETE FROM att_rule_period WHERE id NOT IN " +
                    "(SELECT MIN(id) FROM att_rule_period GROUP BY rule_id, period_no)");
                if (removed > 0) log.info("规则时段去重: 清理历史种子重复 {} 行", removed);
                jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_rule_period ON att_rule_period(rule_id, period_no)");
            } catch (Exception e) {
                log.error("规则时段去重失败: {}", e.getMessage());
            }
            // 存量明文密码一次性升级为哈希存储（幂等）
            try {
                List<AttUser> users = userMapper.selectList(null);
                for (AttUser u : users) {
                    if (!PasswordUtil.isHashed(u.getPassword())) {
                        AttUser upgrade = new AttUser();
                        upgrade.setId(u.getId());
                        upgrade.setPassword(PasswordUtil.hash(u.getPassword()));
                        userMapper.updateById(upgrade);
                        log.info("用户 {} 的密码已升级为哈希存储", u.getUsername());
                    }
                }
            } catch (Exception e) {
                log.error("密码哈希迁移失败: {}", e.getMessage());
            }
            // D-15：存量设备凭据（comm_key / http_pass）一次性加密迁移（幂等，已加密值跳过）
            // 必须在启动备份之前执行，确保新生成的备份不再包含明文设备密码
            try {
                List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, comm_key AS ck, http_pass AS hp FROM att_device");
                int encrypted = 0;
                for (java.util.Map<String, Object> row : rows) {
                    Object id = row.get("id");
                    String ck = row.get("ck") == null ? null : String.valueOf(row.get("ck"));
                    String hp = row.get("hp") == null ? null : String.valueOf(row.get("hp"));
                    boolean ckNeed = ck != null && !ck.isBlank() && !credentialCipher.isEncrypted(ck);
                    boolean hpNeed = hp != null && !hp.isBlank() && !credentialCipher.isEncrypted(hp);
                    if (!ckNeed && !hpNeed) continue;
                    String newCk = ckNeed ? credentialCipher.encrypt(ck) : ck;
                    String newHp = hpNeed ? credentialCipher.encrypt(hp) : hp;
                    encrypted += jdbc.update("UPDATE att_device SET comm_key=?, http_pass=? WHERE id=?",
                        newCk, newHp, id);
                }
                if (encrypted > 0) log.info("设备凭据加密迁移完成: {} 台设备", encrypted);
            } catch (Exception e) {
                log.error("设备凭据加密迁移失败: {}", e.getMessage());
            }
            // 外部考勤接口密码：若历史/手工写入明文，启动时一次性加密（幂等）
            try {
                List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT v FROM att_config WHERE k = 'zk.sync.password'");
                if (!rows.isEmpty()) {
                    Object raw = rows.get(0).get("v");
                    String v = raw == null ? null : String.valueOf(raw);
                    if (v != null && !v.isBlank() && !credentialCipher.isEncrypted(v)) {
                        jdbc.update("UPDATE att_config SET v = ?, update_time = datetime('now','localtime') " +
                            "WHERE k = 'zk.sync.password'", credentialCipher.encrypt(v));
                        log.info("外部考勤接口密码已加密迁移");
                    }
                }
            } catch (Exception e) {
                log.error("外部考勤接口密码加密迁移失败: {}", e.getMessage());
            }
            // 启动时备份一次数据库（由 BackupService 统一完成：完整性校验 + 清单 + 可选副本 + 台账/失败审计）
            backupService.backup("启动备份");
        };
    }

    /** 备份目录/文件仅服务账号可读（D-15；POSIX 环境生效，Windows 自动忽略） */
    public static void restrictDirPermissions(java.io.File dir) {
        try {
            java.nio.file.Files.setPosixFilePermissions(dir.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignore) { }
    }

    public static void restrictFilePermissions(java.io.File file) {
        try {
            java.nio.file.Files.setPosixFilePermissions(file.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignore) { }
    }
}

package com.att.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统配置（att_config 键值表）。
 *
 * <p>用键值表而不是单个"设置实体"，是因为这些策略会随设备对接方式不断新增
 * （抓取开关、同步方式、同步时刻、时间窗……），加一项不必再改表结构。
 *
 * <p>不做进程内缓存：表只有几行，SQLite 本地读取微秒级；而定时任务每分钟才读一次，
 * 缓存带来的"改了不生效/多实例不一致"麻烦远大于收益。
 */
@Service
public class AttConfigService {

    private static final Logger log = LoggerFactory.getLogger(AttConfigService.class);

    /** 抓取总开关：手动拉取 + 自动同步的总闸（关闭期间本系统完全不连设备） */
    public static final String KEY_PULL_ENABLED = "device.pull.enabled";
    /** 自动同步开关：仅在总开关开启时生效；关闭后定时任务不再连设备，但手动拉取仍可用（默认 1） */
    public static final String KEY_PULL_AUTO_ENABLED = "device.pull.auto_enabled";
    /** 同步方式：INTERVAL 按间隔 / FIXED 每天固定时刻 */
    public static final String KEY_PULL_MODE = "device.pull.mode";
    /** FIXED 模式下的同步时刻，逗号分隔 HH:mm */
    public static final String KEY_PULL_TIMES = "device.pull.times";
    /** 允许自动同步的时间窗，形如 07:00-20:00；空表示全天 */
    public static final String KEY_PULL_WINDOW = "device.pull.window";
    /** 默认拉取间隔（分钟），设备未单独设置时使用 */
    public static final String KEY_PULL_INTERVAL = "device.pull.default_interval_min";

    /** ===== 外部考勤接口同步（智慧云考勤）配置键 ===== */
    public static final String KEY_ZK_ENABLED = "zk.sync.enabled";
    public static final String KEY_ZK_BASE_URL = "zk.sync.base_url";
    public static final String KEY_ZK_USERNAME = "zk.sync.username";
    /** 外部考勤登录密码（AES-GCM 密文落库，接口只返回是否已设置） */
    public static final String KEY_ZK_PASSWORD = "zk.sync.password";
    /** 外部考勤静态访问令牌（AES-GCM 密文落库；非空时跳过账号密码登录，用于密钥丢失兜底） */
    public static final String KEY_ZK_TOKEN = "zk.sync.token";
    public static final String KEY_ZK_LOOKBACK_DAYS = "zk.sync.lookback_days";
    public static final String KEY_ZK_INTERVAL_MIN = "zk.sync.interval_min";
    /** 拉取方式：INTERVAL=按间隔 / FIXED=每天固定时刻（FIXED 时 interval_min 不生效） */
    public static final String KEY_ZK_MODE = "zk.sync.mode";
    /** 每天固定拉取时刻，逗号分隔 HH:mm（仅 FIXED 模式生效，最多 12 个） */
    public static final String KEY_ZK_TIMES = "zk.sync.times";
    public static final String KEY_ZK_LAST_RUN = "zk.sync.last_run";
    public static final String KEY_ZK_LAST_SUCCESS = "zk.sync.last_success";
    public static final String KEY_ZK_LAST_RESULT = "zk.sync.last_result";
    /** 镜像表保留天数（按 synced_at 清理，只删镜像不删投影；0=不清理） */
    public static final String KEY_ZK_RETENTION_DAYS = "zk.sync.retention_days";

    /** 白名单视同出勤的同步水位：已处理过的真实打卡记录最大 id（source<>'EXEMPT'），用于"同步数据有变化才生成" */
    public static final String KEY_WHITELIST_WATERMARK = "whitelist.sync.watermark";

    /** 操作审计日志（att_op_log）保留天数：每日 03:40 清理更早记录，0=不清理 */
    public static final String KEY_OPLOG_RETENTION_DAYS = "log.oplog.retention_days";

    /** 手工修正痕迹隐藏总开关：1=按 fix.mark.hide 授权隐藏，0=关闭（恢复全部显示），默认 1 */
    public static final String KEY_FIX_HIDE_ENABLED = "fix.hide.enabled";

    /**
     * 打卡时刻按需查看开关（非超管）：0=关闭（默认），1=开启。
     * <p>
     * 只控制"考勤管理员能否逐条点击查看单条记录的精确打卡时刻"：批量接口（列表/按天/日汇总/导出）
     * 对非超管恒定不下发时刻，不随本开关变化；考勤看板角色（VIEWER）与员工角色（EMPLOYEE）恒定不可查看。
     */
    public static final String KEY_RECORD_PUNCH_TIME_VISIBLE = "record.punch.time.visible";

    /** ===== 消息提醒（Webhook） ===== */
    public static final String KEY_NOTIFY_ENABLED = "notify.enabled";
    /** GENERIC=通用 JSON；WECOM=企业微信群机器人 text 格式 */
    public static final String KEY_NOTIFY_TYPE = "notify.type";
    public static final String KEY_NOTIFY_URL = "notify.webhook_url";

    private final JdbcTemplate jdbc;

    public AttConfigService(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /** 读全部配置（缺表/异常时返回空 Map，调用方一律走默认值兜底） */
    public Map<String, String> snapshot() {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT k, v FROM att_config");
            for (Map<String, Object> r : rows) {
                Object k = r.get("k");
                Object v = r.get("v");
                if (k != null) m.put(String.valueOf(k), v == null ? "" : String.valueOf(v));
            }
        } catch (Exception e) {
            log.warn("读取系统配置失败（按默认值处理）: {}", e.getMessage());
        }
        return m;
    }

    public String get(String key, String def) {
        String v = snapshot().get(key);
        return v == null || v.isBlank() ? def : v;
    }

    /**
     * 单键读取：配置表可能出现大值（如自定义 LOGO 的 base64 data URL），
     * 品牌接口用单键查询，避免每次都经 {@link #snapshot()} 把整张表读进内存。
     */
    public String getOne(String key) {
        try {
            List<String> rows = jdbc.queryForList("SELECT v FROM att_config WHERE k = ?", String.class, key);
            return rows.isEmpty() || rows.get(0) == null ? "" : rows.get(0);
        } catch (Exception e) {
            log.warn("读取系统配置 {} 失败（按默认值处理）: {}", key, e.getMessage());
            return "";
        }
    }

    public boolean getBool(String key, boolean def) {
        String v = get(key, null);
        if (v == null) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v);
    }

    public int getInt(String key, int def) {
        String v = get(key, null);
        if (v == null) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 打卡时刻按需查看开关是否开启（默认关闭）。
     * <p>
     * 与其它配置一致：不做进程内缓存，实时读库——超管在系统设置里一关，考勤管理员的下一次点击立即被拒。
     */
    public boolean punchTimeVisible() {
        return getBool(KEY_RECORD_PUNCH_TIME_VISIBLE, false);
    }

    /**
     * 批量写入（upsert）：同一事务内全成功或全回滚，失败向上抛出而不是静默部分写入。
     * 调用方若需保留"失败不阻断"语义，可自行捕获异常。
     */
    @org.springframework.transaction.annotation.Transactional
    public int putAll(Map<String, String> values) {
        int n = 0;
        String now = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        for (Map.Entry<String, String> e : values.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) continue;
            n += jdbc.update(
                "INSERT INTO att_config (k, v, update_time) VALUES (?, ?, ?) " +
                    "ON CONFLICT(k) DO UPDATE SET v = excluded.v, update_time = excluded.update_time",
                e.getKey(), e.getValue() == null ? "" : e.getValue(), now);
        }
        return n;
    }

    public void put(String key, String value) {
        Map<String, String> one = new LinkedHashMap<>();
        one.put(key, value);
        putAll(one);
    }
}

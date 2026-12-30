package com.att.service;

import com.att.util.AttPullSchedule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 后台任务执行台账（att_task_run）。
 *
 * <p>为什么需要它：日终汇总、数据库备份、白名单生成等定时任务此前失败只在滚动日志里留一行
 * {@code log.error}，管理员在页面上完全无感知——等发现昨天没有汇总、备份早就失败时已经晚了。
 * 本服务把每次执行的任务名/起止/状态/摘要落库，供系统设置页「后台任务健康」展示；
 * 台账写入失败只记 warn，绝不反向影响业务任务本身。
 *
 * <p>表规模有界：每次写入时清理 30 天前记录，并只保留每个任务最近 {@value #KEEP_PER_TASK} 条。
 * 高频任务（每分钟的 4370 拉取）因此最多也只占几百行。
 */
@Service
public class TaskRunService {

    private static final Logger log = LoggerFactory.getLogger(TaskRunService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String SKIPPED = "SKIPPED";

    /** 每个任务保留最近条数（按 id 倒序） */
    static final int KEEP_PER_TASK = 500;
    /** 台账整体保留天数 */
    static final int KEEP_DAYS = 30;
    /** 审计详情/摘要最大长度 */
    static final int MAX_MESSAGE = 500;

    /**
     * 已知定时任务清单（顺序即页面展示顺序）。
     *
     * @param staleMinutes 超过该分钟数无成功/执行记录则提示超时未执行；0 表示不做超时判断
     *                     （受开关/季节/时间窗控制的季节性任务不判断超时）
     */
    public record TaskDef(String code, String name, String schedule, String desc, int staleMinutes) {}

    public static final String T_DAILY_SUMMARY = "DAILY_SUMMARY";
    public static final String T_DB_BACKUP = "DB_BACKUP";
    public static final String T_HOLIDAY_ROLLOVER = "HOLIDAY_ROLLOVER";
    public static final String T_OPLOG_PURGE = "OPLOG_PURGE";
    public static final String T_DEVICE_OFFLINE = "DEVICE_OFFLINE";
    public static final String T_WHITELIST_PUNCH = "WHITELIST_PUNCH";
    public static final String T_DEVICE_PULL = "DEVICE_PULL";

    public static final List<TaskDef> TASKS = List.of(
        new TaskDef(T_DB_BACKUP, "数据库备份", "每日 02:00", "VACUUM 在线备份并校验完整性，保留最近 14 份", 26 * 60),
        new TaskDef(T_DAILY_SUMMARY, "日终汇总", "每日 00:05", "生成前一日考勤日汇总快照（启动时自动补算缺失日期）", 26 * 60),
        new TaskDef(T_HOLIDAY_ROLLOVER, "次年节假日同步", "每日 03:20（11 月起）", "自动补齐次年国家法定节假日", 0),
        new TaskDef(T_OPLOG_PURGE, "审计日志清理", "每日 03:40", "按「审计日志保留天数」清理超期操作审计", 26 * 60),
        new TaskDef(T_DEVICE_OFFLINE, "设备离线检查", "每 30 分钟", "长时间未推送数据的设备标记为离线", 65),
        new TaskDef(T_WHITELIST_PUNCH, "白名单视同出勤", "同步数据触发 + 每日 23:30 兜底", "同步/推送/导入带来真实打卡时触发生成；每日 23:30 兜底防丢卡", 26 * 60),
        new TaskDef(T_DEVICE_PULL, "4370 设备拉取", "每分钟", "按拉取开关/时间窗/同步方式主动拉取设备流水", 0)
    );

    private final JdbcTemplate jdbc;
    private final AttConfigService configService;

    /** 可选注入：单测手工构造时为 null，不影响任务台账写入 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NotifyService notifyService;

    public TaskRunService(DataSource dataSource, AttConfigService configService) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.configService = configService;
    }

    public void success(String taskName, long startMs, String message) {
        record(taskName, startMs, SUCCESS, message);
    }

    public void failed(String taskName, long startMs, String message) {
        record(taskName, startMs, FAILED, message);
        try {
            if (notifyService != null) notifyService.sendAsync("TASK_FAIL", "定时任务失败：" + taskName, String.valueOf(message));
        } catch (Exception ignore) { /* 提醒失败不影响任务台账 */ }
    }

    public void skipped(String taskName, long startMs, String message) {
        record(taskName, startMs, SKIPPED, message);
    }

    /** 写入一条执行记录；任何异常只记 warn，不影响调用方任务 */
    public void record(String taskName, long startMs, String status, String message) {
        try {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime start = LocalDateTime.ofInstant(Instant.ofEpochMilli(startMs), ZoneId.systemDefault());
            long duration = Math.max(0L, System.currentTimeMillis() - startMs);
            jdbc.update("INSERT INTO att_task_run(task_name, start_time, end_time, duration_ms, status, message, create_time) " +
                    "VALUES(?,?,?,?,?,?,?)",
                taskName, start.format(FMT), now.format(FMT), duration, status, sanitize(message), now.format(FMT));
            // 有界清理：过期记录 + 单任务超出保留条数的旧记录
            try {
                jdbc.update("DELETE FROM att_task_run WHERE start_time < ?",
                    now.minusDays(KEEP_DAYS).format(FMT));
                jdbc.update("DELETE FROM att_task_run WHERE task_name = ? AND id NOT IN " +
                    "(SELECT id FROM att_task_run WHERE task_name = ? ORDER BY id DESC LIMIT " + KEEP_PER_TASK + ")",
                    taskName, taskName);
            } catch (Exception ignored) { /* 清理失败不影响台账写入 */ }
        } catch (Exception e) {
            log.warn("任务台账写入失败({} {}): {}", taskName, status, e.getMessage());
        }
    }

    /**
     * 任务健康快照（系统设置页「后台任务健康」使用）。
     *
     * <p>每项字段：lastStatus/lastTime/lastMessage/durationMs 为最近一次执行；
     * failStreak 为最近一次非 FAILED 之后连续失败次数；lastSuccessTime 为最近成功时间；
     * stale 表示超过该任务计划周期仍未见新的执行记录（说明调度停摆）；note 为补充说明。
     */
    public Map<String, Object> health() {
        return health(LocalDateTime.now());
    }

    /** 包内可见：便于单测注入时间 */
    Map<String, Object> health(LocalDateTime now) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskDef def : TASKS) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", def.code());
            m.put("name", def.name());
            m.put("schedule", def.schedule());
            m.put("desc", def.desc());
            m.put("lastStatus", null);
            m.put("lastTime", null);
            m.put("lastMessage", null);
            m.put("durationMs", null);
            m.put("failStreak", 0);
            m.put("lastSuccessTime", null);
            m.put("stale", false);
            m.put("note", null);
            try {
                List<Map<String, Object>> rows = jdbc.query(
                    "SELECT status, start_time, end_time, duration_ms, message FROM att_task_run " +
                        "WHERE task_name = ? ORDER BY id DESC LIMIT 50",
                    (rs, i) -> {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("status", rs.getString("status"));
                        r.put("startTime", rs.getString("start_time"));
                        r.put("endTime", rs.getString("end_time"));
                        r.put("durationMs", rs.getObject("duration_ms"));
                        r.put("message", rs.getString("message"));
                        return r;
                    }, def.code());
                int failStreak = 0;
                for (Map<String, Object> r : rows) {
                    if (FAILED.equals(r.get("status"))) failStreak++;
                    else break;
                }
                if (!rows.isEmpty()) {
                    Map<String, Object> last = rows.get(0);
                    m.put("lastStatus", last.get("status"));
                    m.put("lastTime", last.get("startTime"));
                    m.put("lastMessage", last.get("message"));
                    m.put("durationMs", last.get("durationMs"));
                }
                m.put("failStreak", failStreak);
                String lastSuccess = lastSuccessTime(def.code());
                m.put("lastSuccessTime", lastSuccess);

                // 超时未执行判断
                boolean stale = false;
                if (T_DEVICE_PULL.equals(def.code())) {
                    // 拉取任务受总开关/时间窗控制：关闭或不在窗口内不执行属预期，不算异常
                    boolean enabled = configService != null && configService.getBool(AttConfigService.KEY_PULL_ENABLED, false);
                    boolean inWindow = enabled && AttPullSchedule.inWindow(
                        configService.get(AttConfigService.KEY_PULL_WINDOW, ""), now.toLocalTime());
                    if (!enabled) m.put("note", "拉取总开关关闭，不执行");
                    else if (!inWindow) m.put("note", "当前不在同步时间窗内，不执行");
                    else stale = isStale(rows.isEmpty() ? null : (String) rows.get(0).get("startTime"), 10, now);
                } else if (T_HOLIDAY_ROLLOVER.equals(def.code())) {
                    if (now.getMonthValue() < 11) m.put("note", "每年 11 月起检查次年安排");
                } else if (def.staleMinutes() > 0) {
                    String lastRun = rows.isEmpty() ? null : (String) rows.get(0).get("startTime");
                    stale = isStale(lastRun, def.staleMinutes(), now);
                }
                m.put("stale", stale);
            } catch (Exception e) {
                // 表尚未建立等异常：返回空状态而不是让设置页整页失败
                m.put("note", "台账读取失败：" + e.getMessage());
            }
            out.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("serverTime", now.format(FMT));
        result.put("tasks", out);
        return result;
    }

    private String lastSuccessTime(String taskCode) {
        try {
            List<String> l = jdbc.query(
                "SELECT start_time FROM att_task_run WHERE task_name = ? AND status = 'SUCCESS' " +
                    "ORDER BY id DESC LIMIT 1",
                (rs, i) -> rs.getString(1), taskCode);
            return l.isEmpty() ? null : l.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isStale(String lastRunTime, int thresholdMinutes, LocalDateTime now) {
        if (lastRunTime == null || lastRunTime.isBlank() || thresholdMinutes <= 0) return false;
        try {
            LocalDateTime t = LocalDateTime.parse(lastRunTime, FMT);
            return Duration.between(t, now).toMinutes() > thresholdMinutes;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitize(String message) {
        if (message == null) return "";
        String s = message.replace('\r', ' ').replace('\n', ' ').trim();
        return s.length() > MAX_MESSAGE ? s.substring(0, MAX_MESSAGE) + "…" : s;
    }
}

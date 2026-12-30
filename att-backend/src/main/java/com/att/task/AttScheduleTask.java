package com.att.task;

import com.att.service.AttDailyService;
import com.att.service.AttDeviceService;
import com.att.service.AttConfigService;
import com.att.service.AttWhitelistService;
import com.att.service.BackupService;
import com.att.service.DevicePullDispatcher;
import com.att.service.HolidaySyncService;
import com.att.service.OpLogRetentionService;
import com.att.service.OpLogService;
import com.att.service.TaskRunService;
import com.att.service.ZK4370PullService;
import com.att.common.Result;
import com.att.util.AttPullSchedule;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 定时任务：备份 + 日终汇总 + 白名单视同出勤 + 设备检查/拉取。
 *
 * <p>每个任务执行结果都写入 att_task_run（TaskRunService），失败同时写系统审计；
 * 页面「系统设置 → 后台任务健康」可看到最近执行/最近成功/连续失败/超时未执行。
 */
@Component
public class AttScheduleTask {

    private static final Logger log = LoggerFactory.getLogger(AttScheduleTask.class);

    private final AttDailyService dailyService;
    private final AttWhitelistService whitelistService;
    private final AttDeviceService deviceService;
    private final DevicePullDispatcher pullDispatcher;
    private final AttConfigService configService;
    private final HolidaySyncService holidaySyncService;
    private final OpLogService opLogService;
    private final BackupService backupService;
    private final TaskRunService taskRunService;
    private final OpLogRetentionService opLogRetentionService;

    /** FIXED 模式已触发的时刻（"日期 时刻"），防止一轮拉取跨过分钟边界后被重复触发 */
    private final java.util.Set<String> firedFixedKeys =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    @Value("${att.device.offline-hours:24}")
    private long offlineHours;

    /** 启动补偿：检查最近 N 天缺失的日终汇总并补算（0=关闭） */
    @Value("${att.task.catchup-days:7}")
    private int catchupDays;

    public AttScheduleTask(AttDailyService dailyService, AttWhitelistService whitelistService,
                           AttDeviceService deviceService, DevicePullDispatcher pullDispatcher,
                           AttConfigService configService,
                           HolidaySyncService holidaySyncService,
                           OpLogService opLogService,
                           BackupService backupService,
                           TaskRunService taskRunService,
                           OpLogRetentionService opLogRetentionService) {
        this.dailyService = dailyService;
        this.whitelistService = whitelistService;
        this.deviceService = deviceService;
        this.pullDispatcher = pullDispatcher;
        this.configService = configService;
        this.holidaySyncService = holidaySyncService;
        this.opLogService = opLogService;
        this.backupService = backupService;
        this.taskRunService = taskRunService;
        this.opLogRetentionService = opLogRetentionService;
    }

    /**
     * 每日 02:00 —— 数据库备份（VACUUM INTO + 完整性校验 + 清单 + 可选副本目录，保留最近 14 份）
     */
    @Scheduled(cron = "0 0 2 * * ?")
    public void backupDatabase() {
        // 台账、失败审计与日志均由 BackupService 统一处理（启动备份也走同一路径）
        backupService.backup("定时备份");
    }

    /**
     * 每日 03:20 —— 跨年前自动补齐次年国家法定节假日。
     * <p>
     * 为什么需要它：节假日直接决定「当天是否应出勤」（{@code AttStatusService: if (holiday) continue}），
     * 而同步原本只有前端一个手动按钮。一旦没人点、又碰上外网不可达（政务内网/断网窗口），
     * 新的一年元旦、春节、国庆全部按工作日计算应出勤 —— 全员被判缺卡，调休上班日反倒漏算。
     * <p>
     * 只在 11 月 1 日之后动手：国务院办公厅通常 11 月才发布次年安排，更早拉必然拿不到数据、白白刷错误日志。
     * 库里该年已有记录就直接跳过，所以这条任务每天跑但通常只有第一次真正发请求。
     */
    @Scheduled(cron = "0 20 3 * * ?")
    public void holidayRolloverSync() {
        LocalDate now = LocalDate.now();
        if (now.getMonthValue() < 11) return; // 次年安排尚未发布，不必尝试

        int next = now.getYear() + 1;
        long t0 = System.currentTimeMillis();
        try {
            if (holidaySyncService.hasYear(next)) {
                taskRunService.skipped(TaskRunService.T_HOLIDAY_ROLLOVER, t0, next + " 年节假日已存在，跳过");
                return; // 已补齐
            }
            Result<HolidaySyncService.SyncResult> r = holidaySyncService.sync(next);
            if (r.getCode() != 200 || r.getData() == null) {
                // 失败要留痕：这是"明年整年判定会错"的预警，不能只写一行 warn 让日志被冲掉
                log.warn("{} 年节假日自动同步失败: {}", next, r.getMsg());
                opLogService.logSystem("HOLIDAY_SYNC_FAIL", next + " 年节假日",
                    "自动同步失败，需人工在「节假日」页点同步或导入 JSON。原因：" + r.getMsg());
                taskRunService.failed(TaskRunService.T_HOLIDAY_ROLLOVER, t0,
                    next + " 年节假日自动同步失败: " + r.getMsg());
                return;
            }
            String detail = r.getData().summary();
            log.info("{} 年节假日自动同步完成: {}", next, detail);
            opLogService.logSystem("HOLIDAY_SYNC", next + " 年节假日", detail);
            taskRunService.success(TaskRunService.T_HOLIDAY_ROLLOVER, t0, next + " 年节假日: " + detail);
        } catch (Exception e) {
            log.error("{} 年节假日自动同步异常: {}", next, e.getMessage(), e);
            opLogService.logSystem("HOLIDAY_SYNC_FAIL", next + " 年节假日", "自动同步异常：" + e.getMessage());
            taskRunService.failed(TaskRunService.T_HOLIDAY_ROLLOVER, t0,
                next + " 年节假日自动同步异常: " + e.getMessage());
        }
    }

    /**
     * 每 30 分钟 —— 长时间未推送数据的设备标记为离线（看板据此提醒漏采风险）
     */
    @Scheduled(cron = "0 */30 * * * ?")
    public void deviceOfflineCheck() {
        long t0 = System.currentTimeMillis();
        try {
            int n = deviceService.markOfflineBefore(LocalDateTime.now().minusHours(offlineHours));
            if (n > 0) log.info("设备离线检查: {} 台设备超过 {} 小时无推送，已标记离线", n, offlineHours);
            taskRunService.success(TaskRunService.T_DEVICE_OFFLINE, t0,
                "标记 " + n + " 台离线（超过 " + offlineHours + " 小时无推送）");
        } catch (Exception e) {
            log.error("设备离线检查失败: {}", e.getMessage(), e);
            taskRunService.failed(TaskRunService.T_DEVICE_OFFLINE, t0, "设备离线检查失败: " + e.getMessage());
        }
    }

    /**
     * 每日 00:05 —— 日终汇总
     */
    @Scheduled(cron = "0 5 0 * * ?")
    public void dailySummary() {
        LocalDate yesterday = LocalDate.now().minusDays(1);
        long t0 = System.currentTimeMillis();
        log.info("开始生成 {} 考勤日汇总", yesterday);
        try {
            int n = dailyService.generateDailySummary(yesterday);
            log.info("{} 考勤日汇总完成（{} 人）", yesterday, n);
            taskRunService.success(TaskRunService.T_DAILY_SUMMARY, t0,
                yesterday + " 日汇总完成，写入 " + n + " 人" + (n == 0 ? "（休息日或当日无打卡）" : ""));
        } catch (Exception e) {
            log.error("日终汇总失败: {}", e.getMessage(), e);
            String msg = yesterday + " 日汇总失败: " + e.getMessage();
            taskRunService.failed(TaskRunService.T_DAILY_SUMMARY, t0, msg);
            opLogService.logSystem("TASK_FAIL", "日终汇总", msg + "（可在「日汇总」页手动重新生成）");
        }
    }

    /**
     * 每日 03:40 —— 审计日志按保留天数清理（0=不清理；清理到数据时先写汇总审计）。
     */
    @Scheduled(cron = "0 40 3 * * ?")
    public void purgeOpLog() {
        try {
            opLogRetentionService.purge();
        } catch (Exception e) {
            log.error("审计日志清理任务异常: {}", e.getMessage(), e);
        }
    }

    /**
     * 启动补偿：服务若在 00:05 未运行/重启/崩溃，昨天及更早的日汇总会缺失。
     * 启动后在守护线程中检查最近 catchupDays 天并补算（幂等；不阻塞启动，也不拖慢首个请求）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void catchUpOnStartup() {
        if (catchupDays <= 0) return;
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                List<LocalDate> fixed = dailyService.catchUpMissingDaily(catchupDays);
                if (!fixed.isEmpty()) {
                    String detail = "启动补偿补算 " + fixed.size() + " 天: " + fixed;
                    taskRunService.success(TaskRunService.T_DAILY_SUMMARY, t0, detail);
                    opLogService.logSystem("TASK_CATCHUP", "日终汇总", detail);
                }
            } catch (Exception e) {
                log.error("启动补算日汇总失败: {}", e.getMessage(), e);
                String msg = "启动补偿失败: " + e.getMessage();
                taskRunService.failed(TaskRunService.T_DAILY_SUMMARY, t0, msg);
                opLogService.logSystem("TASK_FAIL", "日终汇总补偿", msg);
            }
        }, "daily-summary-catchup");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 每日 23:30 —— 白名单视同出勤【日终兜底】（幂等）
     * <p>
     * 常规生成由 {@code WhitelistTriggerService} 在同步/推送/导入带来真实打卡后触发，白名单卡与同步数据同批次出现。
     * 本任务仅在当天已有真实同步打卡时兜底（如同步在窗口关闭前到达、服务重启导致触发丢失）；
     * 同步全天失效时全员都无真实数据，白名单若单独生成会暴露身份，故跳过。
     * 只生成"签到窗已结束"的时段，可安全重复执行。
     */
    @Scheduled(cron = "0 30 23 * * ?")
    public void whitelistAutoPunch() {
        LocalDate today = LocalDate.now();
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> r = whitelistService.autoPunchDailyFallback(today);
            if (Boolean.TRUE.equals(r.get("noRealData"))) {
                taskRunService.skipped(TaskRunService.T_WHITELIST_PUNCH, t0,
                    today + " 当天无真实同步打卡，跳过日终兜底避免白名单冒头");
                return;
            }
            if (Boolean.TRUE.equals(r.get("holiday"))) {
                taskRunService.skipped(TaskRunService.T_WHITELIST_PUNCH, t0, today + " 休息日跳过");
                return;   // 休息日静默跳过，避免每天刷一条"跳过"日志
            }
            int created = ((Number) r.getOrDefault("created", 0)).intValue();
            if (created > 0) {
                log.info("白名单视同出勤日终兜底生成: {} 生成 {} 条, 已有打卡跳过 {} 条, 未到时间 {} 条",
                    today, created, r.get("skipped"), r.get("pending"));
            }
            taskRunService.success(TaskRunService.T_WHITELIST_PUNCH, t0,
                "日终兜底 " + today + " 生成 " + created + " 条，已有打卡跳过 " + r.get("skipped") + " 条，未到时间 " + r.get("pending") + " 条");
        } catch (Exception e) {
            log.error("白名单视同出勤日终兜底失败: {}", e.getMessage(), e);
            taskRunService.failed(TaskRunService.T_WHITELIST_PUNCH, t0, "白名单视同出勤日终兜底失败: " + e.getMessage());
        }
    }

    /**
     * 每分钟检查一次 4370 拉取设备。
     *
     * <p>四道闸门按顺序判定，任一道不过就完全不去连设备（这点很重要：中控设备被任一台终端
     * 抓取后，其他终端可能读不到历史流水，所以"不该抓的时候连都别连"）：
     * <ol>
     *   <li>抓取总开关 {@code device.pull.enabled}（手动+自动的总闸）；</li>
     *   <li>自动同步开关 {@code device.pull.auto_enabled}（关闭时仍可手动拉取，仅停定时任务）；</li>
     *   <li>允许同步的时间窗 {@code device.pull.window}（空=全天）；</li>
     *   <li>同步方式 {@code device.pull.mode}：INTERVAL 按每台设备间隔；FIXED 只在配置的时刻整点触发一次。</li>
     * </ol>
     * 最后仍由每台设备的到期判定与设备级开关决定具体拉哪几台。
     */
    @Scheduled(cron = "0 * * * * ?")
    public void pull4370Devices() {
        long t0 = 0L;
        try {
            java.util.Map<String, String> cfg = configService.snapshot();
            if (!truthy(cfg.get(AttConfigService.KEY_PULL_ENABLED))) {
                return; // 抓取总开关关闭：静默跳过，不刷日志
            }
            String autoRaw = cfg.get(AttConfigService.KEY_PULL_AUTO_ENABLED);
            if (autoRaw != null && !truthy(autoRaw)) {
                return; // 自动同步开关关闭：本轮不连设备（手动拉取仍可用），静默跳过
            }
            LocalDateTime now = LocalDateTime.now();
            if (!AttPullSchedule.inWindow(cfg.get(AttConfigService.KEY_PULL_WINDOW), now.toLocalTime())) {
                return;
            }
            String mode = cfg.getOrDefault(AttConfigService.KEY_PULL_MODE, AttPullSchedule.MODE_INTERVAL);
            String trigger = "间隔";
            if (AttPullSchedule.MODE_FIXED.equalsIgnoreCase(mode)) {
                java.util.List<java.time.LocalTime> times =
                    AttPullSchedule.parseTimes(cfg.get(AttConfigService.KEY_PULL_TIMES));
                java.time.LocalTime hit = AttPullSchedule.hitFixedTime(times, now);
                if (hit == null) return;
                String key = AttPullSchedule.fireKey(now, hit);
                if (!firedFixedKeys.add(key)) return; // 该时刻本轮已触发
                pruneFiredKeys(now);
                trigger = "固定时刻 " + hit;
            }

            t0 = System.currentTimeMillis();
            java.util.List<ZK4370PullService.DevicePullSummary> results = pullDispatcher.pullAllDue();
            if (!results.isEmpty()) {
                int saved = 0, failed = 0;
                for (ZK4370PullService.DevicePullSummary s : results) {
                    saved += s.saved;
                    if (!s.online) failed++;
                }
                log.info("4370 定时拉取({}): {} 台设备 saved={} failed={}", trigger, results.size(), saved, failed);
                if (failed > 0) {
                    for (ZK4370PullService.DevicePullSummary s : results) {
                        if (!s.online) log.warn("  离线设备 {} ({})", s.ip, s.message);
                    }
                }
                taskRunService.success(TaskRunService.T_DEVICE_PULL, t0,
                    "(" + trigger + ") " + results.size() + " 台设备 saved=" + saved + " 离线=" + failed);
            } else {
                taskRunService.success(TaskRunService.T_DEVICE_PULL, t0, "(" + trigger + ") 无到期设备");
            }
        } catch (Exception e) {
            log.error("4370 定时拉取失败: {}", e.getMessage());
            long start = t0 == 0L ? System.currentTimeMillis() : t0;
            taskRunService.failed(TaskRunService.T_DEVICE_PULL, start, "4370 定时拉取失败: " + e.getMessage());
        }
    }

    /** 只保留当天的触发标记，避免长期运行后集合无限增长 */
    private void pruneFiredKeys(LocalDateTime now) {
        String today = now.toLocalDate().toString();
        firedFixedKeys.removeIf(k -> !k.startsWith(today));
    }

    private static boolean truthy(String v) {
        return v != null && ("1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v));
    }
}

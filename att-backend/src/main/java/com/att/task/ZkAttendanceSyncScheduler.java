package com.att.task;

import com.att.service.AttConfigService;
import com.att.service.ZkAttendanceSyncService;
import com.att.util.AttPullSchedule;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 外部考勤同步独立调度器。
 * <p>
 * 为什么用独立守护线程而不是 Spring @Scheduled：外部 HTTP 请求最长可阻塞 60s，
 * 复用全局调度线程池会拖慢设备拉取、日终汇总、数据库备份；独立单线程彼此隔离。
 * <p>
 * 触发规则：
 * <ul>
 *   <li>每 30s 检查一次配置，开关关闭时只更新基准时间、不发任何请求；</li>
 *   <li>开关开启且距离上次触发已满 intervalMin 分钟才执行；</li>
 *   <li>启动时若已开启，首轮在调度器首次检查（约 30s）时执行；</li>
 *   <li>关闭期间每次检查都刷新基准时间，因此从关闭改为开启后需等待一个完整间隔，
 *       不会刚开启就与用户的手动「立即同步」并发；</li>
 *   <li>FIXED 模式启动后首次检查时，若服务重启跨过了当天已配置的固定时点，补跑最近一个
 *       （同步按天窗口且幂等，补一次即可覆盖当天数据），避免到点不抓且当天不补；</li>
 *   <li>多实例部署时只能在一个实例开启同步开关，或改由外部调度平台单点触发。</li>
 * </ul>
 */
@Component
public class ZkAttendanceSyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(ZkAttendanceSyncScheduler.class);
    private static final long TICK_SECONDS = 30L;

    private final AttConfigService configService;
    private final ZkAttendanceSyncService syncService;
    private ScheduledExecutorService executor;
    private volatile long lastTriggerMs = 0L;

    /** FIXED 模式已触发的时刻（"日期 时刻"），避免 30 秒轮询在同一分钟内重复触发 */
    private final java.util.Set<String> firedFixedKeys =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    /** 启动后是否已做过 FIXED 错过时点补跑检查（只做一次） */
    private volatile boolean fixedCatchupChecked = false;
    private static final DateTimeFormatter NEXT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public ZkAttendanceSyncScheduler(AttConfigService configService, ZkAttendanceSyncService syncService) {
        this.configService = configService;
        this.syncService = syncService;
    }

    @PostConstruct
    public void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "zk-attendance-sync");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::safeTick, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        log.info("外部考勤同步调度器已启动（每 {}s 检查配置，按配置间隔触发）", TICK_SECONDS);
    }

    @PreDestroy
    public void destroy() {
        if (executor != null) {
            executor.shutdownNow();
            log.info("外部考勤同步调度器已停止");
        }
    }

    private void safeTick() {
        try {
            tick(System.currentTimeMillis());
        } catch (Throwable e) {
            // 定时线程里的异常不能外抛，否则后续调度会停止
            log.error("外部考勤定时检查异常（已忽略）: {}", e.getMessage(), e);
        }
    }

    /**
     * 下一次自动同步预计时间（用于页面倒计时/顶栏提示）。关闭中返回空串。
     * FIXED 模式：返回下一个定时时点（今天剩余时刻，否则明天第一个）；未配置时刻返回空串。
     * INTERVAL 模式：按上次触发时间 + 间隔估算；尚未触发过按首次检查约 30 秒内估算。
     */
    public String nextRunAt() {
        Map<String, String> cfg = configService.snapshot();
        if (!truthy(cfg.get(AttConfigService.KEY_ZK_ENABLED))) return "";
        if (isFixedMode(cfg)) {
            List<LocalTime> times = AttPullSchedule.parseTimes(cfg.get(AttConfigService.KEY_ZK_TIMES));
            if (times.isEmpty()) return "";
            LocalDateTime now = LocalDateTime.now();
            for (int day = 0; day <= 1; day++) {
                for (LocalTime t : times) {
                    LocalDateTime candidate = now.toLocalDate().plusDays(day).atTime(t);
                    if (candidate.isAfter(now)) return candidate.format(NEXT_FMT);
                }
            }
            return "";
        }
        int interval = parseIntDefault(cfg.get(AttConfigService.KEY_ZK_INTERVAL_MIN),
            com.att.util.ZkSyncValidator.DEFAULT_INTERVAL_MIN);
        interval = Math.min(Math.max(interval, 1), com.att.util.ZkSyncValidator.MAX_INTERVAL_MIN);
        long now = System.currentTimeMillis();
        long base = lastTriggerMs > 0L ? lastTriggerMs : now;
        long next = base + interval * 60_000L;
        if (lastTriggerMs == 0L) next = now + TICK_SECONDS * 1000L;
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(next), ZoneId.systemDefault()).format(NEXT_FMT);
    }

    private static boolean isFixedMode(Map<String, String> cfg) {
        return AttPullSchedule.MODE_FIXED.equalsIgnoreCase(cfg.get(AttConfigService.KEY_ZK_MODE));
    }

    /** 单次检查（包内可见便于单测注入时间） */
    void tick(long nowMs) {
        Map<String, String> cfg = configService.snapshot();
        if (!truthy(cfg.get(AttConfigService.KEY_ZK_ENABLED))) {
            lastTriggerMs = nowMs;
            return;
        }
        // FIXED 模式：只在每天配置的时点触发，interval 完全不生效
        if (isFixedMode(cfg)) {
            lastTriggerMs = nowMs; // 切回 INTERVAL 时需等待完整间隔，而非立即触发
            List<LocalTime> times = AttPullSchedule.parseTimes(cfg.get(AttConfigService.KEY_ZK_TIMES));
            if (times.isEmpty()) return;
            LocalDateTime now = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault());
            // 启动后首次 FIXED 检查：若重启跨过了当天已配置的固定时点，补跑最近一个；
            // 同步按天窗口拉取且幂等，补一次即可覆盖当天数据，后续时点仍按正常时刻触发。
            if (!fixedCatchupChecked) {
                fixedCatchupChecked = true;
                LocalTime cur = now.toLocalTime().withSecond(0).withNano(0);
                LocalTime missed = null;
                for (LocalTime t : times) {
                    if (t.isBefore(cur)) missed = t;
                }
                if (missed != null) {
                    pruneFixedKeys(now);
                    firedFixedKeys.add(AttPullSchedule.fireKey(now, missed));
                    log.info("外部考勤定时同步启动补跑: 服务重启跨过当天固定时刻 {}，补跑最近一次", missed);
                    syncService.syncScheduled();
                    return;
                }
            }
            LocalTime hit = AttPullSchedule.hitFixedTime(times, now);
            if (hit == null) return;
            String key = AttPullSchedule.fireKey(now, hit);
            if (!firedFixedKeys.add(key)) return; // 该时刻本轮已触发
            pruneFixedKeys(now);
            syncService.syncScheduled();
            return;
        }
        int interval = parseIntDefault(cfg.get(AttConfigService.KEY_ZK_INTERVAL_MIN),
            com.att.util.ZkSyncValidator.DEFAULT_INTERVAL_MIN);
        interval = Math.min(Math.max(interval, 1), com.att.util.ZkSyncValidator.MAX_INTERVAL_MIN);
        long intervalMs = interval * 60_000L;
        if (lastTriggerMs == 0L) {
            // 调度器启动后首次检查即已启用：立即执行首轮（与上传包 initialDelay=30s 一致）
            lastTriggerMs = nowMs;
            fixedCatchupChecked = true; // 已从 INTERVAL 首轮跑过，切 FIXED 时不再补跑过去时刻
            syncService.syncScheduled();
            return;
        }
        if (nowMs - lastTriggerMs < intervalMs) return;
        lastTriggerMs = nowMs;
        syncService.syncScheduled();
    }

    /** 只保留当天的触发标记，避免长期运行后集合无限增长 */
    private void pruneFixedKeys(LocalDateTime now) {
        String today = now.toLocalDate().toString();
        firedFixedKeys.removeIf(k -> !k.startsWith(today));
    }

    private static boolean truthy(String v) {
        return v != null && ("1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v));
    }

    private static int parseIntDefault(String v, int def) {
        if (v == null || v.isBlank()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

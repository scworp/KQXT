package com.att.service;

import com.att.mapper.AttRecordMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 白名单视同出勤的"同步数据开关"触发服务（2026-12-21 改）。
 * <p>
 * 背景：白名单卡原本由本地定时任务每小时无条件生成，外部同步尚未落地时白名单就已"有数据"，
 * 考勤管理员可据此反推谁在白名单。改为：**只有数据库里出现了新的真实打卡数据**（同步/推送/导入，
 * source 非 EXEMPT），才触发生成白名单卡，让白名单卡与同步数据同批次出现。
 * <p>
 * 判定方式（水位）：{@code att_record} 中非 EXEMPT 记录的最大 id 即"同步数据进水口"；
 * 与 {@code att_config#whitelist.sync.watermark} 比较，更大说明有变化。
 * <ul>
 *   <li>事件触发：整轮同步/推送/导入成功后调用 {@link #onSyncDataArrived()}，事务内则在提交后触发，
 *       2 秒防抖合并（一次拉取几百条只生成一次）；批次完成时刻作为窗口时间闸门，白名单卡只在该批真实卡之后落库；</li>
 *   <li>周期兜底：每 5 分钟检查一次水位。每次事件触发后水位无条件推进到本批最大 id，
 *       因此周期检查只在"有新真实同步但事件触发丢失（如服务重启）"时生效，不会空转抢跑；</li>
 *   <li>日终兜底：{@code AttScheduleTask#whitelistAutoPunch} 每日 23:30 仅在当天已有真实同步打卡时兜底，
 *       防同步失效时白名单单独冒头。</li>
 * </ul>
 * 幂等性由 {@link AttWhitelistService#autoPunchForDate} 保证（只生成已结束窗口、已有打卡跳过）。
 */
@Service
public class WhitelistTriggerService {

    private static final Logger log = LoggerFactory.getLogger(WhitelistTriggerService.class);

    /** 防抖窗口：同步/推送通常是批量连续写入，合并成一次生成 */
    static final long DEBOUNCE_MS = 2000L;

    private final AttWhitelistService whitelistService;
    private final AttRecordMapper recordMapper;
    private final AttConfigService configService;
    private final TaskRunService taskRunService;

    private final AtomicBoolean scheduled = new AtomicBoolean(false);
    /** 防抖窗口内最近一次同步批次完成时刻，作为窗口结束时刻上限 */
    private final AtomicReference<LocalDateTime> pendingBatchEnd = new AtomicReference<>();
    private final Object runLock = new Object();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "whitelist-trigger");
        t.setDaemon(true);
        return t;
    });

    public WhitelistTriggerService(AttWhitelistService whitelistService,
                                   AttRecordMapper recordMapper,
                                   AttConfigService configService,
                                   TaskRunService taskRunService) {
        this.whitelistService = whitelistService;
        this.recordMapper = recordMapper;
        this.configService = configService;
        this.taskRunService = taskRunService;
    }

    /**
     * 同步/推送/导入写入真实打卡后调用。
     * 事务内（receiveWebhook / manualImport）会登记到 afterCommit，待提交后再触发，避免读到未提交数据与写锁竞争。
     */
    public void onSyncDataArrived() {
        onSyncDataArrived(LocalDateTime.now());
    }

    /**
     * 整轮同步完成后调用，携带本批完成时刻（窗口时间闸门）。
     */
    public void onSyncDataArrived(LocalDateTime batchEnd) {
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        scheduleRun(batchEnd);
                    }
                });
            } else {
                scheduleRun(batchEnd);
            }
        } catch (Exception e) {
            log.warn("注册白名单同步触发失败（不影响主流程）: {}", e.getMessage());
        }
    }

    private void scheduleRun(LocalDateTime batchEnd) {
        LocalDateTime mark = batchEnd != null ? batchEnd : LocalDateTime.now();
        if (!scheduled.compareAndSet(false, true)) {
            pendingBatchEnd.set(mark); // 合并防抖，保留最近一次批次完成时刻
            return;
        }
        pendingBatchEnd.set(mark);
        try {
            scheduler.schedule(() -> {
                scheduled.set(false);
                LocalDateTime end = pendingBatchEnd.getAndSet(null);
                runIfChanged(end);
            }, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            scheduled.set(false);
            pendingBatchEnd.set(null);
            log.warn("调度白名单同步触发失败: {}", e.getMessage());
        }
    }

    /**
     * 每 5 分钟兜底检查水位。
     * 正常情况下事件触发已生成；这里覆盖两类情况：窗口未结束时同步先到、窗口关闭后需要补生成；
     * 以及服务重启导致内存防抖任务丢失。
     */
    @Scheduled(cron = "0 */5 * * * ?")
    public void periodicCheck() {
        runIfChanged();
    }

    /**
     * 水位判定 + 触发生成。
     * 每次有新的真实同步数据就无条件推进水位（不再被 pending 卡住），
     * 未结束的窗口留待该窗口结束后的下一批同步触发补生成，确保白名单永远不早于真实同步出现。
     */
    public void runIfChanged() {
        runIfChanged(LocalDateTime.now());
    }

    public void runIfChanged(LocalDateTime batchEnd) {
        synchronized (runLock) {
            try {
                long maxId = recordMapper.maxNonExemptId();
                long watermark = parseLong(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0"));
                if (maxId <= watermark) return; // 没有新的真实打卡数据 → 不生成（关闭开关）

                long t0 = System.currentTimeMillis();
                Map<String, Object> r = whitelistService.autoPunchForDate(LocalDate.now(), null, true, batchEnd);
                if (Boolean.TRUE.equals(r.get("holiday"))) {
                    markWatermark(maxId); // 休息日不生成，水位推进避免周期空转
                    return;
                }
                int created = intVal(r.get("created"));
                int pending = intVal(r.get("pending"));
                if (created > 0) {
                    log.info("同步数据触发白名单视同出勤: 生成 {} 条, 已有跳过 {} 条, 未到时间 {} 条",
                        created, r.get("skipped"), pending);
                    try {
                        taskRunService.success(TaskRunService.T_WHITELIST_PUNCH, t0,
                            "同步数据触发: 生成 " + created + " 条，已有跳过 " + r.get("skipped")
                                + " 条，未到时间 " + pending + " 条");
                    } catch (Exception ignore) { /* 台账失败不影响生成 */ }
                }
                // 水位按批次推进：即使仍有未结束窗口，也不让 5 分钟周期空转抢跑
                markWatermark(maxId);
            } catch (Exception e) {
                log.warn("同步数据触发白名单生成失败: {}", e.getMessage());
            }
        }
    }

    private void markWatermark(long maxId) {
        try {
            Map<String, String> values = new LinkedHashMap<>();
            values.put(AttConfigService.KEY_WHITELIST_WATERMARK, String.valueOf(maxId));
            configService.putAll(values);
        } catch (Exception e) {
            log.warn("写入白名单同步水位失败: {}", e.getMessage());
        }
    }

    private static long parseLong(String v) {
        if (v == null || v.isBlank()) return 0L;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static int intVal(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }
}

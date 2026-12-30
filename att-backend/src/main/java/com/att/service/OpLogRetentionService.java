package com.att.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 操作审计日志保留清理（att_op_log 只增不删会让库与备份持续膨胀、审计页查询变慢）。
 *
 * <p>保留天数由系统设置页配置（att_config: {@code log.oplog.retention_days}，默认 730 天，0=不清理）。
 * 每日 03:40 清理一次；清理到数据时先写一条 {@code OPLOG_PURGE} 汇总审计，保证"删审计这件事本身也留痕"。
 */
@Service
public class OpLogRetentionService {

    private static final Logger log = LoggerFactory.getLogger(OpLogRetentionService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final int DEFAULT_DAYS = 730;
    public static final int MAX_DAYS = 3650;

    private final JdbcTemplate jdbc;
    private final AttConfigService configService;
    private final OpLogService opLogService;
    private final TaskRunService taskRunService;

    public OpLogRetentionService(DataSource dataSource, AttConfigService configService,
                                 OpLogService opLogService, TaskRunService taskRunService) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.configService = configService;
        this.opLogService = opLogService;
        this.taskRunService = taskRunService;
    }

    public Map<String, Object> purge() {
        return purge(LocalDateTime.now());
    }

    /** 包内可见：便于单测注入当前时间 */
    Map<String, Object> purge(LocalDateTime now) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        int days = configService.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, DEFAULT_DAYS);
        if (days < 0) days = 0;
        if (days > MAX_DAYS) days = MAX_DAYS;
        out.put("retentionDays", days);
        if (days == 0) {
            out.put("ok", true);
            out.put("skipped", true);
            out.put("deleted", 0);
            taskRunService.skipped(TaskRunService.T_OPLOG_PURGE, t0, "保留天数=0（不清理），跳过");
            return out;
        }
        String cutoff = now.minusDays(days).format(FMT);
        out.put("cutoff", cutoff);
        try {
            int deleted = jdbc.update("DELETE FROM att_op_log WHERE create_time IS NOT NULL AND create_time < ?", cutoff);
            out.put("ok", true);
            out.put("skipped", false);
            out.put("deleted", deleted);
            if (deleted > 0) {
                opLogService.logSystem("OPLOG_PURGE", "操作审计日志",
                    "按保留 " + days + " 天清理 " + deleted + " 条（" + cutoff + " 之前）");
            }
            taskRunService.success(TaskRunService.T_OPLOG_PURGE, t0,
                "保留 " + days + " 天，清理 " + deleted + " 条（" + cutoff + " 之前）");
            log.info("审计日志清理完成: 保留 {} 天, 清理 {} 条 (早于 {})", days, deleted, cutoff);
        } catch (Exception e) {
            String msg = "清理失败: " + e.getMessage();
            out.put("ok", false);
            out.put("error", msg);
            taskRunService.failed(TaskRunService.T_OPLOG_PURGE, t0, msg);
            log.error("审计日志清理失败: {}", e.getMessage(), e);
        }
        return out;
    }
}

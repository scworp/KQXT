package com.att.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 操作审计日志保留清理：超期删除、0=不清理、清理前留汇总审计、失败不抛并记录台账 */
class OpLogRetentionServiceTest {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @TempDir
    Path tmp;
    private JdbcTemplate jdbc;
    private AttConfigService cfg;
    private OpLogService opLog;
    private TaskRunService taskRun;
    private DriverManagerDataSource ds;

    @BeforeEach
    void setUp() {
        ds = new DriverManagerDataSource(
            "jdbc:sqlite:" + tmp.resolve("oplog.db").toAbsolutePath().toString().replace('\\', '/'));
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE att_op_log (id INTEGER PRIMARY KEY AUTOINCREMENT, action TEXT, create_time TEXT)");
        cfg = mock(AttConfigService.class);
        opLog = mock(OpLogService.class);
        taskRun = mock(TaskRunService.class);
    }

    @Test
    @DisplayName("按保留天数删除超期记录，保留近期记录，并写 OPLOG_PURGE 汇总审计")
    void purgeDeletesOnlyExpired() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 17, 3, 40, 0);
        insert("OLD", now.minusDays(800));
        insert("OLD", now.minusDays(731));
        insert("OLD", now.minusDays(730));   // 恰好 730 天：不删（条件为严格早于截止点）
        insert("NEW", now.minusDays(10));
        insert("NEW", now);
        when(cfg.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, 730)).thenReturn(730);

        OpLogRetentionService svc = new OpLogRetentionService(ds, cfg, opLog, taskRun);
        Map<String, Object> r = svc.purge(now);

        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(2, r.get("deleted"));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM att_op_log", Integer.class));
        // 恰好满 730 天的那条不在「早于截止点」范围内，应保留
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM att_op_log WHERE action='OLD'", Integer.class));
        verify(opLog).logSystem(eq("OPLOG_PURGE"), eq("操作审计日志"), contains("730"));
        verify(taskRun).success(eq(TaskRunService.T_OPLOG_PURGE), anyLong(), contains("清理 2 条"));
    }

    @Test
    @DisplayName("保留天数=0：不删除任何记录，台账记 SKIPPED，不写清理审计")
    void zeroDaysSkips() {
        insert("OLD", LocalDateTime.now().minusDays(5000));
        when(cfg.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, 730)).thenReturn(0);
        OpLogRetentionService svc = new OpLogRetentionService(ds, cfg, opLog, taskRun);

        Map<String, Object> r = svc.purge();
        assertEquals(Boolean.TRUE, r.get("skipped"));
        assertEquals(0, r.get("deleted"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM att_op_log", Integer.class));
        verify(taskRun).skipped(eq(TaskRunService.T_OPLOG_PURGE), anyLong(), contains("不清理"));
        verifyNoInteractions(opLog);
    }

    @Test
    @DisplayName("清理异常（表缺失）：不抛出，返回 ok=false 并记失败台账")
    void failureRecorded() {
        LocalDateTime now = LocalDateTime.now();
        jdbc.execute("DROP TABLE att_op_log");
        when(cfg.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, 730)).thenReturn(365);
        OpLogRetentionService svc = new OpLogRetentionService(ds, cfg, opLog, taskRun);

        Map<String, Object> r = assertDoesNotThrow(() -> svc.purge(now));
        assertEquals(Boolean.FALSE, r.get("ok"));
        assertNotNull(r.get("error"));
        verify(taskRun).failed(eq(TaskRunService.T_OPLOG_PURGE), anyLong(), contains("清理失败"));
    }

    private void insert(String action, LocalDateTime time) {
        jdbc.update("INSERT INTO att_op_log(action, create_time) VALUES(?,?)", action, time.format(FMT));
    }
}

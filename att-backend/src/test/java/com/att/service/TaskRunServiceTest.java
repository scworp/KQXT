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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 后台任务台账：写入、连续失败统计、超时未执行判断与有界清理 */
class TaskRunServiceTest {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @TempDir
    Path tmp;
    private JdbcTemplate jdbc;
    private AttConfigService cfg;
    private TaskRunService svc;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
            "jdbc:sqlite:" + tmp.resolve("taskrun.db").toAbsolutePath().toString().replace('\\', '/'));
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE att_task_run (id INTEGER PRIMARY KEY AUTOINCREMENT, task_name TEXT NOT NULL, " +
            "start_time TEXT NOT NULL, end_time TEXT, duration_ms INTEGER, status TEXT NOT NULL, message TEXT, " +
            "create_time TEXT DEFAULT (datetime('now','localtime')))");
        cfg = mock(AttConfigService.class);
        when(cfg.getBool(AttConfigService.KEY_PULL_ENABLED, false)).thenReturn(false);
        when(cfg.get(AttConfigService.KEY_PULL_WINDOW, "")).thenReturn("");
        svc = new TaskRunService(ds, cfg);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> task(Map<String, Object> health, String code) {
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) health.get("tasks");
        return tasks.stream().filter(t -> code.equals(t.get("code"))).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("成功/失败写入台账，连续失败次数与最近成功时间统计正确")
    void recordsAndHealth() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 17, 8, 0, 0);
        long base = now.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        svc.success(TaskRunService.T_DB_BACKUP, base - 1200, "备份 成功");
        svc.failed(TaskRunService.T_DAILY_SUMMARY, base - 3000, "第一次失败");
        svc.failed(TaskRunService.T_DAILY_SUMMARY, base - 1000, "第二次失败");

        Map<String, Object> health = svc.health(now);
        assertEquals(TaskRunService.TASKS.size(), ((List<?>) health.get("tasks")).size());

        Map<String, Object> backup = task(health, TaskRunService.T_DB_BACKUP);
        assertEquals("SUCCESS", backup.get("lastStatus"));
        assertEquals(0, backup.get("failStreak"));
        assertNotNull(backup.get("lastSuccessTime"));
        assertEquals(false, backup.get("stale"));
        assertEquals("备份 成功", backup.get("lastMessage"));

        Map<String, Object> daily = task(health, TaskRunService.T_DAILY_SUMMARY);
        assertEquals("FAILED", daily.get("lastStatus"));
        assertEquals(2, daily.get("failStreak"));
        assertEquals("第二次失败", daily.get("lastMessage"));
        assertNull(daily.get("lastSuccessTime"));
    }

    @Test
    @DisplayName("超过计划周期无执行记录标记 stale；拉取任务受总开关控制时不误报")
    void staleAndPullSwitch() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 17, 8, 0, 0);
        String old = now.minusHours(27).format(FMT);
        jdbc.update("INSERT INTO att_task_run(task_name, start_time, status, message) VALUES(?,?,?,?)",
            TaskRunService.T_DAILY_SUMMARY, old, "SUCCESS", "旧执行");
        jdbc.update("INSERT INTO att_task_run(task_name, start_time, status, message) VALUES(?,?,?,?)",
            TaskRunService.T_WHITELIST_PUNCH, now.minusMinutes(20).format(FMT), "SUCCESS", "刚执行");

        Map<String, Object> health = svc.health(now);
        assertEquals(true, task(health, TaskRunService.T_DAILY_SUMMARY).get("stale"));
        assertEquals(false, task(health, TaskRunService.T_WHITELIST_PUNCH).get("stale"));

        // 拉取总开关关闭：即使长时间无记录也不算超时，并给出说明
        Map<String, Object> pull = task(health, TaskRunService.T_DEVICE_PULL);
        assertEquals(false, pull.get("stale"));
        assertEquals("拉取总开关关闭，不执行", pull.get("note"));
    }

    @Test
    @DisplayName("单任务仅保留最近 500 条，超出自动清理旧记录")
    void pruneKeepsBounded() {
        String t = LocalDateTime.now().minusMinutes(5).format(FMT);
        java.util.List<Object[]> batch = new java.util.ArrayList<>();
        for (int i = 0; i < 505; i++) {
            batch.add(new Object[]{TaskRunService.T_DEVICE_OFFLINE, t, "SUCCESS", "row-" + i});
        }
        jdbc.batchUpdate("INSERT INTO att_task_run(task_name, start_time, status, message) VALUES(?,?,?,?)", batch);

        svc.success(TaskRunService.T_DEVICE_OFFLINE, System.currentTimeMillis(), "最新");
        Integer cnt = jdbc.queryForObject(
            "SELECT COUNT(*) FROM att_task_run WHERE task_name=?", Integer.class, TaskRunService.T_DEVICE_OFFLINE);
        assertEquals(TaskRunService.KEEP_PER_TASK, cnt);
        String latest = jdbc.queryForObject(
            "SELECT message FROM att_task_run WHERE task_name=? ORDER BY id DESC LIMIT 1", String.class,
            TaskRunService.T_DEVICE_OFFLINE);
        assertEquals("最新", latest);
    }

    @Test
    @DisplayName("超长消息截断、换行替换为空格；台账表缺失时写入不抛异常")
    void sanitizeAndFaultTolerance() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 800; i++) sb.append('x');
        sb.append("\n第二行");
        svc.success(TaskRunService.T_OPLOG_PURGE, System.currentTimeMillis(), sb.toString());
        String msg = jdbc.queryForObject("SELECT message FROM att_task_run LIMIT 1", String.class);
        assertNotNull(msg);
        assertEquals(TaskRunService.MAX_MESSAGE + 1, msg.length());
        assertTrue(msg.endsWith("…"));
        assertFalse(msg.contains("\n"));

        // 新连接指向空库（无表）：任何方法都不应抛出
        DriverManagerDataSource empty = new DriverManagerDataSource(
            "jdbc:sqlite:" + tmp.resolve("empty.db").toAbsolutePath().toString().replace('\\', '/'));
        TaskRunService s2 = new TaskRunService(empty, cfg);
        assertDoesNotThrow(() -> s2.success(TaskRunService.T_DAILY_SUMMARY, System.currentTimeMillis(), "x"));
        assertDoesNotThrow(() -> {
            Map<String, Object> h = s2.health();
            assertNotNull(task(h, TaskRunService.T_DAILY_SUMMARY).get("note"));
        });
    }
}

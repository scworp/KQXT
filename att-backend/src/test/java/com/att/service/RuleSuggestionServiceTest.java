package com.att.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 规则与异常智能建议单测：迟到/休息日统计与建议生成。
 */
class RuleSuggestionServiceTest {

    private Connection conn;
    private RuleSuggestionService svc;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE att_rule_period (rule_id INTEGER, period_no INTEGER, in_start TEXT, in_end TEXT, out_start TEXT, out_end TEXT)");
            st.execute("CREATE TABLE att_record (punch_time TEXT, department TEXT)");
            st.execute("INSERT INTO att_rule_period VALUES (1,1,'07:30','09:00',NULL,NULL),(1,2,'13:00','13:30','17:00','21:00')");
            // 用相对日期生成数据，保证落在最近 90 天窗口内。
            // 注意：统计口径排除周末（strftime('%w') NOT IN ('0','6')），造迟到数据必须落在工作日，
            // 否则周一/周二运行时 minusDays(1)/(2) 命中周六/周日会被口径排除 → late=0 假失败。
            LocalDate today = LocalDate.now();
            LocalDate d1Date = recentWorkday(today.minusDays(1));
            LocalDate d2Date = recentWorkday(d1Date.minusDays(1));
            String d1 = d1Date.toString();
            String d2 = d2Date.toString();
            LocalDate weekend = today;
            while (weekend.getDayOfWeek().getValue() < 6) weekend = weekend.minusDays(1);
            st.execute("INSERT INTO att_record VALUES ('" + d1 + " 08:30:00','测试部')");   // 正常上午
            st.execute("INSERT INTO att_record VALUES ('" + d1 + " 09:10:00','测试部')");   // 迟到
            st.execute("INSERT INTO att_record VALUES ('" + d2 + " 09:20:00','测试部')");   // 迟到
            st.execute("INSERT INTO att_record VALUES ('" + d2 + " 09:15:00','生产部')");   // 迟到
            st.execute("INSERT INTO att_record VALUES ('" + d1 + " 16:30:00','测试部')");   // 签退窗外的下班卡
            st.execute("INSERT INTO att_record VALUES ('" + weekend + " 10:00:00','测试部')"); // 周末
        }
        svc = new RuleSuggestionService(new SingleConnectionDataSource(conn, true));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) conn.close();
    }

    /** 回退到最近的工作日（跳过周六/周日），保证造出的迟到数据不被周末口径排除 */
    private static LocalDate recentWorkday(LocalDate d) {
        while (d.getDayOfWeek().getValue() >= 6) d = d.minusDays(1);
        return d;
    }

    @Test
    @DisplayName("统计迟到/周末并生成对应建议，日期范围与规则时段返回完整")
    @SuppressWarnings("unchecked")
    void generatesSuggestions() {
        Map<String, Object> r = svc.suggestions(90);
        assertEquals(90, r.get("days"));
        assertNotNull(r.get("fromDate"));
        assertNotNull(r.get("toDate"));
        assertEquals(6L, r.get("totalRecords"));
        Map<String, Object> rule = (Map<String, Object>) r.get("rule");
        assertEquals("09:00", rule.get("inEnd"));
        assertEquals("17:00", rule.get("outStart"));

        Map<String, Object> stats = (Map<String, Object>) r.get("stats");
        assertEquals(3L, stats.get("late"));
        assertEquals(1L, stats.get("weekend"));
        assertEquals(4L, stats.get("morningTotal"));
        assertEquals(0.75, ((Number) stats.get("lateRate")).doubleValue(), 0.001);

        List<Map<String, Object>> suggestions = (List<Map<String, Object>>) r.get("suggestions");
        assertTrue(suggestions.stream().anyMatch(x -> String.valueOf(x.get("title")).contains("迟到")));
        assertTrue(suggestions.stream().anyMatch(x -> String.valueOf(x.get("title")).contains("休息日")));
        // 3 次迟到中测试部占 2 次（>=2 且 >=3 不满足，不强制出现；验证 topLateDepts 有数据即可）
        List<Map<String, Object>> depts = (List<Map<String, Object>>) r.get("topLateDepts");
        assertFalse(depts.isEmpty());
    }

    @Test
    @DisplayName("窗口内无数据时返回 INFO 建议而不是报错")
    @SuppressWarnings("unchecked")
    void noDataStillReturnsInfo() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM att_record");
        }
        Map<String, Object> r = svc.suggestions(30);
        assertEquals(0L, r.get("totalRecords"));
        List<Map<String, Object>> suggestions = (List<Map<String, Object>>) r.get("suggestions");
        assertEquals(1, suggestions.size());
        assertEquals("INFO", suggestions.get(0).get("level"));
        assertTrue(String.valueOf(suggestions.get(0).get("title")).contains("暂无"));
    }
}

package com.att.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 外部人员匹配治理单测：未匹配列表、关键词/分页、绑定/解绑、已绑定列表、非法绑定校验。
 */
class ZkPersonMapServiceTest {

    private Connection conn;
    private ZkPersonMapService svc;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE att_person (id INTEGER PRIMARY KEY, name TEXT, att_number TEXT, department TEXT, deleted INTEGER DEFAULT 0)");
            st.execute("CREATE TABLE att_zk_attendance (user_code TEXT, user_name TEXT, department_name TEXT, attendance_date TEXT, work_attendance_date TEXT)");
            st.execute("CREATE TABLE att_zk_user_map (external_code TEXT PRIMARY KEY, person_id INTEGER, create_time TEXT, update_time TEXT)");
            st.execute("INSERT INTO att_person VALUES (7,'张三','U1','测试部',0)");
            st.execute("INSERT INTO att_person VALUES (8,'李四','U2','测试部',0)");
            st.execute("INSERT INTO att_person VALUES (9,'离职人员','U9','测试部',1)");
            // U1 已按考勤号匹配；EXT1、EXT2 未匹配
            st.execute("INSERT INTO att_zk_attendance VALUES ('U1','张三','测试部','2026-12-17 09:00:00','2026-12-17 08:55:00')");
            st.execute("INSERT INTO att_zk_attendance VALUES ('EXT1','外部甲','外单位','2026-12-17 09:00:00','2026-12-17 09:01:00')");
            st.execute("INSERT INTO att_zk_attendance VALUES ('EXT1','外部甲','外单位','2026-12-17 13:30:00','0001-01-01 00:00:00')");
            st.execute("INSERT INTO att_zk_attendance VALUES ('EXT2','外部乙','外单位','2026-12-16 09:00:00','2026-12-16 09:02:00')");
        }
        svc = new ZkPersonMapService(new SingleConnectionDataSource(conn, true));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) conn.close();
    }

    @Test
    @DisplayName("未匹配列表按外部工号聚合，已匹配考勤号的 U1 不出现")
    @SuppressWarnings("unchecked")
    void listUnmatched() {
        Map<String, Object> r = svc.list("UNMATCHED", "", 1, 20);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) r.get("rows");
        assertEquals(2, rows.size());
        assertEquals(2L, r.get("unmatchedCount"));
        Map<String, Object> ext1 = rows.stream().filter(x -> "EXT1".equals(x.get("externalCode"))).findFirst().orElseThrow();
        assertEquals(2L, ext1.get("totalRows"));
        assertEquals(1L, ext1.get("effectiveRows"));

        Map<String, Object> kw = svc.list("UNMATCHED", "EXT2", 1, 20);
        assertEquals(1, ((List<?>) kw.get("rows")).size());
        Map<String, Object> page = svc.list("UNMATCHED", "", 2, 1);
        assertEquals(1, ((List<?>) page.get("rows")).size());
        assertEquals(2L, ((Map<?, ?>) page.get("pageInfo")).get("total"));
    }

    @Test
    @DisplayName("绑定到已有人员后从未匹配消失、进入已绑定；解除后恢复未匹配")
    @SuppressWarnings("unchecked")
    void bindAndUnbind() {
        Map<String, Object> b = svc.bind("EXT1", 7L);
        assertEquals("张三", b.get("personName"));
        assertEquals("U1", b.get("personAttNumber"));

        Map<String, Object> mapped = svc.list("MAPPED", "", 1, 20);
        assertEquals(1L, mapped.get("mappedCount"));
        List<Map<String, Object>> mrows = (List<Map<String, Object>>) mapped.get("rows");
        assertEquals("EXT1", mrows.get(0).get("externalCode"));
        assertEquals(7L, mrows.get(0).get("personId"));

        Map<String, Object> unmatched = svc.list("UNMATCHED", "", 1, 20);
        assertEquals(1L, unmatched.get("unmatchedCount"));
        assertEquals("EXT2", ((List<Map<String, Object>>) unmatched.get("rows")).get(0).get("externalCode"));

        assertEquals(1, svc.list("UNMATCHED", "", 1, 20).get("mappedCount") instanceof Number
            ? ((Number) svc.list("UNMATCHED", "", 1, 20).get("mappedCount")).intValue() : -1);

        assertEquals(1, svc.unbind("EXT1"));
        assertEquals(2L, svc.list("UNMATCHED", "", 1, 20).get("unmatchedCount"));
        assertEquals(0, svc.unbind("EXT1"));
    }

    @Test
    @DisplayName("候选人员搜索排除已删除；绑定校验非法工号/不存在或已删除人员")
    void searchAndValidation() {
        List<Map<String, Object>> all = svc.searchPersons("", 30);
        assertEquals(2, all.size());
        List<Map<String, Object>> byName = svc.searchPersons("李四", 30);
        assertEquals(1, byName.size());
        assertEquals("U2", byName.get(0).get("attNumber"));

        assertThrows(IllegalArgumentException.class, () -> svc.bind("", 7L));
        assertThrows(IllegalArgumentException.class, () -> svc.bind("EXT1", null));
        assertThrows(IllegalArgumentException.class, () -> svc.bind("EXT1", 999L));
        assertThrows(IllegalArgumentException.class, () -> svc.bind("EXT1", 9L));
        assertThrows(IllegalArgumentException.class, () -> svc.bind("U1", 7L));
        assertThrows(IllegalArgumentException.class, () -> svc.unbind(" "));
    }
}

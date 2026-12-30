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
 * 同步对账中心单测：口径恒等式、按日汇总、状态筛选、关键词与分页、本地投影交叉核对。
 */
class ZkReconcileServiceTest {

    private Connection conn;
    private ZkReconcileService svc;

    @BeforeEach
    void setUp() throws Exception {
        conn = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE att_zk_attendance (" +
                "attendance_id TEXT, user_code TEXT, user_name TEXT, department_name TEXT, " +
                "attendance_date TEXT, work_attendance_date TEXT, check_type TEXT, check_type_name TEXT, " +
                "attendance_status_name TEXT, project_state TEXT, project_note TEXT, projected_record_id INTEGER)");
            st.execute("CREATE TABLE att_record (id INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT, punch_time TEXT, external_id TEXT)");
            st.execute("CREATE TABLE att_person (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, att_number TEXT, department TEXT, deleted INTEGER DEFAULT 0)");
            st.execute("CREATE TABLE att_zk_user_map (external_code TEXT PRIMARY KEY, person_id INTEGER, create_time TEXT, update_time TEXT)");
            for (String code : new String[]{"U1", "U2", "U3", "U4", "U5"}) {
                st.execute("INSERT INTO att_person(name,att_number,department,deleted) VALUES('P" + code + "','" + code + "','测试部',0)");
            }
            // day1: 4 行 = 1 未打卡 + 1 已投影 + 1 人工删除 + 1 重复
            st.execute("INSERT INTO att_zk_attendance VALUES ('a1','U1','张三','测试部','2026-12-17 09:00:00','0001-01-01 00:00:00','1','上午上班','未打卡','NO_PUNCH',NULL,NULL)");
            st.execute("INSERT INTO att_zk_attendance VALUES ('a2','U1','张三','测试部','2026-12-17 09:00:00','2026-12-17 08:55:00','1','上午上班','正常','PROJECTED',NULL,101)");
            st.execute("INSERT INTO att_zk_attendance VALUES ('a3','U2','李四','测试部','2026-12-17 13:30:00','2026-12-17 13:25:00','2','下午上班','正常','MANUAL_DELETED','人工删除投影记录',NULL)");
            st.execute("INSERT INTO att_zk_attendance VALUES ('a4','U3','王五','生产部','2026-12-17 17:00:00','2026-12-17 17:05:00','3','下午下班','正常','DUPLICATE','同人同时间已有记录',NULL)");
            // day2: 2 行 = 1 人工修改 + 1 异常
            st.execute("INSERT INTO att_zk_attendance VALUES ('b1','U4','赵六','测试部','2026-12-16 09:00:00','2026-12-16 08:50:00','1','上午上班','正常','MANUAL_EDITED','人工修改时间',102)");
            st.execute("INSERT INTO att_zk_attendance VALUES ('b2','U5','孙七','测试部','2026-12-16 09:00:00','2026-12-16 08:40:00','1','上午上班','正常','ERROR','自动建档超限',NULL)");
            // 本地外部投影记录 1 条（与镜像 PROJECTED 一致），另加 1 条手动记录不应计入
            st.execute("INSERT INTO att_record(source,punch_time,external_id) VALUES ('ZK_API','2026-12-17 08:55:00','a2')");
            st.execute("INSERT INTO att_record(source,punch_time,external_id) VALUES ('MANUAL','2026-12-17 08:00:00',NULL)");
        }
        svc = new ZkReconcileService(new SingleConnectionDataSource(conn, true));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (conn != null) conn.close();
    }

    @Test
    @DisplayName("口径恒等式与按日汇总：原始行 = 未打卡 + 有效打卡 = 有效分类之和")
    @SuppressWarnings("unchecked")
    void summaryAndDailyBuckets() {
        Map<String, Object> r = svc.reconcile("2026-12-16", "2026-12-17", "ALL", "", 1, 20);
        Map<String, Object> s = (Map<String, Object>) r.get("summary");
        assertEquals(6L, s.get("total"));
        assertEquals(1L, s.get("noPunch"));
        assertEquals(5L, s.get("effective"));
        assertEquals(1L, s.get("projected"));
        assertEquals(1L, s.get("localProjected"));
        assertEquals(1L, s.get("manualDeleted"));
        assertEquals(1L, s.get("manualEdited"));
        assertEquals(2L, s.get("manualKept"));
        assertEquals(1L, s.get("duplicate"));
        assertEquals(1L, s.get("error"));
        assertEquals(0L, s.get("conflict"));
        assertEquals(0L, s.get("other"));
        assertEquals(Boolean.TRUE, s.get("balanced"));
        assertEquals(Boolean.TRUE, s.get("projectionConsistent"));
        assertNotNull(r.get("definitions"));

        List<Map<String, Object>> byDay = (List<Map<String, Object>>) r.get("byDay");
        assertEquals(2, byDay.size());
        assertEquals("2026-12-16", byDay.get(0).get("day"));
        assertEquals(2L, byDay.get(0).get("total"));
        assertEquals("2026-12-17", byDay.get(1).get("day"));
        assertEquals(4L, byDay.get(1).get("total"));
        assertEquals(1L, byDay.get(1).get("noPunch"));
        assertEquals(3L, byDay.get(1).get("effective"));
        assertEquals(1L, byDay.get(1).get("manualDeleted"));
        assertEquals(1L, byDay.get(1).get("duplicate"));
    }

    @Test
    @DisplayName("状态筛选、关键词筛选与分页")
    @SuppressWarnings("unchecked")
    void filtersAndPagination() {
        Map<String, Object> deleted = svc.reconcile("2026-12-16", "2026-12-17", "MANUAL_DELETED", "", 1, 20);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) deleted.get("rows");
        assertEquals(1, rows.size());
        assertEquals("a3", rows.get(0).get("attendanceId"));
        assertEquals("MANUAL_DELETED", rows.get(0).get("projectState"));

        Map<String, Object> kw = svc.reconcile("2026-12-16", "2026-12-17", "ALL", "李四", 1, 20);
        assertEquals(1, ((List<?>) kw.get("rows")).size());
        Map<String, Object> none = svc.reconcile("2026-12-16", "2026-12-17", "ALL", "不存在", 1, 20);
        assertEquals(0, ((List<?>) none.get("rows")).size());
        Map<String, Object> pageInfo0 = (Map<String, Object>) none.get("pageInfo");
        assertEquals(0L, pageInfo0.get("total"));
        assertEquals(0L, pageInfo0.get("pages"));

        Map<String, Object> p2 = svc.reconcile("2026-12-16", "2026-12-17", "ALL", "", 2, 2);
        assertEquals(2, ((List<?>) p2.get("rows")).size());
        Map<String, Object> pageInfo = (Map<String, Object>) p2.get("pageInfo");
        assertEquals(6L, pageInfo.get("total"));
        assertEquals(3L, pageInfo.get("pages"));
        assertEquals(2, pageInfo.get("page"));

        Map<String, Object> noPunch = svc.reconcile("2026-12-16", "2026-12-17", "NO_PUNCH", "", 1, 20);
        assertEquals(1, ((List<?>) noPunch.get("rows")).size());
    }

    @Test
    @DisplayName("本地投影与镜像不一致时标记 projectionConsistent=false")
    @SuppressWarnings("unchecked")
    void projectionMismatchFlagged() throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM att_record WHERE source='ZK_API'");
        }
        Map<String, Object> r = svc.reconcile("2026-12-16", "2026-12-17", "ALL", "", 1, 20);
        Map<String, Object> s = (Map<String, Object>) r.get("summary");
        assertEquals(1L, s.get("projected"));
        assertEquals(0L, s.get("localProjected"));
        assertEquals(Boolean.FALSE, s.get("projectionConsistent"));
    }

    @Test
    @DisplayName("数据准确性检查：异常项判 WARN，删掉本地投影后投影一致性判 FAIL")
    @SuppressWarnings("unchecked")
    void accuracyChecks() throws Exception {
        Map<String, Object> a = svc.accuracy("2026-12-16", "2026-12-17");
        assertEquals("WARN", a.get("overall"), "存在重复/异常行，整体应为 WARN");
        List<Map<String, Object>> checks = (List<Map<String, Object>>) a.get("checks");
        assertEquals(6, checks.size());
        Map<String, Object> unproj = checks.stream().filter(c -> "unprojected".equals(c.get("key"))).findFirst().orElseThrow();
        assertEquals("WARN", unproj.get("status"));
        assertEquals(2L, unproj.get("count"), "重复 1 + 异常 1");
        for (Map<String, Object> c : checks) {
            if (!"unprojected".equals(c.get("key"))) {
                assertEquals("PASS", c.get("status"), String.valueOf(c.get("name")) + ": " + c.get("message"));
            }
        }
        Map<String, Object> person = checks.stream().filter(c -> "person".equals(c.get("key"))).findFirst().orElseThrow();
        assertEquals(0L, person.get("count"));

        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM att_record WHERE source='ZK_API'");
        }
        Map<String, Object> b = svc.accuracy("2026-12-16", "2026-12-17");
        assertEquals("FAIL", b.get("overall"));
        List<Map<String, Object>> checks2 = (List<Map<String, Object>>) b.get("checks");
        Map<String, Object> proj = checks2.stream().filter(c -> "projection".equals(c.get("key"))).findFirst().orElseThrow();
        assertEquals("FAIL", proj.get("status"));
        assertEquals(1L, proj.get("count"));
    }

    @Test
    @DisplayName("日期参数校验：开始晚于结束、格式错误、范围过大")
    void dateValidation() {
        assertThrows(IllegalArgumentException.class,
            () -> svc.reconcile("2026-12-17", "2026-12-16", "ALL", "", 1, 20));
        assertThrows(IllegalArgumentException.class,
            () -> svc.reconcile("2026/12/17", "2026-12-17", "ALL", "", 1, 20));
        assertThrows(IllegalArgumentException.class,
            () -> svc.reconcile("2025-01-01", "2026-12-17", "ALL", "", 1, 20));
        assertThrows(IllegalArgumentException.class,
            () -> svc.reconcile("2026-12-16", "2026-12-17", "UNKNOWN", "", 1, 20));
    }
}

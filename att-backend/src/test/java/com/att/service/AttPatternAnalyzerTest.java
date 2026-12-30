package com.att.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异常模式分析单元测试（{@link AttPatternAnalyzer} 纯函数，无 DB / 无 Mock）。
 * <p>
 * 锁的是「什么情况该提示、什么情况不该乱报」：
 * 样本下限、相对全公司的差值、规则绝对/相对双轨、设备漏采用"有数据的工作日"计空档。
 * 阈值改动时这些断言会第一时间指出哪条口径被突破。
 */
class AttPatternAnalyzerTest {

    // ===================== 构造工具 =====================

    private static Map<String, Object> row(String att, String name, String dept, LocalDate d,
                                           boolean abnormal, int late, int missing, int pointCount,
                                           String ruleName, Long ruleId, Integer ver) {
        Map<String, Object> m = new HashMap<>();
        m.put("attNumber", att);
        m.put("personName", name);
        m.put("department", dept);
        m.put("date", d);
        m.put("abnormal", abnormal);
        m.put("lateCount", late);
        m.put("missingCount", missing);
        m.put("earlyCount", 0);
        m.put("points", new ArrayList<>(Collections.nCopies(pointCount, new HashMap<>())));
        m.put("ruleName", ruleName);
        m.put("ruleId", ruleId);
        m.put("ruleVersion", ver);
        return m;
    }

    /** 普通正常行（三统计点） */
    private static Map<String, Object> normal(String att, String name, String dept, LocalDate d) {
        return row(att, name, dept, d, false, 0, 0, 3, "规则A", 1L, 1);
    }

    private static Map<String, Object> deviceStat(LocalDate d, String machine, int morning, int total) {
        Map<String, Object> m = new HashMap<>();
        m.put("d", d.toString());
        m.put("machineNo", machine);
        m.put("morning", morning);
        m.put("total", total);
        return m;
    }

    private static Set<LocalDate> days(LocalDate... ds) {
        return new LinkedHashSet<>(List.of(ds));
    }

    private static List<Map<String, Object>> filter(List<Map<String, Object>> findings, String kind) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> f : findings) {
            if (kind.equals(f.get("kind"))) out.add(f);
        }
        return out;
    }

    // ===================== 个人（原口径不变） =====================

    @Test
    @DisplayName("连续迟到跨周末不断连：3 个相邻工作日（周五行/周一副行）即命中")
    void personConsecutiveLateUsesWorkdaySequence() {
        LocalDate fri = LocalDate.of(2026, 12, 4);
        LocalDate mon = LocalDate.of(2026, 12, 7);
        LocalDate tue = LocalDate.of(2026, 12, 8);
        List<Map<String, Object>> rows = List.of(
            row("1001", "张三", "办公室", fri, true, 1, 0, 3, "规则A", 1L, 1),
            row("1001", "张三", "办公室", mon, true, 1, 0, 3, "规则A", 1L, 1),
            row("1001", "张三", "办公室", tue, true, 1, 0, 3, "规则A", 1L, 1)
        );
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, days(fri, mon, tue)), "CONSECUTIVE_LATE");
        assertEquals(1, hit.size());
        assertEquals("PERSON", hit.get(0).get("scope"));
        assertEquals("张三（1001） · 办公室", hit.get(0).get("subject"));
        assertEquals("连续 3 天迟到", hit.get(0).get("detail"));
        // 保留旧字段，老调用方不受影响
        assertEquals("1001", hit.get(0).get("attNumber"));
        assertEquals("张三", hit.get(0).get("personName"));
        assertEquals("办公室", hit.get(0).get("department"));
    }

    @Test
    @DisplayName("全天缺卡按「全部统计点均缺卡」计：缺 2/3 卡不算全天")
    void personFrequentMissingOnlyCountsFullDayMissing() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        for (int i = 0; i < 3; i++) {
            rows.add(row("1001", "张三", "办公室", d.plusDays(i), true, 0, 3, 3, "规则A", 1L, 1)); // 全天缺卡
        }
        for (int i = 0; i < 4; i++) {
            rows.add(row("1001", "张三", "办公室", d.plusDays(3 + i), true, 0, 2, 3, "规则A", 1L, 1)); // 只缺 2 个卡
        }
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "FREQUENT_MISSING");
        assertEquals(1, hit.size());
        assertEquals("近30天全天缺卡 3 天", hit.get(0).get("detail"));
    }

    // ===================== 部门异常聚集 =====================

    @Test
    @DisplayName("部门聚集：仅提示样本≥20 且异常率高于全公司≥15 个百分点的部门，样本不足不报")
    void deptClusterThresholds() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        // 部门A：25 人天全异常
        for (int i = 0; i < 25; i++) rows.add(row("A" + i, "甲" + i, "税务局", d, true, 0, 3, 3, "规则A", 1L, 1));
        // 部门B：100 人天 10 异常（全公司 = 54/144 = 37.5%）
        for (int i = 0; i < 100; i++) {
            rows.add(i < 10 ? row("B" + i, "乙" + i, "办公室", d, true, 0, 3, 3, "规则A", 1L, 1)
                : normal("B" + i, "乙" + i, "办公室", d));
        }
        // 部门C：19 人天全异常（样本不足 20，绝不能报）
        for (int i = 0; i < 19; i++) rows.add(row("C" + i, "丙" + i, "小部门", d, true, 0, 3, 3, "规则A", 1L, 1));

        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "DEPT_CLUSTER");
        assertEquals(1, hit.size(), "只应提示税务局");
        Map<String, Object> f = hit.get(0);
        assertEquals("DEPT", f.get("scope"));
        assertEquals("税务局", f.get("subject"));
        String detail = String.valueOf(f.get("detail"));
        assertTrue(detail.contains("应出勤 25 人天"), detail);
        assertTrue(detail.contains("异常 25 人天（100.0%）"), detail);
        assertTrue(detail.contains("全公司 37.5%"), detail);
        assertTrue(detail.contains("缺卡 25 人天"), detail);
    }

    @Test
    @DisplayName("部门聚集：异常率只比全公司高 4 个百分点不提示")
    void deptClusterNeedsGap() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        for (int i = 0; i < 25; i++) rows.add(row("A" + i, "甲" + i, "税务局", d, i < 10, 0, 3, 3, "规则A", 1L, 1)); // 40%
        for (int i = 0; i < 25; i++) rows.add(row("B" + i, "乙" + i, "办公室", d, i < 9, 0, 3, 3, "规则A", 1L, 1));   // 36%
        // 全公司 19/50 = 38%，税务局 40% 只高 2pp
        assertEquals(0, filter(AttPatternAnalyzer.analyze(rows, null, null), "DEPT_CLUSTER").size());
    }

    @Test
    @DisplayName("部门为空/空白统一归为「未分配部门」")
    void deptUnassignedNormalized() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        for (int i = 0; i < 21; i++) rows.add(row("U" + i, "戊" + i, i % 2 == 0 ? null : "  ", d, true, 0, 3, 3, "规则A", 1L, 1));
        for (int i = 0; i < 100; i++) rows.add(normal("N" + i, "己" + i, "办公室", d));
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "DEPT_CLUSTER");
        assertEquals(1, hit.size());
        assertEquals("未分配部门", hit.get(0).get("subject"));
    }

    // ===================== 固定周几 =====================

    @Test
    @DisplayName("固定周几：周一异常率显著高于其余工作日才提示")
    void weekdaySpikeDetected() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate[] mondays = {LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 23)};
        for (LocalDate mon : mondays) {
            for (int i = 0; i < 8; i++) rows.add(row("P" + i, "人" + i, "办公室", mon, true, 0, 3, 3, "规则A", 1L, 1));
        }
        // 周二~周五：4 周 × 每天 8 人，只有 1 人异常（约 3.1%）
        LocalDate base = LocalDate.of(2026, 11, 3);
        for (int w = 0; w < 4; w++) {
            for (int wd = 0; wd < 4; wd++) {
                LocalDate d = base.plusDays(w * 7L + wd);
                for (int i = 0; i < 8; i++) {
                    rows.add(i == 0 ? row("P" + i, "人" + i, "办公室", d, true, 0, 3, 3, "规则A", 1L, 1)
                        : normal("P" + i, "人" + i, "办公室", d));
                }
            }
        }
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "WEEKDAY_SPIKE");
        assertEquals(1, hit.size());
        assertEquals("WEEKDAY", hit.get(0).get("scope"));
        assertEquals("周一", hit.get(0).get("subject"));
        String detail = String.valueOf(hit.get(0).get("detail"));
        assertTrue(detail.contains("周一异常率 100.0%（32/32 人天）"), detail);
        assertTrue(detail.contains("其余工作日"), detail);
    }

    @Test
    @DisplayName("固定周几：同一周几只出现 2 次（样本够但次数不足）不提示")
    void weekdaySpikeSkipsFewOccurrences() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate[] mondays = {LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 9)};
        for (LocalDate mon : mondays) {
            for (int i = 0; i < 15; i++) rows.add(row("P" + i, "人" + i, "办公室", mon, true, 0, 3, 3, "规则A", 1L, 1));
        }
        for (int w = 0; w < 4; w++) {
            LocalDate d = LocalDate.of(2026, 11, 3).plusDays(w * 7L);
            for (int i = 0; i < 15; i++) rows.add(normal("P" + i, "人" + i, "办公室", d));
        }
        assertEquals(0, filter(AttPatternAnalyzer.analyze(rows, null, null), "WEEKDAY_SPIKE").size());
    }

    // ===================== 规则健康度 =====================

    @Test
    @DisplayName("规则健康度（绝对轨）：单条规则 30 人天异常率 83% 直接报警")
    void ruleUnhealthyAbsolute() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        for (int i = 0; i < 30; i++) {
            rows.add(i < 25 ? row("R" + i, "人" + i, "办公室", d, true, 0, 3, 3, "大厅考勤", 1L, 2)
                : row("R" + i, "人" + i, "办公室", d, false, 0, 0, 3, "大厅考勤", 1L, 2));
        }
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "RULE_UNHEALTHY");
        assertEquals(1, hit.size());
        assertEquals("大厅考勤 v2", hit.get(0).get("subject"));
        String detail = String.valueOf(hit.get(0).get("detail"));
        assertTrue(detail.contains("适用 30 人天"), detail);
        assertTrue(detail.contains("83.3%"), detail);
        assertTrue(detail.contains("全公司 83.3%"), detail);
    }

    @Test
    @DisplayName("规则健康度（相对轨）：规则异常率 35% 而全公司 5% 时命中，正常规则不命中")
    void ruleUnhealthyRelative() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        // 规则X：20 人天 7 异常（35%）
        for (int i = 0; i < 20; i++) {
            rows.add(i < 7 ? row("X" + i, "甲" + i, "办公室", d, true, 0, 3, 3, "新规则", 2L, 1)
                : row("X" + i, "甲" + i, "办公室", d, false, 0, 0, 3, "新规则", 2L, 1));
        }
        // 规则Y：200 人天 10 异常（5%）
        for (int i = 0; i < 200; i++) {
            rows.add(i < 10 ? row("Y" + i, "乙" + i, "税务局", d, true, 0, 3, 3, "大厅考勤", 1L, 2)
                : normal("Y" + i, "乙" + i, "税务局", d));
        }
        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(rows, null, null), "RULE_UNHEALTHY");
        assertEquals(1, hit.size());
        assertEquals("新规则 v1", hit.get(0).get("subject"));
        String detail = String.valueOf(hit.get(0).get("detail"));
        assertTrue(detail.contains("异常 7 人天（35.0%）"), detail);
        assertFalse(detail.contains("大厅考勤"), "正常规则不应被提示");
    }

    @Test
    @DisplayName("规则健康度：样本不足 20 或与全公司持平的规则不报")
    void ruleHealthyNotFlagged() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 7);
        // 只有一条规则，50% 异常、20 人天：绝对轨样本<30、相对轨与全公司持平 → 不报
        for (int i = 0; i < 20; i++) {
            rows.add(i < 10 ? row("R" + i, "人" + i, "办公室", d, true, 0, 3, 3, "大厅考勤", 1L, 2)
                : row("R" + i, "人" + i, "办公室", d, false, 0, 0, 3, "大厅考勤", 1L, 2));
        }
        assertEquals(0, filter(AttPatternAnalyzer.analyze(rows, null, null), "RULE_UNHEALTHY").size());

        // 样本 19 的小规则即使 100% 异常也不报（避免一条新规则刚挂 1 个人就刷屏）
        List<Map<String, Object>> small = new ArrayList<>();
        for (int i = 0; i < 19; i++) small.add(row("S" + i, "人" + i, "办公室", d, true, 0, 3, 3, "试验规则", 3L, 1));
        assertEquals(0, filter(AttPatternAnalyzer.analyze(small, null, null), "RULE_UNHEALTHY").size());
    }

    // ===================== 设备漏采 =====================

    @Test
    @DisplayName("设备漏采：上午连续 5 个有数据工作日无记录 → 命中并回报空档期非上午记录数")
    void deviceMissingMorningData() {
        LocalDate d0 = LocalDate.of(2026, 11, 24);
        List<LocalDate> ws = List.of(d0, d0.plusDays(1), d0.plusDays(2), d0.plusDays(3), d0.plusDays(6),
            d0.plusDays(7), d0.plusDays(8), d0.plusDays(9));
        List<Map<String, Object>> stats = new ArrayList<>();
        // M1：前 3 个工作日有上午数据
        stats.add(deviceStat(ws.get(0), "1", 4, 6));
        stats.add(deviceStat(ws.get(1), "1", 3, 5));
        stats.add(deviceStat(ws.get(2), "1", 2, 5));
        // 之后 5 个有数据工作日：上午为 0，但仍有非上午记录
        stats.add(deviceStat(ws.get(3), "1", 0, 2));
        stats.add(deviceStat(ws.get(4), "1", 0, 1));
        stats.add(deviceStat(ws.get(5), "1", 0, 2));
        stats.add(deviceStat(ws.get(6), "1", 0, 1));
        stats.add(deviceStat(ws.get(7), "1", 0, 3));
        // 另一台机器正常，撑起「有数据的工作日」
        stats.add(deviceStat(ws.get(3), "2", 3, 4));
        stats.add(deviceStat(ws.get(4), "2", 2, 3));
        stats.add(deviceStat(ws.get(5), "2", 3, 5));
        stats.add(deviceStat(ws.get(6), "2", 3, 4));
        stats.add(deviceStat(ws.get(7), "2", 2, 4));

        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(List.of(normal("A", "甲", "办公室", ws.get(0))), stats, new LinkedHashSet<>(ws)),
            "DEVICE_MISSING");
        assertEquals(1, hit.size());
        Map<String, Object> f = hit.get(0);
        assertEquals("DEVICE", f.get("scope"));
        assertEquals("机器号 1", f.get("subject"));
        String detail = String.valueOf(f.get("detail"));
        assertTrue(detail.contains("连续 5 个有打卡数据的工作日上午（06:00–11:00）无该机器记录"), detail);
        assertTrue(detail.contains("此前30天有 3 个工作日上午有数据"), detail);
        assertTrue(detail.contains("最近一次为 2026-11-26"), detail);
        assertTrue(detail.contains("仍有 9 条非上午时段记录"), detail);
    }

    @Test
    @DisplayName("设备漏采：历史上午数据不足 3 天、空档不足 3 天、最近仍有上午数据均不报")
    void deviceMissingRequiresHistoryAndGap() {
        LocalDate d0 = LocalDate.of(2026, 11, 24);
        List<LocalDate> ws = new ArrayList<>();
        for (int i = 0; i < 8; i++) ws.add(d0.plusDays(i));
        List<Map<String, Object>> stats = new ArrayList<>();
        // 机器X：只有 2 天上午数据（历史不足 3 天，即使后面空了很多天也不报）
        stats.add(deviceStat(ws.get(0), "X", 1, 2));
        stats.add(deviceStat(ws.get(1), "X", 1, 2));
        stats.add(deviceStat(ws.get(2), "X", 0, 1));
        stats.add(deviceStat(ws.get(3), "X", 0, 1));
        stats.add(deviceStat(ws.get(4), "X", 0, 1));
        // 机器Y：3 天上午数据，之后只空了 2 个有数据工作日（不足 3；ws5 之后没有任何数据）
        stats.add(deviceStat(ws.get(0), "Y", 1, 2));
        stats.add(deviceStat(ws.get(1), "Y", 1, 2));
        stats.add(deviceStat(ws.get(2), "Y", 1, 2));
        stats.add(deviceStat(ws.get(3), "Y", 0, 1));
        stats.add(deviceStat(ws.get(4), "Y", 0, 1));
        // 机器Z：每个有数据的工作日上午都正常
        for (int i = 0; i <= 4; i++) stats.add(deviceStat(ws.get(i), "Z", 2, 3));

        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(List.of(normal("A", "甲", "办公室", ws.get(0))), stats, new LinkedHashSet<>(ws)),
            "DEVICE_MISSING");
        assertEquals(0, hit.size(), "X 历史不足、Y 空档不足、Z 正常，都不该报");
    }

    @Test
    @DisplayName("设备漏采：只在「有打卡数据的工作日」计空档，整体断档的日子不算；休息日与空机器号忽略")
    void deviceMissingIgnoresBlankDaysAndNonWorkdays() {
        LocalDate d0 = LocalDate.of(2026, 11, 24);
        // 仅 11-24/25/26 有上午数据，之后 11-30 有数据，12-01/02 无任何数据（整体断档）
        List<LocalDate> ws = List.of(d0, d0.plusDays(1), d0.plusDays(2), d0.plusDays(3), d0.plusDays(6),
            d0.plusDays(7), d0.plusDays(8));
        List<Map<String, Object>> stats = new ArrayList<>();
        stats.add(deviceStat(ws.get(0), "1", 2, 3));
        stats.add(deviceStat(ws.get(1), "1", 2, 3));
        stats.add(deviceStat(ws.get(2), "1", 2, 3));
        stats.add(deviceStat(ws.get(3), "2", 2, 3)); // 11-27 有数据，机器1上午无
        // 12-01（ws.get(5)）完全无任何数据 → 不应计为空档
        stats.add(deviceStat(ws.get(6), "2", 2, 3)); // 12-02 有数据，机器1上午无 → 第 2 个空档

        List<Map<String, Object>> hit = filter(AttPatternAnalyzer.analyze(List.of(normal("A", "甲", "办公室", ws.get(0))), stats, new LinkedHashSet<>(ws)),
            "DEVICE_MISSING");
        assertEquals(0, hit.size(), "空档只有 2 个有数据工作日，整体断档日不计");

        // 机器号空白的聚合行不参与（免责补录等没有机器号的记录）
        List<Map<String, Object>> blanks = new ArrayList<>();
        for (LocalDate d : ws) {
            blanks.add(deviceStat(d, "", 0, 2));
            blanks.add(deviceStat(d, null, 0, 2));
        }
        assertEquals(0, filter(AttPatternAnalyzer.analyze(List.of(normal("A", "甲", "办公室", ws.get(0))), blanks, new LinkedHashSet<>(ws)),
            "DEVICE_MISSING").size());
    }

    // ===================== 汇总顺序与边界 =====================

    @Test
    @DisplayName("空数据不报错、不产生提示；系统级预警排在个人名单之前")
    void emptyRowsAndOrdering() {
        assertTrue(AttPatternAnalyzer.analyze(Collections.emptyList(), null, null).isEmpty());
        assertTrue(AttPatternAnalyzer.analyze(null, null, null).isEmpty());

        // 3 个周一 × 10 人（规则X，全异常；其中每人连续 3 天迟到） + 3 个周二 × 30 人正常
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate[] mondays = {LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 16)};
        LocalDate[] tuesdays = {LocalDate.of(2026, 11, 3), LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 17)};
        for (LocalDate mon : mondays) {
            for (int i = 0; i < 10; i++) {
                rows.add(row("A" + i, "甲" + i, "税务局", mon, true, 1, 0, 3, "规则X", 1L, 1));
            }
        }
        for (LocalDate tue : tuesdays) {
            for (int i = 0; i < 30; i++) rows.add(normal("B" + i, "乙" + i, "办公室", tue));
        }
        // 设备：机器9 前 3 个周一上午有数据，之后 11-18/19/20 有数据日无上午
        List<Map<String, Object>> stats = new ArrayList<>();
        for (LocalDate mon : mondays) stats.add(deviceStat(mon, "9", 2, 3));
        LocalDate g1 = LocalDate.of(2026, 11, 18), g2 = LocalDate.of(2026, 11, 19), g3 = LocalDate.of(2026, 11, 20);
        for (LocalDate g : List.of(g1, g2, g3)) stats.add(deviceStat(g, "2", 2, 3));
        Set<LocalDate> ws = new LinkedHashSet<>(List.of(mondays[0], mondays[1], mondays[2],
            tuesdays[0], tuesdays[1], tuesdays[2], g1, g2, g3));

        List<Map<String, Object>> all = AttPatternAnalyzer.analyze(rows, stats, ws);
        List<String> kinds = new ArrayList<>();
        for (Map<String, Object> f : all) kinds.add(String.valueOf(f.get("kind")));
        assertTrue(kinds.contains("RULE_UNHEALTHY"), kinds.toString());
        assertTrue(kinds.contains("DEPT_CLUSTER"), kinds.toString());
        assertTrue(kinds.contains("DEVICE_MISSING"), kinds.toString());
        assertTrue(kinds.contains("CONSECUTIVE_LATE"), kinds.toString());
        // 顺序：规则 → 部门 → 周几 → 设备 → 个人（系统级预警在前，个人名单在后）
        assertTrue(kinds.indexOf("RULE_UNHEALTHY") < kinds.indexOf("DEPT_CLUSTER"), kinds.toString());
        assertTrue(kinds.indexOf("DEPT_CLUSTER") < kinds.indexOf("DEVICE_MISSING"), kinds.toString());
        assertTrue(kinds.indexOf("DEVICE_MISSING") < kinds.indexOf("CONSECUTIVE_LATE"), kinds.toString());

        // 每条提示都具备统一四字段，前端不依赖 null
        for (Map<String, Object> f : all) {
            assertNotNull(f.get("scope"));
            assertNotNull(f.get("kind"));
            assertNotNull(f.get("subject"));
            assertNotNull(f.get("detail"));
        }
    }

    // ===================== 白名单人员排除 =====================

    @Test
    @DisplayName("启用白名单人员不产生个人异常提示（连续迟到/频繁缺卡均排除）")
    void whitelistPersonsExcludedFromPersonPatterns() {
        LocalDate d = LocalDate.of(2026, 12, 7);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rows.add(row("W1", "白名单人员", "政务服务股", d.plusDays(i), true, 1, 0, 3, "规则A", 1L, 1));
            rows.add(row("2001", "普通人员", "政务服务股", d.plusDays(i), true, 0, 3, 3, "规则A", 1L, 1));
        }
        // 未排除时两类个人异常都能命中
        assertEquals(1, filter(AttPatternAnalyzer.analyze(rows, null, null), "CONSECUTIVE_LATE").size());
        assertEquals(1, filter(AttPatternAnalyzer.analyze(rows, null, null), "FREQUENT_MISSING").size());

        // 传入启用白名单考勤号：白名单人员不再被提示，普通人员照常提示
        List<Map<String, Object>> filtered = AttPatternAnalyzer.analyze(rows, null, null, Set.of("W1"));
        assertEquals(0, filter(filtered, "CONSECUTIVE_LATE").size());
        assertEquals(1, filter(filtered, "FREQUENT_MISSING").size());
        assertEquals("2001", filter(filtered, "FREQUENT_MISSING").get(0).get("attNumber"));
    }

    @Test
    @DisplayName("白名单人员不污染部门/全公司异常率基线")
    void whitelistRowsDoNotPolluteDeptBaseline() {
        List<LocalDate> workdays = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2026, 11, 2); workdays.size() < 60; d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5) workdays.add(d);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        // 白名单人员 20 人天全缺卡（部门A），普通人员 60 人天全正常（部门B）
        for (int i = 0; i < 20; i++) {
            rows.add(row("W1", "白名单人员", "部门A", workdays.get(i), true, 0, 3, 3, "规则A", 1L, 1));
        }
        for (LocalDate d : workdays) {
            rows.add(normal("2001", "普通人员", "部门B", d));
        }
        assertEquals(1, filter(AttPatternAnalyzer.analyze(rows, null, new LinkedHashSet<>(workdays)), "DEPT_CLUSTER").size());
        assertTrue(AttPatternAnalyzer.analyze(rows, null, new LinkedHashSet<>(workdays), Set.of("W1")).isEmpty(),
            "排除白名单后全部为正常行，不应再产生部门聚集或个人异常");
    }
}

package com.att.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 外出频率统计纯函数口径验证（半天/时段去重、请假单列、频率分母、权限分层） */
class OutingStatsCalculatorTest {

    private static final LocalDate START = LocalDate.of(2026, 12, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 30); // 30 天，月均系数 = 1
    private static final Set<LocalDate> WORKDAYS = workdays(START, END);

    private static Set<LocalDate> workdays(LocalDate s, LocalDate e) {
        Set<LocalDate> set = new HashSet<>();
        for (LocalDate d = s; !d.isAfter(e); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5) set.add(d);
        }
        return set;
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static Map<String, Integer> headcount(String... kv) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], Integer.parseInt(kv[i + 1]));
        return m;
    }

    private static OutingStatsCalculator.FixRow row(String att, String date, int pn, String type, String reason) {
        return new OutingStatsCalculator.FixRow(att, date, pn, pn + "_IN", type, reason);
    }

    private static Map<String, Object> compute(List<OutingStatsCalculator.FixRow> rows,
                                               Set<String> types, boolean canSeePersons,
                                               String deptFilter, int threshold) {
        return compute(rows, types, canSeePersons, deptFilter, threshold, null);
    }

    private static Map<String, Object> compute(List<OutingStatsCalculator.FixRow> rows,
                                               Set<String> types, boolean canSeePersons,
                                               String deptFilter, int threshold,
                                               Set<String> activeAtt) {
        return OutingStatsCalculator.compute(rows,
            map("A1", "张三", "A2", "李四"),
            map("A1", "税务局", "A2", "不动产登记中心"),
            headcount("税务局", "10", "不动产登记中心", "10"),
            activeAtt,
            WORKDAYS, 2, START, END, types, deptFilter, threshold, canSeePersons);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ov(Map<String, Object> r) { return (Map<String, Object>) r.get("overview"); }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> persons(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("persons");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> depts(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("departments");
    }

    @Test
    @DisplayName("半天/时段去重：同人同天 1_IN+2_IN+2_OUT 三条外出记 2 时段、1 人天")
    void dedupeByHalfDaySlot() {
        Map<String, Object> r = compute(List.of(
            row("A1", "2026-12-02", 1, "外出", "08:30-11:30 办事"),
            row("A1", "2026-12-02", 2, "外出", "14:00-16:00 办事"),
            row("A1", "2026-12-02", 2, "外出", "14:00-16:00 办事")),
            OutingStatsService.DEFAULT_TYPES, true, null, 3);
        assertEquals(2, ov(r).get("outingSlots"));
        assertEquals(1, ov(r).get("outingPersonDays"));
        assertEquals(1, ov(r).get("personCount"));
        assertEquals(0, ((Number) ov(r).get("highFreqCount")).intValue());
        assertEquals(0.0023, ((Number) ov(r).get("rate")).doubleValue(), 1e-6); // 2 / (20*22*2)
    }

    @Test
    @DisplayName("请假默认单列不混入外出频率，勾选后纳入")
    void leaveSeparatedByDefault() {
        List<OutingStatsCalculator.FixRow> rows = List.of(
            row("A1", "2026-12-02", 1, "外出", "办事"),
            row("A1", "2026-12-03", 1, "请假", "[上午请假] 08:30-11:30 年假"));
        Map<String, Object> onlyOut = compute(rows, OutingStatsService.DEFAULT_TYPES, true, null, 3);
        assertEquals(1, ov(onlyOut).get("outingSlots"));
        Set<String> withLeave = new HashSet<>(OutingStatsService.DEFAULT_TYPES);
        withLeave.add("请假");
        Map<String, Object> both = compute(rows, withLeave, true, null, 3);
        assertEquals(2, ov(both).get("outingSlots"));
    }

    @Test
    @DisplayName("月均折算 ≥3 次判为高频，部门高频人数与部门排序正确")
    void highFreqAndDeptRanking() {
        List<OutingStatsCalculator.FixRow> rows = new ArrayList<>();
        for (int d : List.of(2, 3, 4, 8)) { // 均为工作日（12-05 为周六，不计入分子）
            rows.add(row("A1", String.format("2026-12-%02d", d), 1, "出差", "调研"));
        }
        rows.add(row("A2", "2026-12-02", 2, "开会", "会议"));
        Map<String, Object> r = compute(rows, OutingStatsService.DEFAULT_TYPES, true, null, 3);
        assertEquals(5, ov(r).get("outingSlots"));
        assertEquals(1, ov(r).get("highFreqCount"));
        assertEquals("税务局", depts(r).get(0).get("department"));
        assertEquals(1, depts(r).get(0).get("highFreqCount"));
        assertEquals(4, ((Number) persons(r).get(0).get("outingSlots")).intValue()); // A1=4, A2=1
        assertTrue(Boolean.TRUE.equals(persons(r).get(0).get("highFreq")));
        assertFalse(Boolean.TRUE.equals(persons(r).get(1).get("highFreq")));
    }

    @Test
    @DisplayName("个人排行权限：无授权时 persons 为空但部门汇总完整")
    void personalRankingPermissionGate() {
        List<OutingStatsCalculator.FixRow> rows = List.of(row("A1", "2026-12-02", 1, "外出", "办事"));
        Map<String, Object> hidden = compute(rows, OutingStatsService.DEFAULT_TYPES, false, null, 3);
        assertTrue(persons(hidden).isEmpty());
        assertEquals(1, ov(hidden).get("outingSlots"));
        assertEquals(1, depts(hidden).size());
        assertEquals(Boolean.FALSE, ((Map<?, ?>) hidden.get("permission")).get("canSeePersons"));
    }

    @Test
    @DisplayName("部门筛选与旧 period 文本兼容（morning -> 时段1）")
    void deptFilterAndLegacyPeriod() {
        List<OutingStatsCalculator.FixRow> rows = List.of(
            new OutingStatsCalculator.FixRow("A1", "2026-12-02", null, "morning", "外出", "办事"),
            row("A2", "2026-12-02", 2, "外出", "办事"));
        Map<String, Object> r = compute(rows, OutingStatsService.DEFAULT_TYPES, true, "税务局", 3);
        assertEquals(1, ov(r).get("outingSlots"));
        assertEquals(1, depts(r).size());
        assertEquals("税务局", depts(r).get(0).get("department"));
    }

    @Test
    @DisplayName("部门筛选时总览分母同步收窄：在职基数与外出率只按所选部门计算")
    void deptFilterNarrowsDenominator() {
        List<OutingStatsCalculator.FixRow> rows = List.of(
            row("A1", "2026-12-02", 1, "外出", "办事"),
            row("A2", "2026-12-02", 1, "外出", "办事"));
        Map<String, Object> all = compute(rows, OutingStatsService.DEFAULT_TYPES, true, null, 3);
        assertEquals(20, ((Number) ov(all).get("activeHeadcount")).intValue());
        assertEquals(0.0023, ((Number) ov(all).get("rate")).doubleValue(), 1e-6); // 2/(20*44)

        Map<String, Object> onlyTax = compute(rows, OutingStatsService.DEFAULT_TYPES, true, "税务局", 3);
        assertEquals(1, ov(onlyTax).get("outingSlots"));
        assertEquals(10, ((Number) ov(onlyTax).get("activeHeadcount")).intValue());
        assertEquals(0.0023, ((Number) ov(onlyTax).get("rate")).doubleValue(), 1e-6); // 1/(10*44)
    }

    @Test
    @DisplayName("外出率分子只算在职人员：离职人员记录计入时段数但不进外出率，个人外出率为空")
    void inactiveExcludedFromRate() {
        List<OutingStatsCalculator.FixRow> rows = List.of(
            row("A1", "2026-12-02", 1, "外出", "办事"),
            row("A1", "2026-12-03", 1, "外出", "办事"),
            row("A2", "2026-12-02", 1, "外出", "办事"));
        Set<String> active = new HashSet<>(List.of("A2"));
        Map<String, Object> r = compute(rows, OutingStatsService.DEFAULT_TYPES, true, null, 3, active);
        assertEquals(3, ov(r).get("outingSlots"));
        // 总览外出率只算在职 A2：1/(20*44)
        assertEquals(0.0011, ((Number) ov(r).get("rate")).doubleValue(), 1e-6);
        // 税务局（A1 已离职）外出率 0，但保留外出时段数
        Map<String, Object> tax = depts(r).stream().filter(d -> "税务局".equals(d.get("department"))).findFirst().orElseThrow();
        assertEquals(2, tax.get("outingSlots"));
        assertEquals(0.0, ((Number) tax.get("rate")).doubleValue(), 1e-9);
        // 个人排行：A1 离职 rate=null，A2 在职有值
        Map<String, Object> a1 = persons(r).stream().filter(p -> "A1".equals(p.get("attNumber"))).findFirst().orElseThrow();
        Map<String, Object> a2 = persons(r).stream().filter(p -> "A2".equals(p.get("attNumber"))).findFirst().orElseThrow();
        assertNull(a1.get("rate"));
        assertEquals(Boolean.FALSE, a1.get("active"));
        assertEquals(0.0227, ((Number) a2.get("rate")).doubleValue(), 1e-6); // 1/44
    }

    @Test
    @DisplayName("周末/节假日修正不计入分子：分子与分母使用同一套工作日集合")
    void nonWorkdayFixesExcludedFromNumerator() {
        // 2026-12-05 周六不在 WORKDAYS 中；2026-12-07 周一在 WORKDAYS 中
        Set<LocalDate> workdays = new HashSet<>(WORKDAYS);
        workdays.remove(LocalDate.of(2026, 12, 7)); // 模拟 12-07 为法定节假日
        List<OutingStatsCalculator.FixRow> rows = List.of(
            row("A1", "2026-12-05", 1, "外出", "周末办事"),
            row("A1", "2026-12-07", 1, "外出", "节假日办事"),
            row("A1", "2026-12-07", 2, "出差", "节假日出差"),
            row("A1", "2026-12-08", 1, "外出", "工作日办事"));
        Map<String, Object> r = OutingStatsCalculator.compute(rows,
            map("A1", "张三"), map("A1", "税务局"),
            headcount("税务局", "10"), Set.of("A1"),
            workdays, 2, START, END, OutingStatsService.DEFAULT_TYPES, null, 3, true);

        assertEquals(1, ov(r).get("outingSlots"), "分子只保留工作日 12-08 的 1 个时段");
        assertEquals(1, ((Map<?, ?>) ov(r).get("typeCounts")).size());
        assertEquals(1, ((Map<?, ?>) ov(r).get("typeCounts")).get("外出"));
        assertEquals(workdays.size(), ov(r).get("workdays"));
        assertEquals(1, persons(r).size());
        assertEquals(1, persons(r).get(0).get("outingSlots"));
        assertEquals(1, ((List<?>) r.get("trend")).size(), "趋势也不应出现非工作日修正");
        assertEquals("2026-12-08", ((Map<?, ?>) ((List<?>) r.get("trend")).get(0)).get("date"));
        assertEquals(0.0238, ((Number) ((Map<?, ?>) persons(r).get(0)).get("rate")).doubleValue(), 1e-6);
    }

    @Test
    @DisplayName("同人同日同 slot 多条不同 fixType：putIfAbsent 保留输入最早一条（配合 SQL id 升序）")
    void firstRowWinsForDuplicateSlot() {
        List<OutingStatsCalculator.FixRow> rows = List.of(
            row("A1", "2026-12-02", 1, "外出", "最早写入-外出"),
            row("A1", "2026-12-02", 1, "开会", "后写入-开会"),
            row("A1", "2026-12-02", 2, "出差", "下午出差"));
        Map<String, Object> r = compute(rows, OutingStatsService.DEFAULT_TYPES, true, null, 3);
        assertEquals(2, ov(r).get("outingSlots"));
        Map<?, ?> tc = (Map<?, ?>) ov(r).get("typeCounts");
        assertEquals(1, tc.get("外出"));
        assertEquals(1, tc.get("出差"));
        assertFalse(tc.containsKey("开会"), "重复 slot 的后写入类型不应覆盖最早一条");
    }
}

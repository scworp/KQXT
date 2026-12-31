package com.att.service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 外出频率统计纯函数聚合器（无 Spring 依赖，供 {@link OutingStatsService} 与单测复用）。
 * <p>
 * 用户口径（2026-12-25 拍板）：
 * <ul>
 *   <li>统计范围：外出 / 出差 / 开会；请假默认单列，可由前端勾选纳入；</li>
 *   <li>计数单位：<b>半天/时段</b>——同一人同一天上午、下午各算 1 次（按 {@code (attNumber, date, periodNo)} 去重），
 *       不按 att_status_fix 的统计点条数重复计数；</li>
 *   <li>频率分母：区间内应出勤工作日 × 每日时段数（个人）或 × 部门在职人数（部门），
 *      排除休息日与法定节假日、纳入调休补班；分子（外出时段数）按同一套工作日集合过滤，
 *      周末/节假日的核销修正不计入分子；</li>
 *   <li>「经常外出」：按月均折算时段数 ≥ 阈值（默认 3，可切换 2/3/5）；</li>
 *   <li>个人排行仅在 {@code canSeePersons=true} 时返回，由服务端按 {@code fix.mark.hide} 判定，
 *      避免绕过「修正痕隐藏」策略。</li>
 * </ul>
 */
public final class OutingStatsCalculator {

    private OutingStatsCalculator() { }

    /** 一行已通过隐藏过滤的核销记录 */
    public record FixRow(String attNumber, String date, Integer periodNo,
                         String period, String fixType, String remark) { }

    /** 统计点去重键：人 + 日期 + 半天/时段 */
    private record SlotKey(String attNumber, String date, int periodNo) { }

    /** 单个统计点归属的半天/时段号：优先 periodNo，兼容旧 period 文本 */
    public static int periodNoOf(FixRow row) {
        if (row.periodNo() != null && row.periodNo() > 0) return row.periodNo();
        String p = row.period() == null ? "" : row.period().trim();
        if (p.startsWith("morning")) return 1;
        if (p.startsWith("afternoon")) return 2;
        if (p.matches("^[0-9]+_.*")) {
            try { return Integer.parseInt(p.substring(0, p.indexOf('_'))); } catch (Exception ignored) { /* fall through */ }
        }
        return 0;
    }

    /** 部门名归一：空串/空白与 null 同为「未分配部门」 */
    public static String normalizeDept(String dept) {
        return dept == null || dept.isBlank() ? "未分配部门" : dept.trim();
    }

    /**
     * 执行聚合。
     *
     * @param fixes             已通过隐藏规则过滤的核销明细（不限类型，内部按 types 过滤）
     * @param nameByAtt         考勤号 -> 姓名（含已删除/离职人员）
     * @param deptByAtt         考勤号 -> 当前部门（含已删除/离职人员）
     * @param activeCountByDept 部门 -> 在职人数（分母，deleted=0 且 status=1）
     * @param activeAtt         在职考勤号集合（外出率/人均月均的分子只算在职人员；null 表示全部视为在职）
     * @param workdays          区间内应出勤工作日集合
     * @param periodsPerDay     每日启用时段数（当前生产为 2：上午/下午）
     * @param types             参与统计的类型集合，如 外出/出差/开会（可含请假）
     * @param departmentFilter  部门筛选（null/空表示全部；支持一级部门含下级）
     * @param threshold         「经常外出」月均阈值
     * @param canSeePersons     当前查看者是否可见个人排行
     */
    public static Map<String, Object> compute(List<FixRow> fixes,
                                              Map<String, String> nameByAtt,
                                              Map<String, String> deptByAtt,
                                              Map<String, Integer> activeCountByDept,
                                              Set<String> activeAtt,
                                              Set<LocalDate> workdays,
                                              int periodsPerDay,
                                              LocalDate start, LocalDate end,
                                              Set<String> types,
                                              String departmentFilter,
                                              int threshold,
                                              boolean canSeePersons) {
        long rangeDays = Math.max(1, ChronoUnit.DAYS.between(start, end) + 1);
        double monthlyFactor = 30.0 / rangeDays;
        boolean hasActive = activeAtt != null;
        Set<String> deptScope = departmentFilter == null || departmentFilter.isBlank()
            ? null : new HashSet<>(Arrays.asList(departmentFilter.split(",")));

        // 1) 分子与分母取同一套工作日集合：先排除周末/节假日修正，再按 types 过滤 + 部门筛选，
        //    最后按 (人, 日期, 半天/时段) 去重（保持输入顺序，putIfAbsent 使最早一条生效）
        Map<SlotKey, FixRow> slotMap = new LinkedHashMap<>();
        for (FixRow f : fixes) {
            if (f == null || f.attNumber() == null || f.date() == null) continue;
            LocalDate date = LocalDate.parse(f.date());
            if (workdays != null && !workdays.contains(date)) continue;
            if (types != null && !types.isEmpty() && !types.contains(f.fixType())) continue;
            String dept = normalizeDept(deptByAtt.get(f.attNumber()));
            if (deptScope != null && !deptScope.contains(dept)) continue;
            int pn = periodNoOf(f);
            if (pn <= 0) continue;
            slotMap.putIfAbsent(new SlotKey(f.attNumber(), f.date(), pn), f);
        }

        // 2) 按人、按部门、按日期聚合
        Map<String, PersonAcc> personAcc = new LinkedHashMap<>();
        Map<String, DeptAcc> deptAcc = new LinkedHashMap<>();
        Map<String, Integer> typeCounts = new LinkedHashMap<>();
        Map<LocalDate, Set<String>> personsByDate = new TreeMap<>();
        Map<LocalDate, Integer> slotsByDate = new TreeMap<>();
        Set<String> personDays = new HashSet<>();
        int totalActiveSlots = 0;

        for (Map.Entry<SlotKey, FixRow> e : slotMap.entrySet()) {
            FixRow f = e.getValue();
            String att = f.attNumber();
            String dept = normalizeDept(deptByAtt.get(att));
            String name = nameByAtt.getOrDefault(att, "");
            String type = f.fixType() == null || f.fixType().isBlank() ? "其他" : f.fixType();
            LocalDate date = LocalDate.parse(f.date());

            personDays.add(att + "|" + f.date());
            typeCounts.merge(type, 1, Integer::sum);
            slotsByDate.merge(date, 1, Integer::sum);
            personsByDate.computeIfAbsent(date, k -> new HashSet<>()).add(att);

            boolean active = !hasActive || activeAtt.contains(att);
            PersonAcc pa = personAcc.computeIfAbsent(att,
                k -> new PersonAcc(att, name, dept));
            pa.slots++;
            if (active) { pa.activeSlots++; totalActiveSlots++; }
            pa.typeCounts.merge(type, 1, Integer::sum);
            pa.dates.add(date);
            pa.reasons.add(cleanReason(f.remark()));
            if (pa.lastDate == null || date.isAfter(pa.lastDate)) pa.lastDate = date;

            DeptAcc da = deptAcc.computeIfAbsent(dept, k -> new DeptAcc(dept));
            da.slots++;
            if (active) da.activeSlots++;
        }
        // 人天按部门去重
        Map<String, Set<String>> pdByDept = new HashMap<>();
        for (SlotKey k : slotMap.keySet()) {
            pdByDept.computeIfAbsent(normalizeDept(deptByAtt.get(k.attNumber())), x -> new HashSet<>())
                .add(k.attNumber() + "|" + k.date());
        }
        for (Map.Entry<String, Set<String>> e : pdByDept.entrySet()) {
            deptAcc.computeIfAbsent(e.getKey(), DeptAcc::new).personDays = e.getValue().size();
        }

        int totalSlots = slotMap.size();
        int workdayCount = workdays.size();
        int perPersonDenom = Math.max(1, workdayCount * Math.max(1, periodsPerDay));

        // 3) 部门表（含无外出但有在职人数的部门吗？只显示发生外出的部门 + 筛选部门本身）
        //    外出率分子只算在职人员：历史离职/删除人员的核销仍计入外出时段数与排行，但不进外出率分子，
        //    否则"分子含全员历史、分母只有在职"会算出 >100% 的外出率。
        List<Map<String, Object>> deptRows = new ArrayList<>();
        for (DeptAcc da : deptAcc.values()) {
            int headcount = activeCountByDept.getOrDefault(da.dept, 0);
            int denom = headcount * perPersonDenom;
            double rate = denom > 0 ? round4(da.activeSlots * 1.0 / denom) : 0.0;
            double monthly = round2(da.slots * monthlyFactor);
            double avg = headcount > 0 ? round2(da.slots * 1.0 / headcount) : 0.0;
            int highFreq = 0, coveredPersons = 0;
            for (PersonAcc pa : personAcc.values()) {
                if (!da.dept.equals(pa.dept)) continue;
                coveredPersons++;
                if (round2(pa.slots * monthlyFactor) >= threshold) highFreq++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("department", da.dept);
            m.put("personCount", headcount);
            m.put("outingPersons", coveredPersons);
            m.put("outingSlots", da.slots);
            m.put("outingPersonDays", da.personDays);
            m.put("avgPerPerson", avg);
            m.put("monthlyAvg", monthly);
            m.put("rate", rate);
            m.put("highFreqCount", highFreq);
            m.put("share", totalSlots > 0 ? round4(da.slots * 1.0 / totalSlots) : 0.0);
            deptRows.add(m);
        }
        deptRows.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("outingSlots")).reversed()
            .thenComparing(m -> String.valueOf(m.get("department"))));

        // 4) 个人排行（仅授权账号返回）
        List<Map<String, Object>> personRows = new ArrayList<>();
        int highFreqTotal = 0;
        for (PersonAcc pa : personAcc.values()) {
            double monthly = round2(pa.slots * monthlyFactor);
            boolean high = monthly >= threshold;
            if (high) highFreqTotal++;
            if (!canSeePersons) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("attNumber", pa.att);
            m.put("name", pa.name);
            m.put("department", pa.dept);
            m.put("outingSlots", pa.slots);
            m.put("outingPersonDays", pa.dates.size());
            m.put("monthlyAvg", monthly);
            boolean active = !hasActive || activeAtt.contains(pa.att);
            m.put("active", active);
            // 离职/删除人员的外出率无现时分母，返回 null 由前端显示「—」；时段数仍保留供历史追溯
            m.put("rate", active ? round4(pa.slots * 1.0 / perPersonDenom) : null);
            m.put("highFreq", high);
            m.put("lastDate", pa.lastDate == null ? "" : pa.lastDate.toString());
            m.put("mainReasons", topReasons(pa.reasons));
            personRows.add(m);
        }
        personRows.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("outingSlots")).reversed()
            .thenComparing(m -> String.valueOf(m.get("attNumber"))));

        // 5) 按日期趋势
        List<Map<String, Object>> trend = new ArrayList<>();
        for (LocalDate d : slotsByDate.keySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", d.toString());
            m.put("slots", slotsByDate.get(d));
            m.put("persons", personsByDate.get(d).size());
            trend.add(m);
        }

        // 6) 总览（分母：统计范围内部门的在职人数合计 × 工作日 × 时段数；筛选部门时同步收窄）
        int activeTotal = activeCountByDept.entrySet().stream()
            .filter(e -> deptScope == null || deptScope.contains(e.getKey()))
            .mapToInt(Map.Entry::getValue).sum();
        double denomTotal = (double) activeTotal * perPersonDenom;
        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("outingSlots", totalSlots);
        overview.put("outingPersonDays", personDays.size());
        overview.put("personCount", personAcc.size());
        overview.put("deptCount", deptAcc.size());
        overview.put("highFreqCount", highFreqTotal);
        overview.put("avgMonthlyPerPerson", activeTotal > 0
            ? round2(totalActiveSlots * monthlyFactor / activeTotal) : 0.0);
        overview.put("dailyAvg", round2(totalSlots * 1.0 / rangeDays));
        overview.put("rate", denomTotal > 0 ? round4(totalActiveSlots / denomTotal) : 0.0);
        overview.put("typeCounts", typeCounts);
        overview.put("workdays", workdayCount);
        overview.put("periodsPerDay", periodsPerDay);
        overview.put("activeHeadcount", activeTotal);

        Map<String, Object> permission = new LinkedHashMap<>();
        permission.put("canSeePersons", canSeePersons);
        permission.put("threshold", threshold);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("startDate", start.toString());
        meta.put("endDate", end.toString());
        meta.put("rangeDays", rangeDays);
        meta.put("monthlyFactor", round4(monthlyFactor));
        meta.put("types", types == null ? List.of() : new ArrayList<>(types));
        meta.put("department", departmentFilter == null ? "" : departmentFilter);
        meta.put("rateBasis", "外出率与人均月均按在职人员口径：在职人员外出时段数 ÷（在职人数 × 应出勤工作日 × 每日时段数）；"
            + "分子与分母使用同一套应出勤工作日集合（排除周末/节假日、纳入调休补班）；"
            + "外出时段数/人天/排行含历史离职人员记录");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("overview", overview);
        result.put("departments", deptRows);
        result.put("persons", personRows);
        result.put("trend", trend);
        result.put("permission", permission);
        result.put("meta", meta);
        return result;
    }

    /** 清掉导入模板自带的时段前缀与 HH:mm-HH:mm 区间，便于事由词频汇总 */
    private static String cleanReason(String remark) {
        if (remark == null || remark.isBlank()) return "";
        String s = remark.trim().replaceAll("^\\[[^]]*\\]\\s*", "")
            .replaceAll("^\\d{1,2}:\\d{2}\\s*[-~]\\s*\\d{1,2}:\\d{2}\\s*", "").trim();
        return s.isEmpty() ? "未填事由" : s;
    }

    private static String topReasons(List<String> reasons) {
        if (reasons.isEmpty()) return "";
        return reasons.stream().filter(s -> !s.isEmpty())
            .collect(Collectors.groupingBy(s -> s, LinkedHashMap::new, Collectors.counting()))
            .entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .limit(3).map(Map.Entry::getKey).collect(Collectors.joining("、"));
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    private static final class PersonAcc {
        final String att, name, dept;
        int slots;
        int activeSlots;
        LocalDate lastDate;
        final Map<String, Integer> typeCounts = new LinkedHashMap<>();
        final Set<LocalDate> dates = new HashSet<>();
        final List<String> reasons = new ArrayList<>();
        PersonAcc(String att, String name, String dept) {
            this.att = att; this.name = name; this.dept = dept;
        }
    }

    private static final class DeptAcc {
        final String dept;
        int slots, activeSlots, personDays;
        DeptAcc(String dept) { this.dept = dept; }
    }
}

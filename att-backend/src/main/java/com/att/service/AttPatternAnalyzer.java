package com.att.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 异常模式分析（纯函数，只读入参与返回结果，不做任何 IO）。
 * <p>
 * 把「日报表」变成「预警」：除原有的个人连续迟到 / 频繁缺卡外，补上
 * 部门异常聚集、固定周几异常、规则健康度、设备漏采四类。
 * <p>
 * 设计约束：
 * <ul>
 *   <li><b>只提示、不改判定</b>：本类不写库、不影响任何统计点状态；</li>
 *   <li><b>阈值集中且可解释</b>：所有样本下限/比例阈值都是本类常量，详情里回显样本数与占比，
 *       看板「阈值说明」引用同一组数字，避免出现"系统说有异常但不知道为什么"；</li>
 *   <li><b>宁缺毋滥</b>：部门/周几用「相对全公司」的差值判定，规则设绝对与相对双轨，
 *       设备要求"此前上午有数据、之后连续多个有数据的工作日没有"，避免把停用设备或数据整体断档报成漏采。</li>
 * </ul>
 */
public final class AttPatternAnalyzer {

    private AttPatternAnalyzer() {
    }

    // ======================= 口径与阈值 =======================

    /** 部门异常聚集：最少样本（人天） */
    public static final int MIN_DEPT_SAMPLE = 20;
    /** 部门异常聚集：异常率须高于全公司至少 15 个百分点 */
    public static final double DEPT_GAP = 0.15;
    /** 部门异常聚集最多提示条数 */
    public static final int MAX_DEPT_FINDINGS = 3;

    /** 固定周几：该周几最少样本（人天）与最少出现次数 */
    public static final int MIN_WEEKDAY_SAMPLE = 20;
    public static final int MIN_WEEKDAY_OCCURRENCES = 3;
    /** 固定周几：异常率须高于其余工作日平均至少 15 个百分点 */
    public static final double WEEKDAY_GAP = 0.15;
    public static final int MAX_WEEKDAY_FINDINGS = 2;

    /** 规则健康度：相对判定最少样本（人天） */
    public static final int MIN_RULE_SAMPLE = 20;
    /** 规则健康度：绝对判定——异常率 ≥ 80% 且样本 ≥ 30 人天（单条全局规则配错也会被抓到） */
    public static final int RULE_ABSOLUTE_SAMPLE = 30;
    public static final double RULE_ABSOLUTE_RATE = 0.80;
    /** 规则健康度：相对判定——异常率 ≥ 30%、≥ 全公司 2 倍、且高出全公司 ≥ 15 个百分点 */
    public static final double RULE_RELATIVE_RATE = 0.30;
    public static final double RULE_RELATIVE_FACTOR = 2.0;
    public static final double RULE_RELATIVE_GAP = 0.15;
    public static final int MAX_RULE_FINDINGS = 3;

    /** 设备漏采：上午时段（固定 06:00–11:00），此前至少 3 个工作日该时段有数据才认为"在用" */
    public static final int DEVICE_MIN_MORNING_DAYS = 3;
    /** 设备漏采：此后连续 ≥3 个「有打卡数据的工作日」上午无该机器记录 */
    public static final int DEVICE_GAP_DAYS = 3;
    public static final int MAX_DEVICE_FINDINGS = 5;

    // ======================= 总入口 =======================

    /**
     * @param rows              computeRange 产出的近 30 天人员日判定行（仅工作日）
     * @param machineDayStats   att_record 按「日期×机器」聚合：d / machineNo / morning / total
     * @param workdays          本次统计涉及的工作日（来自 rows 的 date，已排除休息日与节假日）
     * @return 统一结构的提示项：scope / kind / subject / detail（个人项额外保留 attNumber/personName/department）
     */
    public static List<Map<String, Object>> analyze(List<Map<String, Object>> rows,
                                                    List<Map<String, Object>> machineDayStats,
                                                    Set<LocalDate> workdays) {
        return analyze(rows, machineDayStats, workdays, Collections.emptySet());
    }

    /**
     * @param whitelistAttNumbers 启用白名单人员考勤号：异常模式提示不统计这类人员。
     *                            白名单视同出勤，其缺卡属于白名单卡片生成/维护问题，
     *                            不应报成个人异常或拉高部门/规则/全公司异常率。
     */
    public static List<Map<String, Object>> analyze(List<Map<String, Object>> rows,
                                                    List<Map<String, Object>> machineDayStats,
                                                    Set<LocalDate> workdays,
                                                    Set<String> whitelistAttNumbers) {
        List<Map<String, Object>> effective = excludeWhitelist(rows, whitelistAttNumbers);
        List<Map<String, Object>> findings = new ArrayList<>();
        if (effective == null || effective.isEmpty()) return findings;
        double overall = overallRate(effective);
        // 顺序：系统级预警（规则/部门/周几/设备）在前，个人名单在后，便于先看"环境问题"
        findings.addAll(rulePatterns(effective, overall));
        findings.addAll(deptPatterns(effective, overall));
        findings.addAll(weekdayPatterns(effective));
        findings.addAll(devicePatterns(machineDayStats, workdays));
        findings.addAll(personPatterns(effective));
        return findings;
    }

    /** 剔除启用白名单人员的人天行（仅影响异常模式提示，不改变日汇总/异常页判定口径） */
    private static List<Map<String, Object>> excludeWhitelist(List<Map<String, Object>> rows,
                                                              Set<String> whitelistAttNumbers) {
        if (rows == null || whitelistAttNumbers == null || whitelistAttNumbers.isEmpty()) return rows;
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            if (r == null) continue;
            String att = str(r.get("attNumber"));
            if (att != null && whitelistAttNumbers.contains(att.trim())) continue;
            out.add(r);
        }
        return out;
    }

    // ======================= 各维度分析 =======================

    /** 个人：连续迟到≥3 个工作日 / 全天缺卡≥3 天（沿用原有口径） */
    static List<Map<String, Object>> personPatterns(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> byPerson = new TreeMap<>();
        for (Map<String, Object> r : rows) {
            byPerson.computeIfAbsent(str(r.get("attNumber")), k -> new ArrayList<>()).add(r);
        }
        List<Map<String, Object>> findings = new ArrayList<>();
        for (List<Map<String, Object>> list : byPerson.values()) {
            list.sort(Comparator.comparing(r -> (LocalDate) r.get("date")));
            Map<String, Object> sample = list.get(list.size() - 1);
            int streak = 0, best = 0, missDays = 0;
            boolean prevLate = false;
            for (Map<String, Object> d : list) {
                boolean late = num(d.get("lateCount")) > 0;
                if (late) {
                    // computeRange 只返回工作日、且每人每个工作日固定一行，
                    // 因此 list 中相邻即"连续工作日"：跨周末（周五→周一）不会断连。
                    streak = prevLate ? streak + 1 : 1;
                    best = Math.max(best, streak);
                }
                int pointCount = d.get("points") instanceof List<?> pts ? pts.size() : 0;
                int missingCount = num(d.get("missingCount"));
                if (pointCount > 0 && missingCount >= pointCount) missDays++; // 全天所有统计点均缺卡
                prevLate = late;
            }
            if (best >= 3) findings.add(personFinding(sample, "CONSECUTIVE_LATE", "连续 " + best + " 天迟到"));
            if (missDays >= 3) findings.add(personFinding(sample, "FREQUENT_MISSING", "近30天全天缺卡 " + missDays + " 天"));
        }
        return findings;
    }

    /** 部门：异常率显著高于全公司且样本足够 → 可能是班次/规则不匹配或批量漏卡 */
    static List<Map<String, Object>> deptPatterns(List<Map<String, Object>> rows, double overall) {
        Map<String, Agg> agg = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            agg.computeIfAbsent(normalizeDept(r.get("department")), k -> new Agg()).add(r);
        }
        List<Map.Entry<String, Agg>> hit = new ArrayList<>();
        for (Map.Entry<String, Agg> e : agg.entrySet()) {
            Agg a = e.getValue();
            if (a.sample >= MIN_DEPT_SAMPLE && a.rate() >= overall + DEPT_GAP) hit.add(e);
        }
        hit.sort((x, y) -> {
            int c = Double.compare(y.getValue().rate(), x.getValue().rate());
            return c != 0 ? c : Integer.compare(y.getValue().sample, x.getValue().sample);
        });
        List<Map<String, Object>> findings = new ArrayList<>();
        for (int i = 0; i < Math.min(MAX_DEPT_FINDINGS, hit.size()); i++) {
            Map.Entry<String, Agg> e = hit.get(i);
            Agg a = e.getValue();
            findings.add(finding("DEPT", "DEPT_CLUSTER", e.getKey(),
                "近30天应出勤 " + a.sample + " 人天，异常 " + a.abnormal + " 人天（" + pct(a.rate())
                    + "），全公司 " + pct(overall) + "；" + a.counts()
                    + "。建议核对该部门人员的班次/规则窗口是否匹配，并排查是否批量漏卡"));
        }
        return findings;
    }

    /** 固定周几：某一星期几的异常率显著高于其余工作日 */
    static List<Map<String, Object>> weekdayPatterns(List<Map<String, Object>> rows) {
        Map<Integer, Agg> agg = new TreeMap<>();
        Map<Integer, Set<LocalDate>> occurrences = new HashMap<>();
        int totalSample = 0, totalAbnormal = 0;
        for (Map<String, Object> r : rows) {
            Object dv = r.get("date");
            if (!(dv instanceof LocalDate d)) continue;
            int dow = d.getDayOfWeek().getValue(); // 1=周一 ... 7=周日
            if (dow > 5) continue; // 周末（调休上班）不参与"固定周几"模式，避免样本过少造成误报
            agg.computeIfAbsent(dow, k -> new Agg()).add(r);
            occurrences.computeIfAbsent(dow, k -> new HashSet<>()).add(d);
            totalSample++;
            if (Boolean.TRUE.equals(r.get("abnormal"))) totalAbnormal++;
        }
        List<Object[]> hit = new ArrayList<>();
        for (Map.Entry<Integer, Agg> e : agg.entrySet()) {
            int dow = e.getKey();
            Agg a = e.getValue();
            if (a.sample < MIN_WEEKDAY_SAMPLE) continue;
            if (occurrences.get(dow).size() < MIN_WEEKDAY_OCCURRENCES) continue;
            int otherSample = totalSample - a.sample;
            if (otherSample <= 0) continue;
            double otherRate = (double) (totalAbnormal - a.abnormal) / otherSample;
            if (a.rate() >= otherRate + WEEKDAY_GAP) {
                hit.add(new Object[]{dow, a, otherRate, a.rate() - otherRate});
            }
        }
        hit.sort((x, y) -> Double.compare((Double) y[3], (Double) x[3]));
        List<Map<String, Object>> findings = new ArrayList<>();
        for (int i = 0; i < Math.min(MAX_WEEKDAY_FINDINGS, hit.size()); i++) {
            int dow = (Integer) hit.get(i)[0];
            Agg a = (Agg) hit.get(i)[1];
            double otherRate = (Double) hit.get(i)[2];
            String name = weekdayName(dow);
            findings.add(finding("WEEKDAY", "WEEKDAY_SPIKE", name,
                "近30天" + name + "异常率 " + pct(a.rate()) + "（" + a.abnormal + "/" + a.sample
                    + " 人天），其余工作日 " + pct(otherRate) + "；" + a.counts()
                    + "。建议排查是否与固定会议、排班或集中外勤有关"));
        }
        return findings;
    }

    /** 规则健康度：某条规则下异常率畸高 → 优先怀疑规则窗口/适用范围配错 */
    static List<Map<String, Object>> rulePatterns(List<Map<String, Object>> rows, double overall) {
        Map<String, Agg> agg = new LinkedHashMap<>();
        Map<String, String> names = new HashMap<>();
        for (Map<String, Object> r : rows) {
            Object rn = r.get("ruleName");
            if (rn == null || String.valueOf(rn).isBlank()) continue; // 没有规则归属的行不参与规则健康度
            Object rid = r.get("ruleId");
            Object ver = r.get("ruleVersion");
            String key = (rid == null ? "-" : String.valueOf(rid)) + "|" + rn + "|" + ver;
            agg.computeIfAbsent(key, k -> new Agg()).add(r);
            names.putIfAbsent(key, rn + (ver == null ? "" : " v" + ver));
        }
        List<Map.Entry<String, Agg>> hit = new ArrayList<>();
        for (Map.Entry<String, Agg> e : agg.entrySet()) {
            Agg a = e.getValue();
            double rate = a.rate();
            boolean absolute = a.sample >= RULE_ABSOLUTE_SAMPLE && rate >= RULE_ABSOLUTE_RATE;
            boolean relative = a.sample >= MIN_RULE_SAMPLE && rate >= RULE_RELATIVE_RATE
                && rate >= overall * RULE_RELATIVE_FACTOR && rate - overall >= RULE_RELATIVE_GAP;
            if (absolute || relative) hit.add(e);
        }
        hit.sort((x, y) -> Double.compare(y.getValue().rate(), x.getValue().rate()));
        List<Map<String, Object>> findings = new ArrayList<>();
        for (int i = 0; i < Math.min(MAX_RULE_FINDINGS, hit.size()); i++) {
            Map.Entry<String, Agg> e = hit.get(i);
            Agg a = e.getValue();
            findings.add(finding("RULE", "RULE_UNHEALTHY", names.get(e.getKey()),
                "近30天该规则适用 " + a.sample + " 人天，异常 " + a.abnormal + " 人天（" + pct(a.rate())
                    + "），全公司 " + pct(overall) + "；" + a.counts()
                    + "。异常率畸高，建议核对规则窗口时间、生效范围与节假日设置"));
        }
        return findings;
    }

    /**
     * 设备漏采：某机器此前在上午时段有数据，随后连续多个「有打卡数据的工作日」上午没有任何该机器记录。
     * <p>
     * 用「有数据的工作日」而不是自然工作日计算空档：若某天全员都没有任何数据（断网/未导入），
     * 那是整体数据断档，不应把所有设备都报成漏采。
     */
    static List<Map<String, Object>> devicePatterns(List<Map<String, Object>> machineDayStats,
                                                    Set<LocalDate> workdays) {
        if (machineDayStats == null || machineDayStats.isEmpty() || workdays == null || workdays.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, TreeMap<LocalDate, int[]>> byMachine = new HashMap<>();
        Set<LocalDate> dataDays = new TreeSet<>();
        for (Map<String, Object> s : machineDayStats) {
            String dstr = str(s.get("d"));
            if (dstr == null || dstr.length() < 10) continue;
            LocalDate d;
            try {
                d = LocalDate.parse(dstr.substring(0, 10));
            } catch (Exception e) {
                continue;
            }
            if (!workdays.contains(d)) continue;
            String machine = str(s.get("machineNo"));
            if (machine == null || machine.isBlank()) continue;
            int morning = num(s.get("morning"));
            int total = num(s.get("total"));
            byMachine.computeIfAbsent(machine, k -> new TreeMap<>()).put(d, new int[]{morning, total});
            if (total > 0) dataDays.add(d);
        }

        List<Map<String, Object>> candidates = new ArrayList<>();
        for (Map.Entry<String, TreeMap<LocalDate, int[]>> e : byMachine.entrySet()) {
            TreeMap<LocalDate, int[]> days = e.getValue();
            int morningDays = 0;
            LocalDate lastMorning = null;
            for (Map.Entry<LocalDate, int[]> de : days.entrySet()) {
                if (de.getValue()[0] > 0) {
                    morningDays++;
                    lastMorning = de.getKey();
                }
            }
            if (morningDays < DEVICE_MIN_MORNING_DAYS || lastMorning == null) continue;
            int gap = 0, gapRecords = 0;
            for (LocalDate d : dataDays) {
                if (d.isAfter(lastMorning)) {
                    gap++;
                    int[] v = days.get(d);
                    if (v != null) gapRecords += v[1];
                }
            }
            if (gap < DEVICE_GAP_DAYS) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("machineNo", e.getKey());
            c.put("gap", gap);
            c.put("morningDays", morningDays);
            c.put("lastMorning", lastMorning.toString());
            c.put("gapRecords", gapRecords);
            candidates.add(c);
        }
        candidates.sort((a, b) -> {
            int c = Integer.compare((Integer) b.get("gap"), (Integer) a.get("gap"));
            if (c != 0) return c;
            return String.valueOf(a.get("machineNo")).compareTo(String.valueOf(b.get("machineNo")));
        });

        List<Map<String, Object>> findings = new ArrayList<>();
        for (int i = 0; i < Math.min(MAX_DEVICE_FINDINGS, candidates.size()); i++) {
            Map<String, Object> c = candidates.get(i);
            int gap = (Integer) c.get("gap");
            int gapRecords = (Integer) c.get("gapRecords");
            String tail = gapRecords > 0
                ? "；空档期内该机器仍有 " + gapRecords + " 条非上午时段记录（疑似按时段漏采）"
                : "；空档期内该机器无任何记录（可能断网或已停用）";
            findings.add(finding("DEVICE", "DEVICE_MISSING", "机器号 " + c.get("machineNo"),
                "最近连续 " + gap + " 个有打卡数据的工作日上午（06:00–11:00）无该机器记录；此前30天有 "
                    + c.get("morningDays") + " 个工作日上午有数据，最近一次为 " + c.get("lastMorning")
                    + tail + "。建议检查设备联网、推送配置或启用状态"));
        }
        return findings;
    }

    // ======================= 工具 =======================

    /** 某分组（部门/规则/周几）的人天统计：应出勤、异常、迟到、缺卡 */
    private static final class Agg {
        int sample, abnormal, late, missing;

        void add(Map<String, Object> row) {
            sample++;
            if (Boolean.TRUE.equals(row.get("abnormal"))) abnormal++;
            if (num(row.get("lateCount")) > 0) late++;
            if (num(row.get("missingCount")) > 0) missing++;
        }

        double rate() {
            return sample == 0 ? 0 : (double) abnormal / sample;
        }

        String counts() {
            return "其中缺卡 " + missing + " 人天、迟到 " + late + " 人天";
        }
    }

    private static double overallRate(List<Map<String, Object>> rows) {
        int abnormal = 0;
        for (Map<String, Object> r : rows) {
            if (Boolean.TRUE.equals(r.get("abnormal"))) abnormal++;
        }
        return rows.isEmpty() ? 0 : (double) abnormal / rows.size();
    }

    /** 部门名归一：空/空白统一为「未分配部门」，与日汇总/部门汇总同口径 */
    private static String normalizeDept(Object dept) {
        String s = dept == null ? "" : String.valueOf(dept).trim();
        return s.isEmpty() ? AttStatusService.UNASSIGNED_DEPT : s;
    }

    private static Map<String, Object> finding(String scope, String kind, String subject, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scope", scope);
        m.put("kind", kind);
        m.put("subject", subject);
        m.put("detail", detail);
        return m;
    }

    /** 个人项：额外保留原字段（attNumber/personName/department），老调用方仍可用 */
    private static Map<String, Object> personFinding(Map<String, Object> d, String kind, String detail) {
        String name = str(d.get("personName"));
        String att = str(d.get("attNumber"));
        String dept = str(d.get("department"));
        String subject = (name == null ? "" : name) + (att == null ? "" : "（" + att + "）")
            + (dept == null || dept.isBlank() ? "" : " · " + dept);
        Map<String, Object> m = finding("PERSON", kind, subject, detail);
        m.put("attNumber", d.get("attNumber"));
        m.put("personName", d.get("personName"));
        m.put("department", d.get("department"));
        return m;
    }

    private static String weekdayName(int dow) {
        return switch (dow) {
            case 1 -> "周一";
            case 2 -> "周二";
            case 3 -> "周三";
            case 4 -> "周四";
            case 5 -> "周五";
            case 6 -> "周六";
            default -> "周日";
        };
    }

    private static String pct(double rate) {
        return String.format("%.1f%%", rate * 100);
    }

    private static int num(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return 0;
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}

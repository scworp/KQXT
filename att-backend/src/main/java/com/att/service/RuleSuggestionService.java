package com.att.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则与异常智能建议：基于最近 N 天打卡时间相对规则时段的分布，给出可读的规则/管理建议。
 * <p>
 * 只读统计、只给建议，不自动修改任何规则；建议只指出“哪里异常、建议核查什么”，最终由管理员决定。
 */
@Service
public class RuleSuggestionService {

    private final JdbcTemplate jdbc;

    public RuleSuggestionService(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public Map<String, Object> suggestions(int days) {
        int safeDays = Math.min(Math.max(days, 7), 365);
        LocalDate to = LocalDate.now();
        LocalDate from = to.minusDays(safeDays - 1L);
        String fromTs = from + " 00:00:00";
        String toTs = to + " 23:59:59";

        // 取默认全局规则（rule_id=1）的时段；缺失时用常见 09:00/17:00 兜底
        String inStart = "07:30", inEnd = "09:00", outStart = "17:00", outEnd = "21:00";
        try {
            List<Map<String, Object>> periods = jdbc.queryForList(
                "SELECT in_start, in_end, out_start, out_end FROM att_rule_period WHERE rule_id=1 ORDER BY period_no");
            if (!periods.isEmpty()) {
                Map<String, Object> first = periods.get(0);
                if (first.get("in_start") != null) inStart = String.valueOf(first.get("in_start"));
                if (first.get("in_end") != null) inEnd = String.valueOf(first.get("in_end"));
                Map<String, Object> last = periods.get(periods.size() - 1);
                if (last.get("out_start") != null) outStart = String.valueOf(last.get("out_start"));
                if (last.get("out_end") != null) outEnd = String.valueOf(last.get("out_end"));
            }
        } catch (Exception ignore) { /* 表不存在/无数据时用默认值 */ }

        long total = queryLong("SELECT COUNT(*) FROM att_record WHERE punch_time >= ? AND punch_time <= ?", fromTs, toTs);
        String weekdayOnly = " AND strftime('%w', punch_time) NOT IN ('0','6') ";
        long morningTotal = queryLong(
            "SELECT COUNT(*) FROM att_record WHERE punch_time >= ? AND punch_time <= ? " +
                "AND time(punch_time) >= '05:00:00' AND time(punch_time) <= '12:00:00'" + weekdayOnly, fromTs, toTs);
        long late = queryLong(
            "SELECT COUNT(*) FROM att_record WHERE punch_time >= ? AND punch_time <= ? " +
                "AND time(punch_time) > time(?) AND time(punch_time) <= '12:00:00'" + weekdayOnly, fromTs, toTs, inEnd);

        long weekend = queryLong(
            "SELECT COUNT(*) FROM att_record WHERE punch_time >= ? AND punch_time <= ? " +
                "AND strftime('%w', punch_time) IN ('0','6')", fromTs, toTs);

        List<Map<String, Object>> topLateDepts = jdbc.queryForList(
            "SELECT COALESCE(NULLIF(TRIM(department),''),'未分配部门') AS dept, COUNT(*) AS cnt " +
                "FROM att_record WHERE punch_time >= ? AND punch_time <= ? " +
                "AND time(punch_time) > time(?) AND time(punch_time) <= '12:00:00'" + weekdayOnly +
                "GROUP BY dept ORDER BY cnt DESC LIMIT 3", fromTs, toTs, inEnd);

        List<Map<String, Object>> weekdayRows = jdbc.queryForList(
            "SELECT strftime('%w', punch_time) AS w, COUNT(*) AS cnt FROM att_record " +
                "WHERE punch_time >= ? AND punch_time <= ? AND time(punch_time) > time(?) AND time(punch_time) <= '12:00:00'" + weekdayOnly +
                "GROUP BY w ORDER BY cnt DESC LIMIT 1", fromTs, toTs, inEnd);
        String topWeekday = "";
        long topWeekdayCount = 0;
        if (!weekdayRows.isEmpty()) {
            topWeekday = weekdayName(String.valueOf(weekdayRows.get(0).get("w")));
            topWeekdayCount = num(weekdayRows.get(0).get("cnt"));
        }

        List<Map<String, Object>> suggestions = new ArrayList<>();
        if (total == 0) {
            suggestions.add(suggest("INFO", "近期暂无打卡数据",
                "所选最近 " + safeDays + " 天内没有考勤打卡记录，无法生成分布建议；请先确认数据同步/导入是否正常。",
                "检查设备抓取/外部考勤同步/导入批次"));
        } else {
            if (late > 0) {
                double rate = morningTotal == 0 ? 0 : (double) late / morningTotal;
                String deptPart = "";
                if (!topLateDepts.isEmpty() && topLateDepts.size() > 0) {
                    Map<String, Object> top = topLateDepts.get(0);
                    long c = num(top.get("cnt"));
                    if (c * 2 >= late && c >= 3) {
                        deptPart = "，且主要集中在「" + top.get("dept") + "」（" + c + " 次）";
                    }
                }
                String wdPart = topWeekdayCount >= 3 ? "；迟到最集中在" + topWeekday + "（" + topWeekdayCount + " 次）" : "";
                String level = (late >= 5 && rate >= 0.1) ? "WARN" : "INFO";
                suggestions.add(suggest(level, "上午迟到偏多：共 " + late + " 次（占早间打卡 " + pct(rate) + "）",
                    "最近 " + safeDays + " 天内，上午规定签到截止 " + inEnd + " 后到岗的打卡有 " + late + " 次" + deptPart + wdPart
                        + "。建议核查是否为上班时间/宽限时间设置偏紧、交通/排班因素，可在规则沙盘试算调整后的影响。",
                    "打开规则沙盘试算或核对对应部门排班"));
            }
            if (weekend > 0) {
                suggestions.add(suggest("INFO", "休息日打卡 " + weekend + " 次",
                    "最近 " + safeDays + " 天内周六/周日有 " + weekend + " 次打卡。如属加班/值班请确认是否需登记；如无需统计可忽略。",
                    "核对休息日排班/加班登记"));
            }
            if (suggestions.isEmpty()) {
                suggestions.add(suggest("PASS", "打卡时间分布未发现明显异常",
                    "最近 " + safeDays + " 天内共 " + total + " 条打卡，未发现集中迟到或休息日打卡。",
                    "无需处理"));
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("late", late);
        stats.put("weekend", weekend);
        stats.put("morningTotal", morningTotal);
        stats.put("lateRate", morningTotal == 0 ? 0 : Math.round((double) late / morningTotal * 1000) / 1000.0);

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("inStart", inStart);
        rule.put("inEnd", inEnd);
        rule.put("outStart", outStart);
        rule.put("outEnd", outEnd);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", safeDays);
        out.put("fromDate", from.toString());
        out.put("toDate", to.toString());
        out.put("totalRecords", total);
        out.put("rule", rule);
        out.put("stats", stats);
        out.put("topLateDepts", topLateDepts);
        out.put("topLateWeekday", topWeekday);
        out.put("suggestions", suggestions);
        return out;
    }

    private static Map<String, Object> suggest(String level, String title, String detail, String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("title", title);
        m.put("detail", detail);
        m.put("action", action);
        return m;
    }

    private static String weekdayName(String w) {
        return switch (w) {
            case "0" -> "周日";
            case "1" -> "周一";
            case "2" -> "周二";
            case "3" -> "周三";
            case "4" -> "周四";
            case "5" -> "周五";
            case "6" -> "周六";
            default -> "未知";
        };
    }

    private static String pct(double v) {
        return String.format("%.1f%%", v * 100.0);
    }

    private long queryLong(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0L : v;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }
}

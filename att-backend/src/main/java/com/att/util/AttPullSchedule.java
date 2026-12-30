package com.att.util;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 抓取日程的纯判定逻辑（无 Spring 依赖，便于单元测试）。
 *
 * <p>抽出来单独成类是刻意的：同步时刻匹配、时间窗（含跨零点）这类边界逻辑一旦写错，
 * 表现为"到点不抓"或"半夜乱抓"，用纯函数 + 单测固化比在定时任务里手写 if 安全得多。
 */
public final class AttPullSchedule {

    public static final String MODE_INTERVAL = "INTERVAL";
    public static final String MODE_FIXED = "FIXED";

    /** 固定时刻最多允许 12 个，够用且避免配错刷爆设备 */
    public static final int MAX_FIXED_TIMES = 12;

    private AttPullSchedule() {
    }

    /**
     * 解析 "08:30,12:30,17:30" 形式的时刻列表。
     * 非法项直接丢弃（不抛异常，避免一条配错导致整轮同步失效），去重后按时间升序。
     */
    public static List<LocalTime> parseTimes(String csv) {
        List<LocalTime> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) return out;
        Set<LocalTime> seen = new LinkedHashSet<>();
        for (String part : csv.split("[,，;；\\s]+")) {
            if (part == null || part.isBlank()) continue;
            LocalTime t = parseTime(part.trim());
            if (t != null) seen.add(t);
        }
        out.addAll(seen);
        out.sort(null);
        if (out.size() > MAX_FIXED_TIMES) return out.subList(0, MAX_FIXED_TIMES);
        return out;
    }

    /** 解析单个 HH:mm 或 HH:mm:ss；非法返回 null */
    public static LocalTime parseTime(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (!v.matches("\\d{1,2}:\\d{2}(:\\d{2})?")) return null;
        try {
            java.time.format.DateTimeFormatter fmt = v.length() > 5
                ? java.time.format.DateTimeFormatter.ofPattern("H:mm:ss")
                : java.time.format.DateTimeFormatter.ofPattern("H:mm");
            return LocalTime.parse(v, fmt);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 当前时间是否命中某个固定同步时刻（精确到分钟，秒忽略）。
     *
     * @param times 已解析的时刻列表
     * @param now   当前时间
     * @return 命中的时刻；未命中返回 null
     */
    public static LocalTime hitFixedTime(List<LocalTime> times, LocalDateTime now) {
        if (times == null || times.isEmpty() || now == null) return null;
        LocalTime cur = now.toLocalTime().withSecond(0).withNano(0);
        for (LocalTime t : times) {
            if (t.equals(cur)) return t;
        }
        return null;
    }

    /** 本次命中的去重键：日期+时刻，保证同一时刻只触发一轮（拉取可能跨分钟，避免重入） */
    public static String fireKey(LocalDateTime now, LocalTime at) {
        return now.toLocalDate().toString() + " " + at.toString();
    }

    /**
     * 解析时间窗 "07:00-20:00"。
     *
     * @return 长度 2 的数组 [start, end]；空串/非法 → null（表示全天不限）
     */
    public static LocalTime[] parseWindow(String window) {
        if (window == null || window.isBlank()) return null;
        String v = window.trim();
        String[] parts = v.split("[-~—]");
        if (parts.length != 2) return null;
        LocalTime s = parseTime(parts[0]);
        LocalTime e = parseTime(parts[1]);
        if (s == null || e == null) return null;
        if (s.equals(e)) return null; // 起止相同视为全天，避免写成"零长度窗口"导致永不触发
        return new LocalTime[]{s, e};
    }

    /**
     * 当前时间是否落在允许自动同步的时间窗内。
     * 空窗口/非法窗口 → true（全天放行）。start &gt; end 视为跨零点（如 22:00-06:00）。
     */
    public static boolean inWindow(String window, LocalTime now) {
        LocalTime[] w = parseWindow(window);
        if (w == null || now == null) return true;
        LocalTime s = w[0], e = w[1];
        if (s.isBefore(e)) {
            // 左闭右开：20:00 整点不再触发，避免与下一时段重叠
            return !now.isBefore(s) && now.isBefore(e);
        }
        // 跨零点：22:00-次日 06:00
        return !now.isBefore(s) || now.isBefore(e);
    }

    /** 规范化时刻列表为 "08:30,12:30" 字符串（前端保存前归一，便于比较与展示） */
    public static String formatTimes(List<LocalTime> times) {
        if (times == null || times.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (LocalTime t : times) {
            if (sb.length() > 0) sb.append(',');
            sb.append(String.format("%02d:%02d", t.getHour(), t.getMinute()));
        }
        return sb.toString();
    }
}

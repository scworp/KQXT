package com.att.service;

import com.att.entity.AttRulePeriod;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 请假/外出精确核销匹配器（纯函数，供 {@code /api/fix/batch?mode=SMART} 与单测复用）。
 * <p>
 * 用户口径（2026-12-25 拍板）：正常上下班时间为「上午 09:00–12:00、下午 13:30–17:00」，
 * <b>请假与外出走两套判定</b>：
 * <ul>
 *   <li><b>请假（整段免责、不追究迟到）</b>：按「上午/下午（半天）/全天」区分，
 *       覆盖时段内所有异常点（MISSING/LATE/EARLY）一律核销，不看返回时刻；
 *       时段外的点仍应正常打卡。见 {@link #matchLeave}。</li>
 *   <li><b>外出/出差/开会/其他（精确到时间点）</b>：基准时刻签到取规则 {@code inEnd}
 *       （上班时间 09:00 / 13:30），签退取规则 {@code outStart}（下班时间 17:00）。
 *       返回时刻未超过基准（如 14:00–16:00 外出早于 17:00 返回）→ <b>应正常打卡，不核销</b>；
 *       区间覆盖基准（{@code start <= 基准 < end}）且该点异常 → <b>才核销</b>。见 {@link #match}。</li>
 * </ul>
 * 两者共同原则：已有正常打卡（NORMAL）的点一律不核销，保留真实打卡；
 * 旧表无「开始/结束时间」列时按「时段」回退：上午=[00:00,12:00]、下午=[12:00,23:59:59]、全天=[00:00,23:59:59]。
 */
public final class LeaveWriteOffMatcher {

    private LeaveWriteOffMatcher() { }

    /** 外出/请假时间区间（精确到分钟，含起止） */
    public record Span(LocalDateTime start, LocalDateTime end) { }

    /** 待核销统计点（时段序号 + 方向） */
    public record PointKey(int periodNo, String kind) { }

    /** 上午工作结束 / 下午工作开始的分界（用于旧表按时段回退） */
    public static final LocalTime NOON_END = LocalTime.of(12, 0);

    /** 统计点基准时刻：签到=上班时间(inEnd)，签退=下班时间(outStart) */
    public static LocalTime baseline(AttRulePeriod period, String kind) {
        if (period == null || kind == null) return null;
        return "OUT".equals(kind) ? period.getOutStart() : period.getInEnd();
    }

    /**
     * 逐点判定应核销的统计点。
     *
     * @param periods 该人该日生效规则的时段列表
     * @param span    该日的外出/请假区间（已在跨天场景按日裁剪）
     * @param points  该人该日实时判定统计点（含 periodNo / kind / status）
     * @return 应核销的统计点集合；返回时仍在上下班范围内、或已有正常打卡的点均不在其中
     */
    public static Set<PointKey> match(List<AttRulePeriod> periods, Span span, List<Map<String, Object>> points) {
        Set<PointKey> out = new LinkedHashSet<>();
        if (periods == null || periods.isEmpty() || span == null || points == null || span.start() == null || span.end() == null) {
            return out;
        }
        Map<String, AttRulePeriod> byNo = new java.util.HashMap<>();
        for (AttRulePeriod p : periods) {
            if (p != null && p.getPeriodNo() != null) byNo.put(String.valueOf(p.getPeriodNo()), p);
        }
        LocalDate day = span.start().toLocalDate();
        for (Map<String, Object> pt : points) {
            if (pt == null) continue;
            String status = String.valueOf(pt.get("status"));
            // 只核销确实异常的统计点：正常打卡/休息日/待打卡一律不写核销
            if (!("MISSING".equals(status) || "LATE".equals(status) || "EARLY".equals(status))) continue;
            Object pnObj = pt.get("periodNo");
            Object kindObj = pt.get("kind");
            if (pnObj == null || kindObj == null) continue;
            String kind = String.valueOf(kindObj);
            AttRulePeriod period = byNo.get(String.valueOf(pnObj));
            LocalTime base = baseline(period, kind);
            if (base == null) continue;
            LocalDateTime baseDt = day.atTime(base);
            // 返回时刻 <= 基准 → 回来时还在正常上下班时间范围内，应正常打卡，不核销
            if (!span.end().isAfter(baseDt)) continue;
            // 外出开始晚于基准 → 未覆盖该打卡义务，不核销
            if (span.start().isAfter(baseDt)) continue;
            out.add(new PointKey(Integer.parseInt(String.valueOf(pnObj)), kind));
        }
        return out;
    }

    /**
     * 请假整段免责匹配：按「上午 / 下午 / 全天」区分半天与全天，覆盖范围内所有异常点
     * （MISSING/LATE/EARLY）一律核销，不追究迟到、不看返回时刻；范围外的点仍须正常打卡。
     * 正常打卡点（NORMAL）仍不核销，保留真实打卡。
     *
     * @param periods 该人该日生效规则的时段列表
     * @param slot    上午 / 下午 / 全天（空按全天）
     * @param points  该人该日实时判定统计点
     * @return 应核销的统计点集合
     */
    public static Set<PointKey> matchLeave(List<AttRulePeriod> periods, String slot,
                                           List<Map<String, Object>> points) {
        Set<PointKey> out = new LinkedHashSet<>();
        if (periods == null || periods.isEmpty() || points == null) return out;
        String slotNorm = normalizeSlot(slot);
        int firstNo = Integer.MAX_VALUE;
        for (AttRulePeriod p : periods) {
            if (p != null && p.getPeriodNo() != null) firstNo = Math.min(firstNo, p.getPeriodNo());
        }
        for (Map<String, Object> pt : points) {
            if (!isAbnormal(pt)) continue;
            Object pnObj = pt.get("periodNo"), kindObj = pt.get("kind");
            if (pnObj == null || kindObj == null) continue;
            int pn;
            try { pn = Integer.parseInt(String.valueOf(pnObj)); } catch (Exception e) { continue; }
            boolean covered = "全天".equals(slotNorm)
                || ("上午".equals(slotNorm) ? pn == firstNo : pn != firstNo);
            if (covered) out.add(new PointKey(pn, String.valueOf(kindObj)));
        }
        return out;
    }

    /**
     * 请假未填「时段」列时，按起止时刻与规则基准推断半天/全天：
     * 覆盖上午与下午基准 → 全天；仅覆盖其一 → 上午/下午；均未覆盖基准 → 按起点所在半天。
     */
    public static String inferLeaveSlot(List<AttRulePeriod> periods, Span span) {
        if (periods == null || periods.isEmpty() || span == null || span.start() == null || span.end() == null) {
            return "全天";
        }
        LocalDate day = span.start().toLocalDate();
        boolean morning = false, afternoon = false;
        for (AttRulePeriod p : periods) {
            if (p == null) continue;
            LocalTime[] bases = { p.getInEnd(), p.getOutStart() };
            for (LocalTime base : bases) {
                if (base == null) continue;
                LocalDateTime baseDt = day.atTime(base);
                boolean covered = !span.start().isAfter(baseDt) && span.end().isAfter(baseDt);
                if (covered) {
                    if (base.isBefore(NOON_END)) morning = true; else afternoon = true;
                }
            }
        }
        if (morning && afternoon) return "全天";
        if (morning) return "上午";
        if (afternoon) return "下午";
        return span.start().toLocalTime().isBefore(NOON_END) ? "上午" : "下午";
    }

    /** 时段归一：上午 / 下午 / 全天（空按全天） */
    public static String normalizeSlot(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.contains("上") || s.equalsIgnoreCase("AM")) return "上午";
        if (s.contains("下") || s.equalsIgnoreCase("PM")) return "下午";
        return "全天";
    }

    /** 是否属于需要核销的异常状态 */
    public static boolean isAbnormal(Map<String, Object> pt) {
        if (pt == null) return false;
        String status = String.valueOf(pt.get("status"));
        return "MISSING".equals(status) || "LATE".equals(status) || "EARLY".equals(status);
    }

    /**
     * 统计「外出返回时仍在正常上下班时间内，因此应正常打卡、不核销」的异常点数量，
     * 供批量核销结果回报，让管理员看清为什么没有核销。
     */
    public static int countShouldPunch(List<AttRulePeriod> periods, Span span, List<Map<String, Object>> points) {
        return countShouldPunch(periods, span, points, null);
    }

    /**
     * 重载：{@code skip} 命中的点不计入（如同日该点已有修正记录，避免重复回报）。
     */
    public static int countShouldPunch(List<AttRulePeriod> periods, Span span, List<Map<String, Object>> points,
                                       java.util.function.Predicate<PointKey> skip) {
        if (periods == null || periods.isEmpty() || span == null || points == null) return 0;
        Map<String, AttRulePeriod> byNo = new java.util.HashMap<>();
        for (AttRulePeriod p : periods) {
            if (p != null && p.getPeriodNo() != null) byNo.put(String.valueOf(p.getPeriodNo()), p);
        }
        LocalDate day = span.start().toLocalDate();
        int count = 0;
        for (Map<String, Object> pt : points) {
            if (pt == null) continue;
            String status = String.valueOf(pt.get("status"));
            if (!("MISSING".equals(status) || "LATE".equals(status) || "EARLY".equals(status))) continue;
            Object pnObj = pt.get("periodNo");
            Object kindObj = pt.get("kind");
            if (pnObj == null || kindObj == null) continue;
            LocalTime base = baseline(byNo.get(String.valueOf(pnObj)), String.valueOf(kindObj));
            if (base == null) continue;
            LocalDateTime baseDt = day.atTime(base);
            if (span.end().isAfter(baseDt)) continue;   // 已覆盖基准 → 归 match 处理
            if (span.start().isAfter(baseDt)) continue; // 外出开始晚于基准 → 与本单位无关
            if (skip != null) {
                PointKey pk;
                try {
                    pk = new PointKey(Integer.parseInt(String.valueOf(pnObj)), String.valueOf(kindObj));
                } catch (Exception e) {
                    continue;
                }
                if (skip.test(pk)) continue;
            }
            count++;
        }
        return count;
    }

    /** 旧表按时段回退的默认起点：上午/全天 00:00，下午 12:00 */
    public static LocalTime defaultStart(String slot) {
        return "下午".equals(slot) ? NOON_END : LocalTime.MIN;
    }

    /** 旧表按时段回退的默认终点：上午 12:00，下午/全天 23:59:59 */
    public static LocalTime defaultEnd(String slot) {
        return "上午".equals(slot) ? NOON_END : LocalTime.MAX;
    }

    /**
     * 构造多天区间中某一天的区间：首日取开始时间、末日取结束时间、中间天整天。
     * 单日（first==last）时直接使用给出的开始/结束时间。
     */
    public static Span daySpan(LocalDate day, LocalDate firstDate, LocalDate lastDate,
                               LocalTime startTime, LocalTime endTime) {
        LocalDateTime s = day.isAfter(firstDate) ? day.atStartOfDay()
            : day.atTime(startTime == null ? LocalTime.MIN : startTime);
        LocalDateTime e = day.isBefore(lastDate) ? day.atTime(LocalTime.MAX)
            : day.atTime(endTime == null ? LocalTime.MAX : endTime);
        return new Span(s, e);
    }
}

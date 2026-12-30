package com.att.service;

import com.att.entity.AttRulePeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 请假/外出精确核销匹配器单测（纯函数）。
 * 口径：正常上下班时间上午 09:00–12:00、下午 13:30–17:00；
 * 返回时刻仍在上下班范围内 → 应正常打卡、不核销；仅核销区间覆盖且实际缺卡/迟到的统计点。
 */
class LeaveWriteOffMatcherTest {

    private List<AttRulePeriod> periods;

    @BeforeEach
    void setUp() {
        AttRulePeriod morning = new AttRulePeriod();
        morning.setPeriodNo(1);
        morning.setPeriodName("上午");
        morning.setInStart(LocalTime.of(7, 30));
        morning.setInEnd(LocalTime.of(9, 0));   // 上班时间 09:00，无签退窗

        AttRulePeriod afternoon = new AttRulePeriod();
        afternoon.setPeriodNo(2);
        afternoon.setPeriodName("下午");
        afternoon.setInStart(LocalTime.of(13, 0));
        afternoon.setInEnd(LocalTime.of(13, 30)); // 上班时间 13:30
        afternoon.setOutStart(LocalTime.of(17, 0)); // 下班时间 17:00
        afternoon.setOutEnd(LocalTime.of(21, 0));

        periods = List.of(morning, afternoon);
    }

    private static List<Map<String, Object>> points(String s1, String s2, String s3) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(pt(1, "IN", s1));
        out.add(pt(2, "IN", s2));
        out.add(pt(2, "OUT", s3));
        return out;
    }

    private static Map<String, Object> pt(int periodNo, String kind, String status) {
        return Map.of("periodNo", periodNo, "kind", kind, "status", status);
    }

    private static LeaveWriteOffMatcher.Span span(String start, String end) {
        LocalDate d = LocalDate.of(2026, 12, 25);
        return new LeaveWriteOffMatcher.Span(LocalDateTime.parse(d + "T" + start),
            LocalDateTime.parse(d + "T" + end));
    }

    private static Set<LeaveWriteOffMatcher.PointKey> keys(String... pairs) {
        Set<LeaveWriteOffMatcher.PointKey> out = new java.util.LinkedHashSet<>();
        for (String p : pairs) {
            String[] a = p.split("_");
            out.add(new LeaveWriteOffMatcher.PointKey(Integer.parseInt(a[0]), a[1]));
        }
        return out;
    }

    @Test
    @DisplayName("上午外出 08:00-11:00：只核销上午签到，下午仍应正常签到与签退")
    void morningOutingReturnsBeforeAfternoonStart() {
        Set<LeaveWriteOffMatcher.PointKey> got = LeaveWriteOffMatcher.match(
            periods, span("08:00", "11:00"), points("MISSING", "MISSING", "MISSING"));
        assertEquals(keys("1_IN"), got);
        assertEquals(2, LeaveWriteOffMatcher.countShouldPunch(
            periods, span("08:00", "11:00"), points("MISSING", "MISSING", "MISSING")));
    }

    @Test
    @DisplayName("外出 12:00-16:00：覆盖 13:30 下午签到但返回早于 17:00，核销 2_IN、2_OUT 应正常签退")
    void afternoonOutingReturnsBefore17() {
        Set<LeaveWriteOffMatcher.PointKey> got = LeaveWriteOffMatcher.match(
            periods, span("12:00", "16:00"), points("NORMAL", "MISSING", "MISSING"));
        assertEquals(keys("2_IN"), got);
        assertEquals(1, LeaveWriteOffMatcher.countShouldPunch(
            periods, span("12:00", "16:00"), points("NORMAL", "MISSING", "MISSING")));
    }

    @Test
    @DisplayName("14:00 才外出：13:30 签到义务未被覆盖（本人迟到不核销），18:00 返回覆盖 17:00 → 核销 2_OUT")
    void outingStartsAfterAfternoonIn() {
        assertEquals(keys("2_OUT"), LeaveWriteOffMatcher.match(
            periods, span("14:00", "18:00"), points("NORMAL", "LATE", "MISSING")));
    }

    @Test
    @DisplayName("12:00-18:00 全天覆盖 13:30 与 17:00：缺卡时核销 2_IN 与 2_OUT")
    void afternoonWholeOuting() {
        assertEquals(keys("2_IN", "2_OUT"), LeaveWriteOffMatcher.match(
            periods, span("12:00", "18:00"), points("NORMAL", "MISSING", "MISSING")));
    }

    @Test
    @DisplayName("上午外出至 14:00：覆盖 09:00 与 13:30，核销 1_IN 与 2_IN，2_OUT 已正常打卡不核销")
    void longMorningOuting() {
        assertEquals(keys("1_IN", "2_IN"), LeaveWriteOffMatcher.match(
            periods, span("08:00", "14:00"), points("MISSING", "LATE", "NORMAL")));
    }

    @Test
    @DisplayName("区间覆盖但已有正常打卡：一律不核销，保留真实打卡")
    void normalPunchNeverWriteOff() {
        assertEquals(Set.of(), LeaveWriteOffMatcher.match(
            periods, span("08:00", "18:00"), points("NORMAL", "NORMAL", "NORMAL")));
    }

    @Test
    @DisplayName("休息日与待打卡不核销")
    void restAndPendingNotWriteOff() {
        assertEquals(Set.of(), LeaveWriteOffMatcher.match(
            periods, span("08:00", "18:00"), points("REST", "REST", "REST")));
        assertEquals(Set.of(), LeaveWriteOffMatcher.match(
            periods, span("08:00", "18:00"), points("PENDING", "PENDING", "PENDING")));
    }

    @Test
    @DisplayName("旧表无时间列回退：上午=[00:00,12:00]，下午=[12:00,23:59:59]")
    void slotFallback() {
        assertEquals(keys("1_IN"), LeaveWriteOffMatcher.match(periods,
            new LeaveWriteOffMatcher.Span(LocalDate.of(2026, 12, 25).atTime(LeaveWriteOffMatcher.defaultStart("上午")),
                LocalDate.of(2026, 12, 25).atTime(LeaveWriteOffMatcher.defaultEnd("上午"))),
            points("MISSING", "MISSING", "MISSING")));
        assertEquals(keys("2_IN", "2_OUT"), LeaveWriteOffMatcher.match(periods,
            new LeaveWriteOffMatcher.Span(LocalDate.of(2026, 12, 25).atTime(LeaveWriteOffMatcher.defaultStart("下午")),
                LocalDate.of(2026, 12, 25).atTime(LeaveWriteOffMatcher.defaultEnd("下午"))),
            points("MISSING", "MISSING", "MISSING")));
    }

    @Test
    @DisplayName("多天区间按日裁剪：首日取开始时刻、末日取结束时刻、中间整天")
    void daySpanMultiDay() {
        LocalDate d1 = LocalDate.of(2026, 12, 25);
        LocalDate d3 = LocalDate.of(2026, 12, 27);
        LocalTime st = LocalTime.of(8, 30), et = LocalTime.of(16, 0);
        LeaveWriteOffMatcher.Span s1 = LeaveWriteOffMatcher.daySpan(d1, d1, d3, st, et);
        LeaveWriteOffMatcher.Span s2 = LeaveWriteOffMatcher.daySpan(d1.plusDays(1), d1, d3, st, et);
        LeaveWriteOffMatcher.Span s3 = LeaveWriteOffMatcher.daySpan(d3, d1, d3, st, et);
        assertEquals(d1.atTime(8, 30), s1.start());
        assertEquals(d1.atTime(LocalTime.MAX), s1.end());
        assertEquals(d2Start(d1), s2.start());
        assertEquals(d1.plusDays(1).atTime(LocalTime.MAX), s2.end());
        assertEquals(d3.atStartOfDay(), s3.start());
        assertEquals(d3.atTime(16, 0), s3.end());
    }

    private static LocalDateTime d2Start(LocalDate d1) {
        return d1.plusDays(1).atStartOfDay();
    }

    // ---- 请假：按半天/全天整段免责、不追究迟到 ----

    @Test
    @DisplayName("全天请假：三个点全部异常（含迟到）时整段免责，不追究迟到")
    void leaveWholeDayExemptsLate() {
        assertEquals(keys("1_IN", "2_IN", "2_OUT"), LeaveWriteOffMatcher.matchLeave(
            periods, "全天", points("LATE", "MISSING", "EARLY")));
    }

    @Test
    @DisplayName("上午半天请假：只核销上午 1_IN，下午两点仍应正常签到/签退")
    void leaveMorningHalfDay() {
        assertEquals(keys("1_IN"), LeaveWriteOffMatcher.matchLeave(
            periods, "上午", points("LATE", "MISSING", "MISSING")));
    }

    @Test
    @DisplayName("下午半天请假：核销下午 2_IN/2_OUT（含迟到/早退），上午 1_IN 不核销")
    void leaveAfternoonHalfDay() {
        assertEquals(keys("2_IN", "2_OUT"), LeaveWriteOffMatcher.matchLeave(
            periods, "下午", points("LATE", "LATE", "EARLY")));
    }

    @Test
    @DisplayName("请假整段免责但已有正常打卡：仍保留真实打卡，不写核销")
    void leaveKeepsNormalPunch() {
        assertEquals(keys("1_IN"), LeaveWriteOffMatcher.matchLeave(
            periods, "全天", points("MISSING", "NORMAL", "NORMAL")));
    }

    @Test
    @DisplayName("请假时外出式时间点判定不适用：下午请假 13:30-16:00 返回早于 17:00 仍核销 2_OUT")
    void leaveNotAffectedByReturnTime() {
        Set<LeaveWriteOffMatcher.PointKey> leave = LeaveWriteOffMatcher.matchLeave(
            periods, "下午", points("NORMAL", "LATE", "MISSING"));
        Set<LeaveWriteOffMatcher.PointKey> outing = LeaveWriteOffMatcher.match(
            periods, span("13:30", "16:00"), points("NORMAL", "LATE", "MISSING"));
        assertEquals(keys("2_IN", "2_OUT"), leave);
        assertEquals(keys("2_IN"), outing);
    }

    @Test
    @DisplayName("请假未填时段按起止时刻推断：上午/下午/全天")
    void inferLeaveSlot() {
        assertEquals("上午", LeaveWriteOffMatcher.inferLeaveSlot(periods, span("08:30", "11:30")));
        assertEquals("下午", LeaveWriteOffMatcher.inferLeaveSlot(periods, span("13:30", "16:00")));
        assertEquals("全天", LeaveWriteOffMatcher.inferLeaveSlot(periods, span("08:30", "17:30")));
        assertEquals("上午", LeaveWriteOffMatcher.inferLeaveSlot(periods, span("10:00", "11:00")));
    }
}

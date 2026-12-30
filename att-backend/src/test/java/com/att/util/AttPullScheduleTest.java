package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 抓取日程判定测试。
 *
 * <p>这些边界一旦算错，现场表现是"到点没抓"或"半夜反复抓设备"——后者在中控设备上会与
 * 其他采集端抢流水，属不可逆的数据损失，因此逐条固化。
 */
class AttPullScheduleTest {

    // ===== 时刻解析 =====

    @Test
    @DisplayName("时刻列表：兼容逗号/中文逗号/空格分隔，去重并升序")
    void parseTimesNormalize() {
        List<LocalTime> t = AttPullSchedule.parseTimes("17:30, 08:30，12:30 08:30");
        assertEquals(3, t.size());
        assertEquals(LocalTime.of(8, 30), t.get(0));
        assertEquals(LocalTime.of(12, 30), t.get(1));
        assertEquals(LocalTime.of(17, 30), t.get(2));
    }

    @Test
    @DisplayName("时刻列表：非法项丢弃，不因一条配错整体失效")
    void parseTimesSkipsInvalid() {
        List<LocalTime> t = AttPullSchedule.parseTimes("08:30,25:99,abc,12:00");
        assertEquals(2, t.size());
        assertEquals(LocalTime.of(8, 30), t.get(0));
        assertEquals(LocalTime.of(12, 0), t.get(1));
    }

    @Test
    @DisplayName("时刻列表：空值与空白返回空集合")
    void parseTimesEmpty() {
        assertTrue(AttPullSchedule.parseTimes(null).isEmpty());
        assertTrue(AttPullSchedule.parseTimes("   ").isEmpty());
    }

    @Test
    @DisplayName("时刻列表：上限 12 个（防止配错刷爆设备）")
    void parseTimesCap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) sb.append(String.format("%02d:00,", i));
        assertEquals(AttPullSchedule.MAX_FIXED_TIMES, AttPullSchedule.parseTimes(sb.toString()).size());
    }

    @Test
    @DisplayName("formatTimes：归一为两位补零、逗号分隔")
    void formatTimes() {
        assertEquals("08:05,17:30",
            AttPullSchedule.formatTimes(List.of(LocalTime.of(8, 5), LocalTime.of(17, 30))));
        assertEquals("", AttPullSchedule.formatTimes(List.of()));
    }

    // ===== 固定时刻命中 =====

    @Test
    @DisplayName("固定时刻：同分钟内命中，秒不影响")
    void hitFixedTime() {
        List<LocalTime> times = AttPullSchedule.parseTimes("08:30,12:30");
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 12, 30, 47);
        assertEquals(LocalTime.of(12, 30), AttPullSchedule.hitFixedTime(times, now));
        assertNull(AttPullSchedule.hitFixedTime(times, LocalDateTime.of(2026, 12, 10, 12, 31, 0)));
        assertNull(AttPullSchedule.hitFixedTime(times, LocalDateTime.of(2026, 12, 10, 12, 29, 59)));
    }

    @Test
    @DisplayName("触发去重键：同一天同一时刻相同，不同天不同")
    void fireKey() {
        LocalDateTime a = LocalDateTime.of(2026, 12, 10, 8, 30);
        LocalDateTime b = LocalDateTime.of(2026, 12, 10, 8, 30, 55);
        LocalDateTime c = LocalDateTime.of(2026, 12, 11, 8, 30);
        String ka = AttPullSchedule.fireKey(a, LocalTime.of(8, 30));
        assertEquals(ka, AttPullSchedule.fireKey(b, LocalTime.of(8, 30)));
        assertFalse(ka.equals(AttPullSchedule.fireKey(c, LocalTime.of(8, 30))));
    }

    // ===== 时间窗 =====

    @Test
    @DisplayName("时间窗：空/非法配置视为全天放行（不能因为配错就永不抓取）")
    void windowEmptyMeansAllDay() {
        assertTrue(AttPullSchedule.inWindow("", LocalTime.of(3, 0)));
        assertTrue(AttPullSchedule.inWindow(null, LocalTime.of(23, 0)));
        assertTrue(AttPullSchedule.inWindow("乱写", LocalTime.of(23, 0)));
        assertNull(AttPullSchedule.parseWindow("07:00"));
    }

    @Test
    @DisplayName("时间窗：普通区间左闭右开")
    void windowNormal() {
        String w = "07:00-20:00";
        assertFalse(AttPullSchedule.inWindow(w, LocalTime.of(6, 59)));
        assertTrue(AttPullSchedule.inWindow(w, LocalTime.of(7, 0)));
        assertTrue(AttPullSchedule.inWindow(w, LocalTime.of(19, 59)));
        assertFalse(AttPullSchedule.inWindow(w, LocalTime.of(20, 0)));
    }

    @Test
    @DisplayName("时间窗：起止相同视为全天（避免写成零长度窗口永不触发）")
    void windowSameBounds() {
        assertNull(AttPullSchedule.parseWindow("08:00-08:00"));
        assertTrue(AttPullSchedule.inWindow("08:00-08:00", LocalTime.of(3, 0)));
    }

    @Test
    @DisplayName("时间窗：start>end 视为跨零点（22:00-次日 06:00）")
    void windowAcrossMidnight() {
        String w = "22:00-06:00";
        assertTrue(AttPullSchedule.inWindow(w, LocalTime.of(23, 30)));
        assertTrue(AttPullSchedule.inWindow(w, LocalTime.of(0, 30)));
        assertFalse(AttPullSchedule.inWindow(w, LocalTime.of(6, 0)));
        assertFalse(AttPullSchedule.inWindow(w, LocalTime.of(12, 0)));
    }

    // ===== 综合：FIXED + 时间窗 =====

    @Test
    @DisplayName("固定时刻 + 时间窗：窗外时刻命中也不该触发")
    void fixedTimeOutsideWindow() {
        List<LocalTime> times = AttPullSchedule.parseTimes("06:00,12:00");
        LocalDateTime now = LocalDateTime.of(2026, 12, 10, 6, 0);
        assertEquals(LocalTime.of(6, 0), AttPullSchedule.hitFixedTime(times, now));
        assertFalse(AttPullSchedule.inWindow("07:00-20:00", now.toLocalTime()));
    }
}

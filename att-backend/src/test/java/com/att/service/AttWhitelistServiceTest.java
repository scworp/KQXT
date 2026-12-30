package com.att.service;

import com.att.entity.AttRecord;
import com.att.entity.AttPerson;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttWhitelist;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttWhitelistMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 白名单自动打卡窗口收敛测试（2026-12-10 收紧 + 补下班卡）
 */
class AttWhitelistServiceTest {

    private final AttWhitelistService svc = new AttWhitelistService(null, null, null, null, null, null, null);

    private static AttRulePeriod period(int no, String inS, String inE, String outS, String outE) {
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(no);
        p.setInStart(inS == null ? null : LocalTime.parse(inS));
        p.setInEnd(inE == null ? null : LocalTime.parse(inE));
        p.setOutStart(outS == null ? null : LocalTime.parse(outS));
        p.setOutEnd(outE == null ? null : LocalTime.parse(outE));
        return p;
    }

    private static AttWhitelist wl(String rs, String re) {
        AttWhitelist w = new AttWhitelist();
        w.setCoverPeriod("ALL");
        if (rs != null) w.setRandomStart(LocalTime.parse(rs));
        if (re != null) w.setRandomEnd(LocalTime.parse(re));
        return w;
    }

    private static long sec(String hhmm) {
        String[] a = hhmm.split(":");
        return Integer.parseInt(a[0]) * 3600L + Integer.parseInt(a[1]) * 60L;
    }

    @Test
    void 默认窗口收紧_上下班卡都生成() {
        // 规则窗口很宽（签到 7:00-12:00 / 签退 12:00-23:59），默认窗应收敛为 8:20-9:00 / 13:00-13:30 / 17:00-18:00
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(
            wl(null, null), List.of(period(1, "07:00", "12:00", "12:00", "23:59"),
                                     period(2, "12:00", "14:30", "14:30", "23:59")));
        assertEquals(4, ts.size(), "两个时段应各生成上班+下班共 4 张卡");

        AttWhitelistService.PunchTarget amIn = ts.stream().filter(t -> t.punchType().equals("MORNING_IN")).findFirst().orElseThrow();
        assertEquals(sec("08:20"), amIn.startSec());
        assertEquals(sec("09:00"), amIn.endSec());

        AttWhitelistService.PunchTarget pmIn = ts.stream().filter(t -> t.punchType().equals("AFTERNOON_IN")).findFirst().orElseThrow();
        assertEquals(sec("13:00"), pmIn.startSec());
        assertEquals(sec("13:30"), pmIn.endSec());

        AttWhitelistService.PunchTarget amOut = ts.stream().filter(t -> t.punchType().equals("MORNING_OUT")).findFirst().orElseThrow();
        assertEquals(sec("17:00"), amOut.startSec());
        assertEquals(sec("18:00"), amOut.endSec());

        AttWhitelistService.PunchTarget pmOut = ts.stream().filter(t -> t.punchType().equals("AFTERNOON_OUT")).findFirst().orElseThrow();
        assertEquals(sec("17:00"), pmOut.startSec());
        assertEquals(sec("18:00"), pmOut.endSec());
    }

    @Test
    void 条目配置窗优先于默认窗() {
        // 条目配了 8:30-8:45：上午上班卡应取条目窗与规则窗交集
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(
            wl("08:30", "08:45"), List.of(period(1, "07:00", "12:00", "12:00", "23:59"),
                                           period(2, "12:00", "14:30", "14:30", "23:59")));
        AttWhitelistService.PunchTarget amIn = ts.stream().filter(t -> t.punchType().equals("MORNING_IN")).findFirst().orElseThrow();
        assertEquals(sec("08:30"), amIn.startSec());
        assertEquals(sec("08:45"), amIn.endSec());
        // 下班卡也用条目窗（17:00-18:00 之外的条目窗 8:30-8:45 与签退窗 12:00-23:59 交集=12:00-8:45 为空 → 回退规则签退窗 12:00-23:59）
        AttWhitelistService.PunchTarget amOut = ts.stream().filter(t -> t.punchType().equals("MORNING_OUT")).findFirst().orElseThrow();
        assertEquals(sec("12:00"), amOut.startSec());
        assertEquals(sec("23:59"), amOut.endSec());
    }

    @Test
    void 默认窗与规则窗无交集时回退规则窗() {
        // 规则签到窗 6:00-7:00 与偏好窗 8:20-9:00 无交集 → 按规则窗推导，取靠后的 40 分钟
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(
            wl(null, null), List.of(period(1, "06:00", "07:00", "16:00", "16:30")));
        AttWhitelistService.PunchTarget in = ts.stream().filter(t -> t.punchType().equals("MORNING_IN")).findFirst().orElseThrow();
        assertEquals(sec("06:20"), in.startSec());
        assertEquals(sec("07:00"), in.endSec());
        // 签退窗 16:00-16:30 与偏好窗 17:00-18:00 无交集 → 按签退开始后 60 分钟推导
        AttWhitelistService.PunchTarget out = ts.stream().filter(t -> t.punchType().equals("MORNING_OUT")).findFirst().orElseThrow();
        assertEquals(sec("16:00"), out.startSec());
        assertEquals(sec("16:30"), out.endSec());
    }

    @Test
    void 规则未配签退窗时不再凭空生成下班卡() {
        // 2026-12-10 修正：历史版本按默认 17:00-18:00 硬补一张下班卡。
        // 判定口径只在 outStart 非空时构造 OUT 考核点，补出来的卡不影响结论，
        // 却会在记录页造出"同一天两次下班"的假数据 → 现在不再生成。
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(
            wl(null, null), List.of(period(1, "08:00", "08:30", null, null)));
        assertEquals(1, ts.size(), "只有签到窗 → 只生成上班卡");
        assertTrue(ts.stream().noneMatch(t -> t.punchType().endsWith("_OUT")),
            "未配签退窗不应生成下班卡");
    }

    @Test
    void 部分时段无签退窗时只给有签退窗的时段生成下班卡() {
        // 默认全局规则形态：上午仅签到（00:00-09:00）、下午签到+签退（13:00-13:30 / 17:00-21:00）
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(
            wl(null, null), List.of(period(1, "00:00", "09:00", null, null),
                                    period(2, "13:00", "13:30", "17:00", "21:00")));
        assertEquals(3, ts.size(), "上午上班 + 下午上班 + 下午下班 = 3 张卡");
        assertTrue(ts.stream().noneMatch(t -> t.punchType().equals("MORNING_OUT")),
            "上午没配签退窗 → 不应出现 MORNING_OUT");
        AttWhitelistService.PunchTarget pmOut = ts.stream()
            .filter(t -> t.punchType().equals("AFTERNOON_OUT")).findFirst().orElseThrow();
        assertEquals(sec("17:00"), pmOut.startSec());
        assertEquals(sec("18:00"), pmOut.endSec());
    }

    @Test
    void 免打时段不生成() {
        AttRulePeriod p = period(1, "08:00", "09:00", "17:00", "18:00");
        p.setNoJudge(1);
        List<AttWhitelistService.PunchTarget> ts = svc.resolveTargets(wl(null, null), List.of(p));
        assertTrue(ts.isEmpty(), "noJudge 时段不应生成任何卡");
    }

    @Test
    void 白名单卡设备原始状态文案与真实同步卡一致() {
        // 白名单卡的 rawStatus 必须与真实 ZK_API 同步卡同文案，避免超管从「设备原始状态」列认出白名单人员
        assertNull(AttWhitelistService.rawStatusForPunchType(null));
        assertEquals("正常 · 上午上班", AttWhitelistService.rawStatusForPunchType("MORNING_IN"));
        assertEquals("正常 · 上午下班", AttWhitelistService.rawStatusForPunchType("MORNING_OUT"));
        assertEquals("正常 · 下午上班", AttWhitelistService.rawStatusForPunchType("AFTERNOON_IN"));
        assertEquals("正常 · 下午下班", AttWhitelistService.rawStatusForPunchType("AFTERNOON_OUT"));
        assertEquals("正常", AttWhitelistService.rawStatusForPunchType("UNKNOWN"), "未知类型兜底为中性文案");
        // 回归保护：绝不能再出现暴露白名单身份的旧文案
        for (String pt : new String[]{"MORNING_IN", "MORNING_OUT", "AFTERNOON_IN", "AFTERNOON_OUT", "UNKNOWN"}) {
            assertFalse(AttWhitelistService.rawStatusForPunchType(pt).contains("白名单"),
                "文案不得出现「白名单」字样: " + pt);
        }
    }

    @Test
    void 免考勤人员白名单生成跳过并计数() {
        AttWhitelistMapper wm = mock(AttWhitelistMapper.class);
        AttRecordMapper rm = mock(AttRecordMapper.class);
        AttPersonMapper pm = mock(AttPersonMapper.class);
        AttRuleEngine re = mock(AttRuleEngine.class);
        AttHolidayMapper hm = mock(AttHolidayMapper.class);
        AttWhitelistService ws = new AttWhitelistService(wm, rm, pm, re, hm, null, null);
        AttWhitelist w = new AttWhitelist();
        w.setId(1L); w.setAttNumber("100"); w.setEnabled(1); w.setCoverPeriod("ALL");
        when(wm.selectList(any())).thenReturn(List.of(w));
        AttPerson p = new AttPerson();
        p.setId(1L); p.setName("张三"); p.setAttNumber("100"); p.setStatus(1);
        p.setAttendanceExempt(1); p.setExemptStart(LocalDate.now().minusDays(1));
        when(pm.selectOne(any())).thenReturn(p);
        when(re.isHoliday(any(), any())).thenReturn(false);
        when(rm.selectByDateRange(any(), any())).thenReturn(List.of());

        Map<String, Object> r = ws.autoPunchForDate(LocalDate.now(), null, true, null);
        assertEquals(0, r.get("created"), "免考勤人员不生成视同出勤卡");
        assertEquals(1, r.get("exempt"), "免考勤跳过单独计数");
        assertEquals(1, r.get("skipped"));
        verify(rm, never()).insert(any(AttRecord.class));
    }

    @Test
    void 免考勤人员不能启用白名单条目() {
        AttWhitelistMapper wm = mock(AttWhitelistMapper.class);
        AttPersonMapper pm = mock(AttPersonMapper.class);
        AttWhitelistService ws = new AttWhitelistService(wm, null, pm, null, null, null, null);
        AttWhitelist w = new AttWhitelist();
        w.setId(2L); w.setAttNumber("100"); w.setEnabled(0);
        when(wm.selectById(2L)).thenReturn(w);
        AttPerson p = new AttPerson();
        p.setName("李四"); p.setStatus(1); p.setAttendanceExempt(1); p.setExemptStart(LocalDate.now());
        when(pm.selectOne(any())).thenReturn(p);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> ws.toggleEnabled(2L, 1));
        assertTrue(ex.getMessage().contains("免考勤"));
        verify(wm, never()).updateById(any(AttWhitelist.class));
    }
}

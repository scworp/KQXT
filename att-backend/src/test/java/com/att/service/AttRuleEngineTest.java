package com.att.service;

import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 规则引擎判定逻辑单元测试（纯函数，不依赖数据库）
 *
 * 注意：本测试的期望值必须与「当前生效的判定口径」一致，
 * 历史上曾因 EARLY 取消、迟到补匹配上限引入而出现断言过期，改动判定逻辑时请同步本文件。
 */
class AttRuleEngineTest {

    private AttRuleEngine engine;
    private AttRule rule;
    private List<AttRulePeriod> periods;

    @BeforeEach
    void setUp() {
        // 构造器依赖的 Mapper 在本测试覆盖的方法中不会用到
        engine = new AttRuleEngine(null, null, null);

        rule = new AttRule();
        rule.setId(1L);

        AttRulePeriod morning = new AttRulePeriod();
        morning.setPeriodNo(1);
        morning.setPeriodName("上午");
        morning.setInStart(LocalTime.MIDNIGHT);
        morning.setInEnd(LocalTime.of(9, 0));

        AttRulePeriod afternoon = new AttRulePeriod();
        afternoon.setPeriodNo(2);
        afternoon.setPeriodName("下午");
        afternoon.setInStart(LocalTime.of(13, 0));
        afternoon.setInEnd(LocalTime.of(13, 30));
        afternoon.setOutStart(LocalTime.of(17, 0));
        afternoon.setOutEnd(LocalTime.of(21, 0));

        periods = List.of(morning, afternoon);
    }

    private String judgeType(int hour, int minute) {
        return engine.judgePunchType(LocalDateTime.of(2026, 12, 7, hour, minute), rule, periods);
    }

    private AttRulePeriod period(int periodNo, LocalTime inStart, LocalTime inEnd,
                                 LocalTime outStart, LocalTime outEnd) {
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(periodNo);
        p.setInStart(inStart);
        p.setInEnd(inEnd);
        p.setOutStart(outStart);
        p.setOutEnd(outEnd);
        return p;
    }

    @Test
    @DisplayName("09:00前任意时间判为上午签到")
    void morningPunchBeforeDeadline() {
        assertEquals("MORNING_IN", judgeType(8, 30));
        assertEquals("MORNING_IN", judgeType(0, 10));
    }

    @Test
    @DisplayName("签到截止后、补匹配上限内仍归上午签到（用于判迟到）")
    void lateMorningWithinMatchCap() {
        // 上午截止 09:00，默认补匹配上限 120 分钟 → 上限 11:00（且不越过下午签到窗 13:00）
        assertEquals("MORNING_IN", judgeType(9, 30));
        assertEquals("MORNING_IN", judgeType(11, 0));
    }

    @Test
    @DisplayName("超出补匹配上限的午间打卡不归类，避免误判为上午迟到")
    void noonPunchBeyondMatchCapIsNull() {
        // 11:00 已超上午补匹配上限，13:00 才是下午签到窗起点 → 空档期打卡不参与判定
        assertNull(judgeType(12, 0));
        assertNull(judgeType(12, 30));
    }

    @Test
    @DisplayName("下午签到窗与签退窗正确归类")
    void afternoonWindows() {
        assertEquals("AFTERNOON_IN", judgeType(13, 15));
        assertEquals("AFTERNOON_OUT", judgeType(17, 30));
        assertEquals("AFTERNOON_OUT", judgeType(20, 59));
    }

    @Test
    @DisplayName("超过当日最后窗口(21:00)的打卡不再归类")
    void afterDayEndIsNull() {
        assertNull(judgeType(21, 30));
        assertNull(judgeType(23, 0));
    }

    @Test
    @DisplayName("规则或时段为空时返回null不抛异常")
    void nullRuleOrPeriods() {
        assertNull(engine.judgePunchType(LocalDateTime.now(), null, periods));
        assertNull(engine.judgePunchType(LocalDateTime.now(), rule, List.of()));
    }

    @Test
    @DisplayName("上班晚于「截止+宽限」判迟到；下班一律正常（EARLY 已取消）")
    void statusLateOnlyAndOutAlwaysNormal() {
        AttRulePeriod p = periods.get(1);
        // 下午签到截止 13:30，默认宽限 0 分钟
        assertEquals("LATE", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 14, 0), p, false));
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 13, 20), p, false));
        // 早退判定已取消：窗口外/窗口前的下班卡不再判 EARLY，统一按正常处理
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 16, 30), p, true));
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 18, 0), p, true));
    }

    @Test
    @DisplayName("迟到宽限内判正常，超出宽限才判迟到")
    void lateWithinGraceIsNormal() {
        AttRulePeriod p = periods.get(1); // 下午，inEnd 13:30
        p.setLateGraceMin(10);
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 13, 40), p, false));
        assertEquals("LATE", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 13, 41), p, false));
    }

    @Test
    @DisplayName("早于上班窗起点的打卡归入该时段签到，早到下限之前的脏数据不归类")
    void earlyPunchBeforeInStart() {
        List<AttRulePeriod> onlyMorning = List.of(
            period(1, LocalTime.of(7, 0), LocalTime.of(9, 0), null, null));
        // 06:30 早到 → 归上午签到（状态由 judgeStatus 判正常）
        assertEquals("MORNING_IN",
            engine.judgePunchType(LocalDateTime.of(2026, 12, 7, 6, 30), rule, onlyMorning));
        // 03:00 早于默认早到下限 04:00，视为设备脏数据不归类
        assertNull(engine.judgePunchType(LocalDateTime.of(2026, 12, 7, 3, 0), rule, onlyMorning));
    }

    @Test
    @DisplayName("仅有签到窗的规则（无下班窗）也能补匹配迟到")
    void lateMatchWorksWithoutOutWindow() {
        List<AttRulePeriod> onlyMorning = List.of(
            period(1, LocalTime.of(7, 0), LocalTime.of(9, 0), null, null));
        // 历史 bug：当日结束时间按 inEnd 计算会导致补匹配分支不可达
        assertEquals("MORNING_IN",
            engine.judgePunchType(LocalDateTime.of(2026, 12, 7, 9, 30), rule, onlyMorning));
        // 超出 09:00 + 120 分钟上限（11:00）后不归类
        assertNull(engine.judgePunchType(LocalDateTime.of(2026, 12, 7, 11, 30), rule, onlyMorning));
    }

    @Test
    @DisplayName("免打时段一律判正常")
    void noJudgePeriodAlwaysNormal() {
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(2);
        p.setNoJudge(1);
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 23, 0), p, true));
        assertEquals("NORMAL", engine.judgeStatus(LocalDateTime.of(2026, 12, 7, 23, 0), p, false));
    }
}

package com.att.service;

import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttWhitelist;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 白名单随机打卡时间范围可配置 + 规则窗强约束测试（2026-12-22）。
 */
class WhitelistWindowServiceTest {

    private AttConfigService configService;
    private AttRuleEngine ruleEngine;
    private WhitelistWindowService windowService;
    private Map<String, String> kv;

    @BeforeEach
    void setUp() {
        configService = mock(AttConfigService.class);
        ruleEngine = mock(AttRuleEngine.class);
        kv = new HashMap<>();
        when(configService.get(eq(WhitelistWindowService.KEY_RANDOM_WINDOWS), anyString()))
            .thenAnswer(inv -> kv.getOrDefault(WhitelistWindowService.KEY_RANDOM_WINDOWS, inv.getArgument(1)));
        doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(configService).put(anyString(), anyString());

        AttRule rule = new AttRule();
        rule.setId(1L);
        rule.setRuleName("默认全局规则");
        when(ruleEngine.listActive()).thenReturn(List.of(rule));
        when(ruleEngine.pick(anyList(), nullable(String.class), nullable(String.class), any()))
            .thenReturn(rule);
        when(ruleEngine.getRulePeriods(1L)).thenReturn(List.of(
            period(1, "07:30", "09:00", null, null),
            period(2, "13:00", "13:30", "17:00", "21:00")
        ));

        windowService = new WhitelistWindowService(configService, ruleEngine);
    }

    private static AttRulePeriod period(int no, String inS, String inE, String outS, String outE) {
        AttRulePeriod p = new AttRulePeriod();
        p.setId((long) no);
        p.setPeriodNo(no);
        p.setInStart(inS == null ? null : LocalTime.parse(inS));
        p.setInEnd(inE == null ? null : LocalTime.parse(inE));
        p.setOutStart(outS == null ? null : LocalTime.parse(outS));
        p.setOutEnd(outE == null ? null : LocalTime.parse(outE));
        return p;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> slotMap() {
        Map<String, Object> view = windowService.settingsView();
        assertEquals("默认全局规则", view.get("ruleName"));
        List<Map<String, Object>> slots = (List<Map<String, Object>>) view.get("slots");
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        for (Map<String, Object> s : slots) m.put((String) s.get("slot"), s);
        return m;
    }

    @Test
    @DisplayName("设置页展示当前规则允许范围：上午上班 07:30~09:00、上午下班不可配、下午下班 17:00~21:00")
    void settingsViewShowsRuleBounds() {
        var m = slotMap();
        assertEquals("07:30", m.get("MORNING_IN").get("allowedStart"));
        assertEquals("09:00", m.get("MORNING_IN").get("allowedEnd"));
        assertEquals(true, m.get("MORNING_IN").get("configurable"));
        assertEquals(false, m.get("MORNING_OUT").get("configurable"));
        assertEquals("13:00", m.get("AFTERNOON_IN").get("allowedStart"));
        assertEquals("13:30", m.get("AFTERNOON_IN").get("allowedEnd"));
        assertEquals("17:00", m.get("AFTERNOON_OUT").get("allowedStart"));
        assertEquals("21:00", m.get("AFTERNOON_OUT").get("allowedEnd"));
        assertEquals("08:20", m.get("MORNING_IN").get("start"));
        assertEquals("18:00", m.get("AFTERNOON_OUT").get("end"));
    }

    @Test
    @DisplayName("在规则窗内保存自定义随机范围成功，并可回读")
    void saveWithinRuleBounds() {
        windowService.save(Map.of(
            "MORNING_IN", "08:00-08:45",
            "AFTERNOON_OUT", "17:10-18:30"
        ));
        var m = slotMap();
        assertEquals("08:00", m.get("MORNING_IN").get("start"));
        assertEquals("08:45", m.get("MORNING_IN").get("end"));
        assertEquals(true, m.get("MORNING_IN").get("configured"));
        assertEquals("17:10", m.get("AFTERNOON_OUT").get("start"));
        assertEquals("18:30", m.get("AFTERNOON_OUT").get("end"));
        assertEquals("13:00", m.get("AFTERNOON_IN").get("start")); // 未传保持默认
    }

    @Test
    @DisplayName("超出规则签到窗被拒绝，并提示允许范围")
    void rejectOutOfRuleBounds() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> windowService.save(Map.of("MORNING_IN", "09:10-09:40")));
        assertTrue(ex.getMessage().contains("07:30 ~ 09:00"), ex.getMessage());
        assertTrue(kv.isEmpty(), "校验失败不应半写入");
    }

    @Test
    @DisplayName("超出规则签退窗被拒绝")
    void rejectOutOfOutBounds() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> windowService.save(Map.of("AFTERNOON_OUT", "16:30-17:30")));
        assertTrue(ex.getMessage().contains("17:00 ~ 21:00"), ex.getMessage());
    }

    @Test
    @DisplayName("规则未配签退窗的时段不可设置随机范围")
    void rejectWindowWithoutRuleWindow() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> windowService.save(Map.of("MORNING_OUT", "17:00-18:00")));
        assertTrue(ex.getMessage().contains("签退窗"), ex.getMessage());
    }

    @Test
    @DisplayName("起不早于止、格式非法均拒绝")
    void rejectInvalidRange() {
        assertThrows(IllegalArgumentException.class, () -> windowService.save(Map.of("MORNING_IN", "08:30-08:10")));
        assertThrows(IllegalArgumentException.class, () -> windowService.save(Map.of("MORNING_IN", "8点-9点")));
        assertThrows(IllegalArgumentException.class, () -> windowService.save(Map.of("MORNING_IN", "08:20")));
    }

    @Test
    @DisplayName("传空串恢复默认窗")
    void resetToDefault() {
        windowService.save(Map.of("MORNING_IN", "08:00-08:45"));
        assertEquals("08:00", slotMap().get("MORNING_IN").get("start"));
        windowService.save(Map.of("MORNING_IN", ""));
        assertEquals("08:20", slotMap().get("MORNING_IN").get("start"));
        assertEquals(false, slotMap().get("MORNING_IN").get("configured"));
    }

    @Test
    @DisplayName("白名单生成使用自定义随机窗，且仍与规则窗求交不越界")
    void resolveTargetsUsesConfiguredWindow() {
        windowService.save(Map.of("MORNING_IN", "08:00-08:40", "AFTERNOON_OUT", "17:30-18:30"));
        AttWhitelistService svc = new AttWhitelistService(null, null, null, null, null, null, null, windowService);
        AttWhitelist w = new AttWhitelist();
        w.setCoverPeriod("ALL");
        List<AttRulePeriod> periods = List.of(
            period(1, "07:30", "09:00", null, null),
            period(2, "13:00", "13:30", "17:00", "21:00")
        );
        List<AttWhitelistService.PunchTarget> targets = svc.resolveTargets(w, periods);
        assertEquals(3, targets.size());
        assertEquals("MORNING_IN", targets.get(0).punchType());
        assertEquals(8 * 3600, targets.get(0).startSec());
        assertEquals(8 * 3600 + 40 * 60, targets.get(0).endSec());
        assertEquals("AFTERNOON_OUT", targets.get(2).punchType());
        assertEquals(17 * 3600 + 30 * 60, targets.get(2).startSec());
        assertEquals(18 * 3600 + 30 * 60, targets.get(2).endSec());
    }

    @Test
    @DisplayName("规则改小后旧配置超出规则窗，生成时自动截断到规则窗内")
    void configuredWindowClippedByNarrowedRule() {
        kv.put(WhitelistWindowService.KEY_RANDOM_WINDOWS, "{\"MORNING_IN\":\"08:00-09:30\"}");
        AttWhitelistService svc = new AttWhitelistService(null, null, null, null, null, null, null, windowService);
        AttWhitelist w = new AttWhitelist();
        w.setCoverPeriod("ALL");
        List<AttWhitelistService.PunchTarget> targets = svc.resolveTargets(w,
            List.of(period(1, "07:30", "09:00", null, null)));
        assertEquals(1, targets.size());
        assertEquals(8 * 3600, targets.get(0).startSec());
        assertEquals(9 * 3600, targets.get(0).endSec()); // 被规则窗 09:00 截断
    }
}

package com.att.util;

import com.att.service.AttConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 考勤记录页同步时间说明文案测试。
 * 重点是生产 FIXED 形态（每日 10:05、14:05）能准确告知用户，且不泄漏接口地址/凭据。
 */
class SyncNoticeBuilderTest {

    @Test
    @DisplayName("外部 FIXED：展示每日同步时刻与最近成功同步时间，不泄漏敏感配置")
    void externalFixedProduction() {
        Map<String, String> cfg = new HashMap<>();
        cfg.put(AttConfigService.KEY_ZK_ENABLED, "1");
        cfg.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        cfg.put(AttConfigService.KEY_ZK_TIMES, "10:05,14:05");
        cfg.put(AttConfigService.KEY_ZK_INTERVAL_MIN, "10");
        cfg.put(AttConfigService.KEY_ZK_LAST_SUCCESS, "2026-12-23 10:05:12");
        cfg.put(AttConfigService.KEY_ZK_BASE_URL, "http://192.0.2.10:5016");
        cfg.put(AttConfigService.KEY_ZK_USERNAME, "secretUser");
        cfg.put(AttConfigService.KEY_ZK_PASSWORD, "secretPwd");

        Map<String, Object> out = SyncNoticeBuilder.build(cfg);
        String text = String.valueOf(out.get("text"));
        assertEquals("EXTERNAL", out.get("source"));
        assertEquals("2026-12-23 10:05:12", out.get("lastSuccess"));
        assertTrue(text.contains("系统每日 10:05、14:05 自动同步考勤数据"), text);
        assertTrue(text.contains("最近一次成功同步：2026-12-23 10:05:12"), text);
        assertTrue(text.contains("请勿在同步前将记录判为未打卡"), text);
        assertFalse(text.contains("192.0.2.10"), text);
        assertFalse(text.contains("secretUser"), text);
        assertFalse(text.contains("secretPwd"), text);
    }

    @Test
    @DisplayName("外部 INTERVAL：展示间隔分钟数")
    void externalInterval() {
        Map<String, String> cfg = new HashMap<>();
        cfg.put(AttConfigService.KEY_ZK_ENABLED, "1");
        cfg.put(AttConfigService.KEY_ZK_MODE, "INTERVAL");
        cfg.put(AttConfigService.KEY_ZK_INTERVAL_MIN, "15");
        String text = String.valueOf(SyncNoticeBuilder.build(cfg).get("text"));
        assertTrue(text.contains("系统每 15 分钟自动同步一次考勤数据"), text);
    }

    @Test
    @DisplayName("设备自动同步：展示设备 FIXED 时刻或间隔")
    void deviceSchedule() {
        Map<String, String> fixed = new HashMap<>();
        fixed.put(AttConfigService.KEY_PULL_ENABLED, "1");
        fixed.put(AttConfigService.KEY_PULL_AUTO_ENABLED, "1");
        fixed.put(AttConfigService.KEY_PULL_MODE, "FIXED");
        fixed.put(AttConfigService.KEY_PULL_TIMES, "08:30,17:30");
        String t1 = String.valueOf(SyncNoticeBuilder.build(fixed).get("text"));
        assertTrue(t1.contains("系统每日 08:30、17:30 自动同步考勤设备数据"), t1);

        Map<String, String> interval = new HashMap<>();
        interval.put(AttConfigService.KEY_PULL_ENABLED, "1");
        interval.put(AttConfigService.KEY_PULL_AUTO_ENABLED, "1");
        interval.put(AttConfigService.KEY_PULL_MODE, "INTERVAL");
        interval.put(AttConfigService.KEY_PULL_INTERVAL, "20");
        String t2 = String.valueOf(SyncNoticeBuilder.build(interval).get("text"));
        assertTrue(t2.contains("系统每 20 分钟自动同步一次考勤设备数据"), t2);
    }

    @Test
    @DisplayName("未开启定时同步与空配置兜底：不抛异常且文案明确")
    void noneAndNullConfig() {
        Map<String, Object> none = SyncNoticeBuilder.build(new HashMap<>());
        assertEquals("NONE", none.get("source"));
        assertTrue(String.valueOf(none.get("text")).contains("当前未开启定时自动同步"), String.valueOf(none.get("text")));

        Map<String, Object> nullCfg = SyncNoticeBuilder.build(null);
        assertTrue(String.valueOf(nullCfg.get("text")).contains("数据同步说明"), String.valueOf(nullCfg.get("text")));
    }
}

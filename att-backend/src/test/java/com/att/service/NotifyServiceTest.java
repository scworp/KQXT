package com.att.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 消息提醒单测：Webhook 负载格式、地址校验、开关与去重基础行为。
 */
class NotifyServiceTest {

    @Test
    @DisplayName("Webhook 负载：通用 JSON 含事件/标题/内容；企业微信为 text 格式并正确转义")
    void payloadFormats() {
        String generic = NotifyService.buildPayload("GENERIC", "TASK_FAIL", "备份失败", "磁盘空间不足\n请处理", "2026-12-17 22:00:00");
        assertTrue(generic.contains("\"event\":\"TASK_FAIL\""), generic);
        assertTrue(generic.contains("\"title\":\"备份失败\""), generic);
        assertTrue(generic.contains("磁盘空间不足\\n请处理"), generic);
        assertTrue(generic.contains("\"source\":\"attendance\""), generic);

        String wecom = NotifyService.buildPayload("WECOM", "TEST", "测试消息", "你好", "2026-12-17 22:00:00");
        assertTrue(wecom.contains("\"msgtype\":\"text\""), wecom);
        assertTrue(wecom.contains("【考勤系统】测试消息"), wecom);
        assertTrue(wecom.contains("时间：2026-12-17 22:00:00"), wecom);

        // 引号/反斜杠转义后仍是合法结构（不出现裸引号破坏 JSON）
        String esc = NotifyService.buildPayload("GENERIC", "E", "标题\"x", "a\\b", "t");
        assertTrue(esc.contains("标题\\\"x"), esc);
        assertTrue(esc.contains("a\\\\b"), esc);
    }

    @Test
    @DisplayName("配置校验：启用必须填地址；非 http/https 地址拒绝；WECOM 类型归一")
    void configValidation() {
        AttConfigService cfg = mock(AttConfigService.class);
        NotifyService svc = new NotifyService(cfg);
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(true, "GENERIC", ""));
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(true, "GENERIC", "ftp://example.com/hook"));
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(true, "GENERIC", "not-a-url"));
        assertThrows(IllegalArgumentException.class, () -> svc.testSend("GENERIC", ""));
    }

    @Test
    @DisplayName("SSRF 防护：拒绝环回/链路本地/未指定地址与 userinfo，放行普通内网与公网地址")
    void ssrfTargetValidation() {
        boolean prev = com.att.util.ZkSyncValidator.isAllowLoopback();
        com.att.util.ZkSyncValidator.setAllowLoopback(false);
        try {
            AttConfigService cfg = mock(AttConfigService.class);
            NotifyService svc = new NotifyService(cfg);
            for (String bad : new String[]{
                "http://127.0.0.1/hook", "http://localhost/hook", "https://[::1]/hook",
                "http://169.254.169.254/latest/meta-data", "http://0.0.0.0/hook",
                "http://user:pass@example.com/hook"
            }) {
                assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(true, "GENERIC", bad), bad);
            }
            assertDoesNotThrow(() -> svc.saveConfig(true, "GENERIC", "https://example.com/hook"));
            assertDoesNotThrow(() -> svc.saveConfig(true, "GENERIC", "http://192.0.2.10:5016/hook"));
            verify(cfg).putAll(argThat(m -> "https://example.com/hook".equals(m.get(AttConfigService.KEY_NOTIFY_URL))));
            verify(cfg).putAll(argThat(m -> "http://192.0.2.10:5016/hook".equals(m.get(AttConfigService.KEY_NOTIFY_URL))));
        } finally {
            com.att.util.ZkSyncValidator.setAllowLoopback(prev);
        }
    }

    @Test
    @DisplayName("保存配置：类型与地址归一后写入配置表")
    void saveConfigWrites() {
        AttConfigService cfg = mock(AttConfigService.class);
        when(cfg.snapshot()).thenReturn(java.util.Map.of(
            AttConfigService.KEY_NOTIFY_ENABLED, "1",
            AttConfigService.KEY_NOTIFY_TYPE, "WECOM",
            AttConfigService.KEY_NOTIFY_URL, "https://example.com/hook"));
        NotifyService svc = new NotifyService(cfg);
        var view = svc.saveConfig(true, "wecom", " https://example.com/hook ");
        assertEquals(true, view.get("enabled"));
        assertEquals("WECOM", view.get("type"));
        assertEquals("https://example.com/hook", view.get("url"));
        verify(cfg).putAll(argThat(m -> "1".equals(m.get(AttConfigService.KEY_NOTIFY_ENABLED))
            && "WECOM".equals(m.get(AttConfigService.KEY_NOTIFY_TYPE))
            && "https://example.com/hook".equals(m.get(AttConfigService.KEY_NOTIFY_URL))));
    }
}

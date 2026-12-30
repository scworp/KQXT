package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 外部考勤同步配置校验单测（地址 SSRF 面、账号/密码长度、回看/间隔边界） */
class ZkSyncValidatorTest {

    @Test
    @DisplayName("baseUrl 归一化：去空白/尾部斜杠，接受 http/https 与 IPv6")
    void normalizeBaseUrl() {
        assertEquals("http://192.0.2.10:5016",
            ZkSyncValidator.normalizeBaseUrl("  http://192.0.2.10:5016/  "));
        assertEquals("https://example.local:8443/api",
            ZkSyncValidator.normalizeBaseUrl("https://example.local:8443/api///"));
        String v6 = ZkSyncValidator.normalizeBaseUrl("http://[fd00::1]:5016/");
        assertTrue(v6.startsWith("http://[fd00::1]:5016"), v6);
    }

    @Test
    @DisplayName("baseUrl 非法输入全部拒绝")
    void rejectBadBaseUrl() {
        String[] bad = {
            "", "   ", "ftp://10.0.0.1:5016", "http://user:pass@10.0.0.1:5016",
            "http://10.0.0.1:5016/?a=1", "http://10.0.0.1:5016/#frag",
            "http://", "http://10.0.0.1:70000", "http://10.0.0.1/a b",
            "http://10.0.0.1/\nX-Injected: 1", "javascript:alert(1)"
        };
        for (String s : bad) {
            assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeBaseUrl(s), "应拒绝: " + s);
        }
        assertThrows(IllegalArgumentException.class,
            () -> ZkSyncValidator.normalizeBaseUrl("http://h/" + "a".repeat(210)));
    }

    @Test
    @DisplayName("SSRF 目标限制：默认拒绝环回/链路本地/未指定/组播；allow-loopback 可显式放开环回")
    void rejectsSensitiveTargetsByDefault() {
        String[] bad = {
            "http://127.0.0.1:5016", "http://127.0.0.2:5016", "http://localhost:5016",
            "http://[::1]:5016", "http://169.254.169.254", "http://0.0.0.0:5016",
            "http://224.0.0.1:5016"
        };
        for (String s : bad) {
            assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeBaseUrl(s), "应拒绝: " + s);
        }
        // 私有内网地址按业务需要放行
        assertEquals("http://192.0.2.10:5016", ZkSyncValidator.normalizeBaseUrl("http://192.0.2.10:5016"));
        assertEquals("http://192.168.1.20:5016", ZkSyncValidator.normalizeBaseUrl("http://192.168.1.20:5016"));

        ZkSyncValidator.setAllowLoopback(true);
        try {
            assertEquals("http://127.0.0.1:5016", ZkSyncValidator.normalizeBaseUrl("http://127.0.0.1:5016"));
            assertThrows(IllegalArgumentException.class,
                () -> ZkSyncValidator.normalizeBaseUrl("http://169.254.169.254"));
        } finally {
            ZkSyncValidator.setAllowLoopback(false);
        }
    }

    @Test
    @DisplayName("镜像保留天数：0~3650，默认 180")
    void retentionDaysRange() {
        assertEquals(180, ZkSyncValidator.normalizeRetentionDays(null));
        assertEquals(0, ZkSyncValidator.normalizeRetentionDays(0));
        assertEquals(3650, ZkSyncValidator.normalizeRetentionDays(3650));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeRetentionDays(-1));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeRetentionDays(3651));
    }

    @Test
    @DisplayName("账号/密码：裁剪、长度与控制字符校验；空密码返回 null（不修改）")
    void usernameAndPassword() {
        assertEquals("JG0012_admin", ZkSyncValidator.normalizeUsername("  JG0012_admin "));
        assertEquals("", ZkSyncValidator.normalizeUsername(null));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeUsername("a".repeat(65)));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeUsername("a\nb"));

        assertNull(ZkSyncValidator.normalizePasswordOrNull(null));
        assertNull(ZkSyncValidator.normalizePasswordOrNull("   "));
        assertEquals("P@ss 123", ZkSyncValidator.normalizePasswordOrNull("P@ss 123"));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizePasswordOrNull("x".repeat(257)));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizePasswordOrNull("a\r\nb"));
    }

    @Test
    @DisplayName("回看天数 0~30、间隔 1~1440，默认值兜底")
    void ranges() {
        assertEquals(2, ZkSyncValidator.normalizeLookbackDays(null));
        assertEquals(0, ZkSyncValidator.normalizeLookbackDays(0));
        assertEquals(30, ZkSyncValidator.normalizeLookbackDays(30));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeLookbackDays(-1));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeLookbackDays(31));

        assertEquals(10, ZkSyncValidator.normalizeIntervalMin(null));
        assertEquals(1, ZkSyncValidator.normalizeIntervalMin(1));
        assertEquals(1440, ZkSyncValidator.normalizeIntervalMin(1440));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeIntervalMin(0));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeIntervalMin(1441));
    }

    @Test
    @DisplayName("拉取方式：空/默认按间隔，仅接受 INTERVAL / FIXED")
    void normalizeMode() {
        assertEquals("INTERVAL", ZkSyncValidator.normalizeMode(null));
        assertEquals("INTERVAL", ZkSyncValidator.normalizeMode("  "));
        assertEquals("INTERVAL", ZkSyncValidator.normalizeMode("interval"));
        assertEquals("FIXED", ZkSyncValidator.normalizeMode("fixed"));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeMode("CRON"));
    }

    @Test
    @DisplayName("定时拉取时刻：解析去重排序，非法格式与超量拒绝")
    void normalizeFixedTimes() {
        var times = ZkSyncValidator.normalizeFixedTimes("14:40, 10:10, 10:10");
        assertEquals(2, times.size());
        assertEquals("10:10", times.get(0).toString());
        assertEquals("14:40", times.get(1).toString());
        assertTrue(ZkSyncValidator.normalizeFixedTimes("").isEmpty());
        assertTrue(ZkSyncValidator.normalizeFixedTimes(null).isEmpty());

        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeFixedTimes("25:00"));
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeFixedTimes("10:10,abc"));

        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 13; i++) {
            if (i > 0) many.append(',');
            many.append(String.format("%02d:00", i));
        }
        assertThrows(IllegalArgumentException.class, () -> ZkSyncValidator.normalizeFixedTimes(many.toString()));
    }
}

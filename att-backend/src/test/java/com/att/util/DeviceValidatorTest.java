package com.att.util;

import com.att.entity.AttDevice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-11 / D-12 设备入参校验与 IPv6 地址格式化单测。
 */
class DeviceValidatorTest {

    private static AttDevice hik() {
        AttDevice d = new AttDevice();
        d.setMachineNo("X1");
        d.setPullMode("hik");
        d.setDeviceIp("10.0.0.5");
        d.setHttpPort(80);
        d.setHttpUser("admin");
        d.setHttpPath("/ISAPI/AccessControl/AcsEvent");
        return d;
    }

    @Test
    @DisplayName("D-11 pullMode 白名单归一（hik→HIK、PUSH→push），未知值拒绝")
    void pullModeWhitelist() {
        AttDevice d = hik();
        assertNull(DeviceValidator.normalizeAndValidate(d));
        assertEquals("HIK", d.getPullMode());

        d.setPullMode("push");
        assertNull(DeviceValidator.normalizeAndValidate(d));
        assertEquals("push", d.getPullMode());

        d.setPullMode("4370");
        assertNull(DeviceValidator.normalizeAndValidate(d));
        assertEquals("4370", d.getPullMode());

        AttDevice bad = hik();
        bad.setPullMode("ADMS2");
        String err = DeviceValidator.normalizeAndValidate(bad);
        assertNotNull(err);
        assertTrue(err.contains("对接模式"), err);
    }

    @Test
    @DisplayName("D-11 端口与拉取间隔越界被拒")
    void numericRanges() {
        AttDevice d = hik();
        d.setHttpPort(0);
        assertNotNull(DeviceValidator.normalizeAndValidate(d));
        d.setHttpPort(65536);
        assertNotNull(DeviceValidator.normalizeAndValidate(d));
        d.setHttpPort(8080);
        assertNull(DeviceValidator.normalizeAndValidate(d));

        d.setPullIntervalMin(0);
        assertNotNull(DeviceValidator.normalizeAndValidate(d));
        d.setPullIntervalMin(1441);
        assertNotNull(DeviceValidator.normalizeAndValidate(d));
        d.setPullIntervalMin(1440);
        assertNull(DeviceValidator.normalizeAndValidate(d));
    }

    @Test
    @DisplayName("D-11 文本长度、路径格式与拉取必填项校验")
    void textAndRequired() {
        AttDevice noIp = hik();
        noIp.setDeviceIp(null);
        String err = DeviceValidator.normalizeAndValidate(noIp);
        assertNotNull(err);
        assertTrue(err.contains("设备 IP"), err);

        AttDevice noUser = hik();
        noUser.setHttpUser(" ");
        err = DeviceValidator.normalizeAndValidate(noUser);
        assertNotNull(err);
        assertTrue(err.contains("Web 账号"), err);

        AttDevice longName = hik();
        longName.setMachineNo("M".repeat(65));
        assertNotNull(DeviceValidator.normalizeAndValidate(longName));

        AttDevice badPath = hik();
        badPath.setHttpPath("@evil.example/x");
        assertNotNull(DeviceValidator.normalizeAndValidate(badPath));

        AttDevice dahua = hik();
        dahua.setPullMode("DAHUA");
        dahua.setHttpPath("AttendanceRecord");
        assertNull(DeviceValidator.normalizeAndValidate(dahua));
        dahua.setHttpPath("action=doFindName&name=AccessControlCardRec");
        assertNull(DeviceValidator.normalizeAndValidate(dahua));
        dahua.setHttpPath("a b");
        assertNotNull(DeviceValidator.normalizeAndValidate(dahua));
        dahua.setHttpPath("http://evil/x");
        assertNotNull(DeviceValidator.normalizeAndValidate(dahua));

        AttDevice badKey = hik();
        badKey.setCommKey("abc-xyz");
        assertNotNull(DeviceValidator.normalizeAndValidate(badKey));
    }

    @Test
    @DisplayName("D-12 IPv6 字面量被接受并去方括号，链路本地/域名/组播仍拒绝")
    void ipv6Validation() {
        AttDevice v6 = hik();
        v6.setDeviceIp("[::1]");
        assertNull(DeviceValidator.normalizeAndValidate(v6));
        assertEquals("::1", v6.getDeviceIp());

        AttDevice loop = hik();
        loop.setDeviceIp("::1");
        assertNull(DeviceValidator.normalizeAndValidate(loop));

        AttDevice link = hik();
        link.setDeviceIp("fe80::1");
        String err = DeviceValidator.normalizeAndValidate(link);
        assertNotNull(err);
        assertTrue(err.contains("链路本地"), err);

        AttDevice domain = hik();
        domain.setDeviceIp("evil.example.com");
        assertNotNull(DeviceValidator.normalizeAndValidate(domain));

        AttDevice v4 = hik();
        v4.setDeviceIp("192.168.1.10");
        assertNull(DeviceValidator.normalizeAndValidate(v4));
    }
}

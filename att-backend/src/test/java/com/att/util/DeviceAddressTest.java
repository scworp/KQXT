package com.att.util;

import com.att.entity.AttDevice;
import com.att.service.DahuaCgiService;
import com.att.service.HikvisionIsapiService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-12 IPv6 HTTP 基础地址构造单测。
 */
class DeviceAddressTest {

    @Test
    @DisplayName("D-12 IPv6 自动加方括号，URI 解析 host 非空")
    void ipv6Bracketed() {
        assertEquals("http://[::1]:80", DeviceAddress.httpBase("::1", 80));
        String base = DeviceAddress.httpBase("::1", 8080);
        assertEquals("http://[::1]:8080", base);
        URI u = URI.create(base + "/ISAPI/System/deviceInfo");
        assertNotNull(u.getHost(), "IPv6 URL 必须能解析出 host");
        assertEquals("[::1]", u.getHost());
        assertEquals(8080, u.getPort());

        assertEquals("http://[fe80::1]:80", DeviceAddress.httpBase("fe80::1", null));
        assertEquals("http://[2001:db8::1]:8080", DeviceAddress.httpBase("[2001:db8::1]", 8080));
    }

    @Test
    @DisplayName("D-12 IPv4 与历史脏配置（误填协议头/路径/端口）仍兼容")
    void ipv4AndLegacyTolerance() {
        assertEquals("http://127.0.0.1:8080", DeviceAddress.httpBase("127.0.0.1", 8080));
        assertEquals("http://127.0.0.1:80", DeviceAddress.httpBase("127.0.0.1:9999", null));
        assertEquals("http://127.0.0.1:80", DeviceAddress.httpBase("http://127.0.0.1/foo", null));
        assertNull(DeviceAddress.httpBase("  ", 80));
        assertNull(DeviceAddress.httpBase(null, 80));
    }

    @Test
    @DisplayName("D-12 海康/大华适配器 baseUrl 对 IPv6 均生成合法 URL")
    void adaptersUseBracketedIpv6() {
        AttDevice d = new AttDevice();
        d.setDeviceIp("::1");
        d.setHttpPort(18098);
        // 海康/大华 baseUrl 包级可见，直接验证
        HikvisionIsapiService hik = new HikvisionIsapiService(null, null, null);
        DahuaCgiService dahua = new DahuaCgiService(null, null, null);
        assertEquals("http://[::1]:18098", hik.baseUrl(d));
        assertEquals("http://[::1]:18098", dahua.baseUrl(d));
        assertNotNull(URI.create(hik.baseUrl(d) + "/ISAPI/System/deviceInfo").getHost());
        assertNotNull(URI.create(dahua.baseUrl(d) + "/cgi-bin/magicBox.cgi?action=getDeviceType").getHost());
    }
}

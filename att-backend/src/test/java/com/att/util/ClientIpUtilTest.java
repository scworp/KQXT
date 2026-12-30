package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实来源 IP 解析安全单测（P1-1）：
 * 反代场景只采信最右侧（代理追加）的合法 IP，客户端自带的首段 XFF / 非法字面量都不能伪造来源。
 */
class ClientIpUtilTest {

    private MockHttpServletRequest req(String remoteAddr) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remoteAddr);
        return r;
    }

    @Test
    @DisplayName("直连非环回地址时忽略所有转发头（防伪造绕过白名单）")
    void directNonLoopbackIgnoresForwardedHeaders() {
        MockHttpServletRequest r = req("203.0.113.9");
        r.addHeader("X-Forwarded-For", "127.0.0.1, 10.0.0.1");
        r.addHeader("X-Real-IP", "127.0.0.1");
        assertEquals("203.0.113.9", ClientIpUtil.resolve(r));
    }

    @Test
    @DisplayName("本机反代：多段 XFF 只取最右侧代理追加的真实来源")
    void loopbackProxyTakesRightmostXff() {
        MockHttpServletRequest r = req("127.0.0.1");
        r.addHeader("X-Forwarded-For", "10.0.0.1, 203.0.113.7");
        assertEquals("203.0.113.7", ClientIpUtil.resolve(r));
    }

    @Test
    @DisplayName("非法转发头不回落环回地址（防畸形头冒充本机）")
    void invalidForwardedValuesFailClosed() {
        MockHttpServletRequest r = req("127.0.0.1");
        r.addHeader("X-Forwarded-For", "10.evil");
        assertEquals("", ClientIpUtil.resolve(r));

        MockHttpServletRequest r2 = req("127.0.0.1");
        r2.addHeader("X-Forwarded-For", "not-an-ip, 192.168.1.20");
        assertEquals("192.168.1.20", ClientIpUtil.resolve(r2));

        MockHttpServletRequest r3 = req("127.0.0.1");
        r3.addHeader("X-Real-IP", "198.51.100.4");
        assertEquals("198.51.100.4", ClientIpUtil.resolve(r3));

        MockHttpServletRequest r4 = req("127.0.0.1");
        r4.addHeader("X-Real-IP", "10.evil");
        assertEquals("", ClientIpUtil.resolve(r4));
    }

    @Test
    @DisplayName("IPv4 映射地址归一化并按字面量校验")
    void ipv4MappedAddressNormalized() {
        MockHttpServletRequest r = req("::ffff:127.0.0.1");
        r.addHeader("X-Forwarded-For", "::ffff:192.168.1.5");
        assertEquals("192.168.1.5", ClientIpUtil.resolve(r));
        assertTrue(ClientIpUtil.isLoopback("::ffff:127.0.0.1"));
    }

    @Test
    @DisplayName("IP 字面量判定：拒绝域名、超界与畸形字符串")
    void ipLiteralValidation() {
        assertTrue(ClientIpUtil.isIpLiteral("10.0.0.1"));
        assertTrue(ClientIpUtil.isIpLiteral("127.0.0.1"));
        assertTrue(ClientIpUtil.isIpLiteral("::1"));
        assertTrue(ClientIpUtil.isIpLiteral("2001:db8::1"));
        assertFalse(ClientIpUtil.isIpLiteral("10.evil"));
        assertFalse(ClientIpUtil.isIpLiteral("999.1.1.1"));
        assertFalse(ClientIpUtil.isIpLiteral("example.com"));
        assertFalse(ClientIpUtil.isIpLiteral("10.0.0.1:8080"));
        assertFalse(ClientIpUtil.isIpLiteral(""));
        assertFalse(ClientIpUtil.isIpLiteral(null));
    }
}

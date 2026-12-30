package com.att.config;

import com.att.mapper.AttUserMapper;
import com.att.service.PermService;
import com.att.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 中控 /iclock 鉴权：配置密钥后必须验密钥，内网 IP 不再绕过；未配置密钥才回退内网信任。
 */
class AuthInterceptorTest {

    private AuthInterceptor interceptor(String iclockSecret, String allowPrefixes) {
        return new AuthInterceptor(mock(JwtUtil.class), mock(AttUserMapper.class), mock(PermService.class),
            "webhook-secret", iclockSecret, allowPrefixes);
    }

    private boolean handle(AuthInterceptor it, String uri, String remoteAddr, String keyHeader, String keyParam) throws Exception {
        HttpServletRequest req = new MockHttpServletRequest("GET", uri);
        ((MockHttpServletRequest) req).setRemoteAddr(remoteAddr);
        if (keyHeader != null) ((MockHttpServletRequest) req).addHeader("X-Device-Key", keyHeader);
        if (keyParam != null) ((MockHttpServletRequest) req).addParameter("key", keyParam);
        HttpServletResponse resp = new MockHttpServletResponse();
        return it.preHandle(req, resp, new Object());
    }

    @Test
    @DisplayName("已配置 iclock 密钥：内网来源无密钥/错密钥均 401，正确密钥放行")
    @SuppressWarnings("unchecked")
    void iclockRequiresKeyWhenConfigured() throws Exception {
        AuthInterceptor it = interceptor("iclock-real-secret", "100.64.");
        assertFalse(handle(it, "/iclock/getrequest?SN=DEV1", "192.168.1.50", null, null), "内网无密钥不得放行");
        assertFalse(handle(it, "/iclock/cdata?SN=DEV1", "10.0.0.8", "wrong-key", null), "内网错密钥不得放行");
        assertFalse(handle(it, "/iclock/ping?SN=DEV1", "127.0.0.1", null, "wrong-key"), "回环错密钥不得放行");
        assertTrue(handle(it, "/iclock/getrequest?SN=DEV1", "8.8.8.8", "iclock-real-secret", null), "正确密钥应放行");
        assertTrue(handle(it, "/iclock/cdata?SN=DEV1", "8.8.8.8", null, "iclock-real-secret"), "URL 参数密钥应放行");
    }

    @Test
    @DisplayName("未配置 iclock 密钥：内网与自定义前缀放行，公网来源拒绝")
    void iclockFallsBackToTrustedIpWhenNoSecret() throws Exception {
        AuthInterceptor it = interceptor("", "100.64.");
        assertTrue(handle(it, "/iclock/cdata?SN=DEV1", "192.168.1.50", null, null));
        assertTrue(handle(it, "/iclock/cdata?SN=DEV1", "100.64.0.1", null, null));
        assertFalse(handle(it, "/iclock/cdata?SN=DEV1", "8.8.8.8", null, null));
        assertFalse(handle(it, "/iclock/cdata?SN=DEV1", "10.evil", null, null));
    }
}

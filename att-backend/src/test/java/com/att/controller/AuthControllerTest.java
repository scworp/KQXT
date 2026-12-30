package com.att.controller;

import com.att.mapper.AttRoleMenuMapper;
import com.att.mapper.AttUserMapper;
import com.att.service.OpLogService;
import com.att.service.PermService;
import com.att.util.JwtUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * /api/auth/info 未登录必须返回 HTTP 401（而非 HTTP 200 + body code=401），便于网关与监控识别。
 */
class AuthControllerTest {

    @Test
    @DisplayName("未登录与无效 Token 查询 /auth/info 均返回 HTTP 401 且业务码 401")
    @SuppressWarnings("unchecked")
    void infoReturnsHttp401() {
        AuthController c = new AuthController(mock(AttUserMapper.class), mock(AttRoleMenuMapper.class),
            mock(JwtUtil.class), mock(OpLogService.class), mock(PermService.class));
        for (String auth : new String[]{null, "", "Bearer invalid-token"}) {
            ResponseEntity<?> r = c.info(auth);
            assertEquals(HttpStatusCode.valueOf(401), r.getStatusCode(), "auth=" + auth);
            assertNotNull(r.getBody());
            assertEquals(401, ((com.att.common.Result<?>) r.getBody()).getCode());
        }
    }
}

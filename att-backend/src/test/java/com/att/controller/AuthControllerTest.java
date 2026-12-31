package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttRoleMenuMapper;
import com.att.mapper.AttUserMapper;
import com.att.service.AttConfigService;
import com.att.service.OpLogService;
import com.att.service.PermService;
import com.att.util.JwtUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * /api/auth/info 未登录必须返回 HTTP 401（而非 HTTP 200 + body code=401），便于网关与监控识别。
 * <p>
 * 另覆盖：/auth/info 透出打卡时刻「按需查看」开关（record.punch.time.visible，默认关闭），
 * 前端据此决定是否给考勤管理员显示「查看」入口。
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

    private static AttUser enabledUser(long id, String username, String role) {
        AttUser user = new AttUser();
        user.setId(id);
        user.setUsername(username);
        user.setRole(role);
        user.setEnabled(1);
        user.setTokenVersion(0);
        return user;
    }

    @Test
    @DisplayName("/auth/info 透出打卡时刻按需查看开关（默认关），供前端决定是否显示「查看」入口")
    @SuppressWarnings("unchecked")
    void infoCarriesPunchTimeVisibleSwitch() {
        AttUserMapper userMapper = mock(AttUserMapper.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        PermService permService = mock(PermService.class);
        AttConfigService cfg = mock(AttConfigService.class);
        AuthController c = new AuthController(userMapper, mock(AttRoleMenuMapper.class), jwtUtil,
            mock(OpLogService.class), permService);
        // 配置服务是可选注入（单测手工构造时为 null 视为关闭），这里显式注入以验证开关透出
        ReflectionTestUtils.setField(c, "configService", cfg);

        AttUser user = enabledUser(1L, "manager", "MANAGER");
        when(jwtUtil.parseToken("t")).thenReturn(Map.of("userId", 1L, "tv", 0));
        when(userMapper.selectById(1L)).thenReturn(user);
        when(permService.effectiveOf(user)).thenReturn(java.util.Set.of("record.view"));

        // 开关默认关闭
        when(cfg.punchTimeVisible()).thenReturn(false);
        ResponseEntity<?> off = c.info("Bearer t");
        assertEquals(200, off.getStatusCode().value());
        Map<String, Object> offData = (Map<String, Object>) ((Result<?>) off.getBody()).getData();
        assertEquals(Boolean.FALSE, offData.get("punchTimeVisible"));

        // 开启后置为 true（前端据此显示「查看」入口）
        when(cfg.punchTimeVisible()).thenReturn(true);
        ResponseEntity<?> on = c.info("Bearer t");
        Map<String, Object> onData = (Map<String, Object>) ((Result<?>) on.getBody()).getData();
        assertEquals(Boolean.TRUE, onData.get("punchTimeVisible"));
        assertEquals("MANAGER", onData.get("role"), "原有字段保持不变");
    }

    @Test
    @DisplayName("配置服务为 null（未注入）时 /auth/info 按关闭处理，不抛异常")
    @SuppressWarnings("unchecked")
    void infoTreatsMissingConfigServiceAsOff() {
        AttUserMapper userMapper = mock(AttUserMapper.class);
        JwtUtil jwtUtil = mock(JwtUtil.class);
        PermService permService = mock(PermService.class);
        AuthController c = new AuthController(userMapper, mock(AttRoleMenuMapper.class), jwtUtil,
            mock(OpLogService.class), permService);
        AttUser user = enabledUser(2L, "manager", "MANAGER");
        when(jwtUtil.parseToken("t")).thenReturn(Map.of("userId", 2L, "tv", 0));
        when(userMapper.selectById(2L)).thenReturn(user);
        when(permService.effectiveOf(user)).thenReturn(java.util.Set.of("record.view"));

        ResponseEntity<?> r = c.info("Bearer t");
        Map<String, Object> data = (Map<String, Object>) ((Result<?>) r.getBody()).getData();
        assertEquals(Boolean.FALSE, data.get("punchTimeVisible"));
    }
}

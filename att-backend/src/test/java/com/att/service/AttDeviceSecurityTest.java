package com.att.service;

import com.att.entity.AttDevice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 设备模块安全单测：D-3 编辑字段白名单、D-4 海康事件路径 SSRF 校验。
 */
class AttDeviceSecurityTest {

    // ========== D-3: 可编辑字段白名单 ==========

    @Test
    @DisplayName("D-3 白名单只保留业务字段，运行时字段一律不拷贝")
    void editableFieldsWhitelist() {
        AttDevice src = new AttDevice();
        src.setId(7L);
        src.setMachineNo("X1");
        src.setDeviceIp("10.0.0.5");
        src.setPullMode("4370");
        src.setPullEnabled(1);
        // 以下是攻击者夹带的运行时字段
        src.setOnline(1);
        src.setLastHeartbeat(LocalDateTime.now());
        src.setLastPullTime(LocalDateTime.now());
        src.setLastPullPunch(LocalDateTime.of(2099, 1, 1, 0, 0));
        src.setAutoRegistered(1);
        src.setCreateTime(LocalDateTime.of(2000, 1, 1, 0, 0));

        AttDevice safe = AttDeviceService.editableFields(src);
        assertEquals("X1", safe.getMachineNo());
        assertEquals("10.0.0.5", safe.getDeviceIp());
        assertEquals("4370", safe.getPullMode());
        assertEquals(1, safe.getPullEnabled());
        assertNull(safe.getOnline(), "在线状态不得被写入");
        assertNull(safe.getLastHeartbeat(), "心跳不得被写入");
        assertNull(safe.getLastPullTime(), "拉取时间不得被写入");
        assertNull(safe.getLastPullPunch(), "拉取水位不得被写入（否则永久跳过拉取）");
        assertNull(safe.getAutoRegistered(), "自动注册标记不得被写入");
        assertNull(safe.getCreateTime(), "创建时间不得被写入");
    }

    @Test
    @DisplayName("D-3 密码空串归一为 null（留空=不修改），非空原样保留")
    void editableFieldsPasswordBlank() {
        AttDevice src = new AttDevice();
        src.setCommKey("   ");
        src.setHttpPass("");
        AttDevice safe = AttDeviceService.editableFields(src);
        assertNull(safe.getCommKey());
        assertNull(safe.getHttpPass());

        src.setCommKey("1234");
        src.setHttpPass("P@ssw0rd");
        safe = AttDeviceService.editableFields(src);
        assertEquals("1234", safe.getCommKey());
        assertEquals("P@ssw0rd", safe.getHttpPass());
    }

    @Test
    @DisplayName("D-3 HTTP 拉取设备字段仍在白名单内（不被误伤）")
    void editableFieldsHttpFields() {
        AttDevice src = new AttDevice();
        src.setPullMode("HIK");
        src.setHttpPort(8080);
        src.setHttpUser("admin");
        src.setHttpPass("pwd");
        src.setHttpPath("/ISAPI/AccessControl/AcsEvent");
        AttDevice safe = AttDeviceService.editableFields(src);
        assertEquals(8080, safe.getHttpPort());
        assertEquals("admin", safe.getHttpUser());
        assertEquals("pwd", safe.getHttpPass());
        assertEquals("/ISAPI/AccessControl/AcsEvent", safe.getHttpPath());
    }

    // ========== D-4: 海康事件路径 SSRF 校验 ==========

    @Test
    @DisplayName("D-4 合法 ISAPI 相对路径与留空均通过")
    void httpPathValid() {
        assertNull(HikvisionIsapiService.validateHttpPath(null));
        assertNull(HikvisionIsapiService.validateHttpPath("  "));
        assertNull(HikvisionIsapiService.validateHttpPath("/ISAPI/AccessControl/AcsEvent"));
        assertNull(HikvisionIsapiService.validateHttpPath("/ISAPI/Attendance/records"));
    }

    @Test
    @DisplayName("D-4 @ 注入改变 URI host 被拒（核心 SSRF 用例）")
    void httpPathAtInjectionRejected() {
        String err = HikvisionIsapiService.validateHttpPath("@evil.example/x");
        assertNotNull(err);
        assertTrue(err.contains("/") || err.contains("开头"), err);
    }

    @Test
    @DisplayName("D-4 协议头/绝对路径/目录穿越/控制字符/超长均被拒")
    void httpPathBadInputsRejected() {
        assertNotNull(HikvisionIsapiService.validateHttpPath("http://evil.example/x"));
        assertNotNull(HikvisionIsapiService.validateHttpPath("//evil.example/x"));
        assertNotNull(HikvisionIsapiService.validateHttpPath("/ISAPI/../../etc"));
        assertNotNull(HikvisionIsapiService.validateHttpPath("/ISAPI/path with space"));
        assertNotNull(HikvisionIsapiService.validateHttpPath("/ISAPI/a\u0000b"));
        StringBuilder sb = new StringBuilder("/ISAPI/");
        for (int i = 0; i < 300; i++) sb.append('a');
        assertNotNull(HikvisionIsapiService.validateHttpPath(sb.toString()));
    }
}

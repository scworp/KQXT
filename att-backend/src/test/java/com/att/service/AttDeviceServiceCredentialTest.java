package com.att.service;

import com.att.entity.AttDevice;
import com.att.mapper.AttDeviceMapper;
import com.att.util.CredentialCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D-10 / D-15 设备凭据写入加密、读取解密与前端脱敏标记单测。
 */
class AttDeviceServiceCredentialTest {

    @Test
    @DisplayName("D-15 新增/编辑设备时凭据加密落库，不存明文")
    void saveAndUpdateEncryptCredentials() {
        AttDeviceMapper mapper = mock(AttDeviceMapper.class);
        when(mapper.insert(any(AttDevice.class))).thenReturn(1);
        when(mapper.updateById(any(AttDevice.class))).thenReturn(1);
        CredentialCipher cipher = CredentialCipher.forSecret("svc-test");
        AttDeviceService svc = new AttDeviceService(mapper, cipher);

        AttDevice in = new AttDevice();
        in.setMachineNo("H1");
        in.setPullMode("HIK");
        in.setDeviceIp("10.0.0.1");
        in.setHttpUser("admin");
        in.setHttpPass("Secret123");
        in.setCommKey("123456");
        assertTrue(svc.saveEditable(in));

        ArgumentCaptor<AttDevice> cap = ArgumentCaptor.forClass(AttDevice.class);
        verify(mapper).insert(cap.capture());
        AttDevice saved = cap.getValue();
        assertNotNull(saved.getHttpPass());
        assertTrue(saved.getHttpPass().startsWith(CredentialCipher.PREFIX), saved.getHttpPass());
        assertFalse(saved.getHttpPass().contains("Secret123"));
        assertTrue(saved.getCommKey().startsWith(CredentialCipher.PREFIX));
        assertFalse(saved.getCommKey().contains("123456"));

        AttDevice upd = new AttDevice();
        upd.setId(9L);
        upd.setMachineNo("H1");
        upd.setHttpPass("NewPass");
        assertTrue(svc.updateEditable(upd));
        ArgumentCaptor<AttDevice> cap2 = ArgumentCaptor.forClass(AttDevice.class);
        verify(mapper).updateById(cap2.capture());
        assertTrue(cap2.getValue().getHttpPass().startsWith(CredentialCipher.PREFIX));
    }

    @Test
    @DisplayName("D-10/D-15 前端 getById 回填 commKeySet/httpPassSet 且不返回密文或明文")
    void getByIdFillsFlagsAndHidesCredentials() {
        AttDeviceMapper mapper = mock(AttDeviceMapper.class);
        CredentialCipher cipher = CredentialCipher.forSecret("svc-test-2");
        String encPass = cipher.encrypt("Pwd");
        String encKey = cipher.encrypt("4321");
        // 每次 selectById 返回新对象（真实 DB 行为），避免 getById 脱敏后影响后续内部读取
        when(mapper.selectById(3L)).thenAnswer(inv -> {
            AttDevice row = new AttDevice();
            row.setId(3L);
            row.setMachineNo("H2");
            row.setHttpUser("admin");
            row.setHttpPass(encPass);
            row.setCommKey(encKey);
            return row;
        });

        AttDeviceService svc = new AttDeviceService(mapper, cipher);
        AttDevice out = svc.getById(3L);
        assertNull(out.getHttpPass(), "响应不得返回密码");
        assertNull(out.getCommKey(), "响应不得返回通信密码");
        assertEquals(Boolean.TRUE, out.getHttpPassSet(), "D-10 httpPassSet 必须回填");
        assertEquals(Boolean.TRUE, out.getCommKeySet());

        // 内部链路可拿到解密后的明文
        AttDevice internal = svc.getByIdWithCreds(3L);
        assertEquals("Pwd", internal.getHttpPass());
        assertEquals("4321", internal.getCommKey());
    }
}

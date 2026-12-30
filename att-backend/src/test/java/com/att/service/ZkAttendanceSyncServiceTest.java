package com.att.service;

import com.att.dto.ZkSyncConfigDTO;
import com.att.util.CredentialCipher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

/** 外部考勤同步服务配置单测：密码加密落库/不回显、启用前置校验、留空不改密码与参数边界 */
class ZkAttendanceSyncServiceTest {

    private static Map<String, String> baseConfig() {
        Map<String, String> m = new HashMap<>();
        m.put(AttConfigService.KEY_ZK_ENABLED, "0");
        m.put(AttConfigService.KEY_ZK_BASE_URL, "http://192.0.2.10:5016");
        m.put(AttConfigService.KEY_ZK_USERNAME, "");
        m.put(AttConfigService.KEY_ZK_PASSWORD, "");
        m.put(AttConfigService.KEY_ZK_TOKEN, "");
        m.put(AttConfigService.KEY_ZK_LOOKBACK_DAYS, "2");
        m.put(AttConfigService.KEY_ZK_INTERVAL_MIN, "10");
        return m;
    }

    private ZkAttendanceSyncService serviceWith(Map<String, String> store, CredentialCipher cipher) {
        AttConfigService cfg = mock(AttConfigService.class);
        when(cfg.snapshot()).thenAnswer(inv -> new HashMap<>(store));
        when(cfg.putAll(anyMap())).thenAnswer(inv -> {
            Map<String, String> arg = inv.getArgument(0);
            store.putAll(arg);
            return arg.size();
        });
        ZkAttendanceProjectionService projection = mock(ZkAttendanceProjectionService.class);
        return new ZkAttendanceSyncService(cfg, cipher, projection, mock(OpLogService.class));
    }

    @Test
    @DisplayName("保存配置：密码 AES-GCM 加密落库、接口视图只返回 passwordSet，绝不回显明文/密文")
    void saveEncryptsPasswordAndHidesIt() {
        Map<String, String> store = baseConfig();
        CredentialCipher cipher = CredentialCipher.forSecret("zk-svc-test");
        ZkAttendanceSyncService svc = serviceWith(store, cipher);

        ZkSyncConfigDTO dto = new ZkSyncConfigDTO();
        dto.setEnabled(false);
        dto.setBaseUrl(" http://192.0.2.10:5016/ ");
        dto.setUsername(" JG0012_admin ");
        dto.setPassword("ZkPass@123");
        dto.setLookbackDays(2);
        dto.setIntervalMin(10);
        Map<String, Object> view = svc.saveConfig(dto);

        assertEquals(false, view.get("enabled"));
        assertEquals("http://192.0.2.10:5016", view.get("baseUrl"));
        assertEquals("JG0012_admin", view.get("username"));
        assertEquals(true, view.get("passwordSet"));
        assertFalse(view.containsKey("password"), "视图不得包含 password 字段");
        String viewText = String.valueOf(view);
        assertFalse(viewText.contains("ZkPass@123"));
        assertFalse(viewText.contains("enc:v1:"));

        String stored = store.get(AttConfigService.KEY_ZK_PASSWORD);
        assertNotNull(stored);
        assertTrue(stored.startsWith(CredentialCipher.PREFIX), stored);
        assertFalse(stored.contains("ZkPass@123"));
        assertEquals("ZkPass@123", cipher.decrypt(stored), "密文应可被同一密钥解密");

        // 密码留空但账号变更：必须重新填写密码（防止旧密码静默绑定新账号/新地址）
        ZkSyncConfigDTO dto2 = new ZkSyncConfigDTO();
        dto2.setUsername("JG0012_other");
        dto2.setPassword("");
        IllegalArgumentException changed = assertThrows(IllegalArgumentException.class,
            () -> svc.saveConfig(dto2));
        assertTrue(changed.getMessage().contains("重新填写"), changed.getMessage());
        assertEquals(stored, store.get(AttConfigService.KEY_ZK_PASSWORD));
        assertEquals("JG0012_admin", store.get(AttConfigService.KEY_ZK_USERNAME));

        // 填写新密码后允许变更账号
        dto2.setPassword("NewPass@456");
        Map<String, Object> view2 = svc.saveConfig(dto2);
        assertEquals("JG0012_other", view2.get("username"));
        assertEquals(true, view2.get("passwordSet"));
        assertNotEquals(stored, store.get(AttConfigService.KEY_ZK_PASSWORD));
        assertEquals("NewPass@456", cipher.decrypt(store.get(AttConfigService.KEY_ZK_PASSWORD)));
        assertEquals("http://192.0.2.10:5016", view2.get("baseUrl"));
        assertEquals(2, view2.get("lookbackDays"));
        assertEquals(10, view2.get("intervalMin"));
        assertEquals(180, view2.get("retentionDays"));

        // 同地址同账号留空密码保存：不修改密码
        ZkSyncConfigDTO dto3 = new ZkSyncConfigDTO();
        dto3.setBaseUrl("http://192.0.2.10:5016/");
        dto3.setUsername("JG0012_other");
        Map<String, Object> view3 = svc.saveConfig(dto3);
        assertEquals(true, view3.get("passwordSet"));
        assertEquals("JG0012_other", view3.get("username"));
        assertEquals("NewPass@456", cipher.decrypt(store.get(AttConfigService.KEY_ZK_PASSWORD)));
        assertFalse(String.valueOf(view3).contains("NewPass@456"));
    }

    @Test
    @DisplayName("baseUrl 变更未填密码保存被拒；新地址测试连接不回退已保存密码")
    void changeTargetRequiresPassword() {
        Map<String, String> store = baseConfig();
        CredentialCipher cipher = CredentialCipher.forSecret("zk-svc-test-4");
        ZkAttendanceSyncService svc = serviceWith(store, cipher);

        ZkSyncConfigDTO save = new ZkSyncConfigDTO();
        save.setEnabled(false);
        save.setBaseUrl("http://192.0.2.10:5016");
        save.setUsername("JG0012_admin");
        save.setPassword("SavedPass@123");
        svc.saveConfig(save);

        ZkSyncConfigDTO changeBase = new ZkSyncConfigDTO();
        changeBase.setBaseUrl("http://192.0.2.11:5016");
        changeBase.setUsername("JG0012_admin");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> svc.saveConfig(changeBase));
        assertTrue(ex.getMessage().contains("重新填写"), ex.getMessage());
        assertEquals("http://192.0.2.10:5016", store.get(AttConfigService.KEY_ZK_BASE_URL));
        assertEquals("JG0012_admin", store.get(AttConfigService.KEY_ZK_USERNAME));

        com.att.dto.ZkSyncTestDTO testNewTarget = new com.att.dto.ZkSyncTestDTO();
        testNewTarget.setBaseUrl("http://192.0.2.11:5016");
        IllegalArgumentException testEx = assertThrows(IllegalArgumentException.class,
            () -> svc.testConnection(testNewTarget));
        assertTrue(testEx.getMessage().contains("重新填写"), testEx.getMessage());

        com.att.dto.ZkSyncTestDTO testNewUser = new com.att.dto.ZkSyncTestDTO();
        testNewUser.setBaseUrl("http://192.0.2.10:5016");
        testNewUser.setUsername("other_user");
        IllegalArgumentException userEx = assertThrows(IllegalArgumentException.class,
            () -> svc.testConnection(testNewUser));
        assertTrue(userEx.getMessage().contains("重新填写"), userEx.getMessage());

        // 环回地址默认被拒（管理员保存也被拦截）
        ZkSyncConfigDTO loop = new ZkSyncConfigDTO();
        loop.setBaseUrl("http://127.0.0.1:5016");
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(loop));
    }

    @Test
    @DisplayName("校验：非法地址/启用缺账号或缺密码/越界参数被拒，且不落库")
    void rejectsInvalidConfig() {
        Map<String, String> store = baseConfig();
        CredentialCipher cipher = CredentialCipher.forSecret("zk-svc-test-2");
        ZkAttendanceSyncService svc = serviceWith(store, cipher);

        ZkSyncConfigDTO badUrl = new ZkSyncConfigDTO();
        badUrl.setBaseUrl("ftp://10.0.0.1:5016");
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(badUrl));
        ZkSyncConfigDTO userInfo = new ZkSyncConfigDTO();
        userInfo.setBaseUrl("http://user@10.0.0.1:5016");
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(userInfo));

        ZkSyncConfigDTO enableNoPass = new ZkSyncConfigDTO();
        enableNoPass.setEnabled(true);
        enableNoPass.setUsername("JG0012_admin");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> svc.saveConfig(enableNoPass));
        assertTrue(ex.getMessage().contains("密码"), ex.getMessage());

        ZkSyncConfigDTO enableNoUser = new ZkSyncConfigDTO();
        enableNoUser.setEnabled(true);
        enableNoUser.setPassword("P@ss");
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
            () -> svc.saveConfig(enableNoUser));
        assertTrue(ex2.getMessage().contains("账号"), ex2.getMessage());

        ZkSyncConfigDTO badDays = new ZkSyncConfigDTO();
        badDays.setLookbackDays(31);
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(badDays));
        ZkSyncConfigDTO badInterval = new ZkSyncConfigDTO();
        badInterval.setIntervalMin(0);
        assertThrows(IllegalArgumentException.class, () -> svc.saveConfig(badInterval));

        assertEquals("0", store.get(AttConfigService.KEY_ZK_ENABLED), "失败时不得修改启用状态");
        assertEquals("", store.get(AttConfigService.KEY_ZK_PASSWORD), "失败时不得写入密码");
    }

    @Test
    @DisplayName("启用成功：有密码后允许开启；关闭状态手动同步被拒")
    void enableThenManualGate() {
        Map<String, String> store = baseConfig();
        CredentialCipher cipher = CredentialCipher.forSecret("zk-svc-test-3");
        ZkAttendanceSyncService svc = serviceWith(store, cipher);

        ZkSyncConfigDTO dto = new ZkSyncConfigDTO();
        dto.setEnabled(true);
        dto.setUsername("JG0012_admin");
        dto.setPassword("P@ss");
        Map<String, Object> view = svc.saveConfig(dto);
        assertEquals(true, view.get("enabled"));
        assertEquals("1", store.get(AttConfigService.KEY_ZK_ENABLED));
        assertTrue(svc.isEnabled());

        // 关闭后手动同步必须拒绝（不发起任何外部请求）
        store.put(AttConfigService.KEY_ZK_ENABLED, "0");
        IllegalStateException ex = assertThrows(IllegalStateException.class, svc::runManualSync);
        assertTrue(ex.getMessage().contains("关闭"), ex.getMessage());
    }

    @Test
    @DisplayName("错误分类：中控服务端 .NET 异常归为服务端异常，真正登录失败仍归为账号密码")
    void safeCategoryServerFault() throws Exception {
        java.lang.reflect.Method method = ZkAttendanceSyncService.class
            .getDeclaredMethod("safeCategoryMessage", Throwable.class);
        method.setAccessible(true);

        String overflow = (String) method.invoke(null, new RuntimeException(
            "登录失败：HTTP 200，code=0，Arithmetic operation resulted in an overflow."));
        assertTrue(overflow.contains("服务端异常"), overflow);
        assertFalse(overflow.contains("请检查账号与密码"), "不应误导用户去改密码: " + overflow);

        String bounds = (String) method.invoke(null, new RuntimeException(
            "登录失败：HTTP 200，code=0，Index was outside the bounds of the array."));
        assertTrue(bounds.contains("服务端异常"), bounds);

        // 真正的凭据错误消息（不含服务端异常特征）仍保留账号密码提示
        String pwdWrong = (String) method.invoke(null, new RuntimeException("登录失败：HTTP 401，code=0，"));
        assertTrue(pwdWrong.contains("账号"), pwdWrong);
        assertFalse(pwdWrong.contains("服务端异常"), pwdWrong);
    }

    @Test
    @DisplayName("连接诊断：服务端异常/令牌失效/网络失败分别给出阶段与可执行建议")
    @SuppressWarnings("unchecked")
    void diagnoseCategories() throws Exception {
        java.lang.reflect.Method method = ZkAttendanceSyncService.class
            .getDeclaredMethod("diagnose", Throwable.class, boolean.class);
        method.setAccessible(true);

        Map<String, Object> server = (Map<String, Object>) method.invoke(null,
            new RuntimeException("登录失败：HTTP 200，code=0，Arithmetic operation resulted in an overflow."), false);
        assertEquals("server_fault", server.get("category"));
        assertEquals("账号登录", server.get("stage"));
        assertFalse(((java.util.List<String>) server.get("suggestions")).isEmpty());

        Map<String, Object> token = (Map<String, Object>) method.invoke(null,
            new RuntimeException("静态访问令牌已失效，请更新令牌或改回账号密码登录"), true);
        assertEquals("token_expired", token.get("category"));
        assertEquals("令牌鉴权", token.get("stage"));

        Map<String, Object> net = (Map<String, Object>) method.invoke(null,
            new RuntimeException("HTTP 请求失败（GET http://x）：Connection refused"), false);
        assertEquals("network", net.get("category"));

        Map<String, Object> cred = (Map<String, Object>) method.invoke(null,
            new RuntimeException("已保存的密码无法解密（加密密钥已变更或丢失）"), false);
        assertEquals("credential", cred.get("category"));
    }

    @Test
    @DisplayName("静态令牌：加密落库、不回显；authMode=token；CLEAR 清除后回到 password 模式")
    void tokenSaveAndClear() {
        Map<String, String> store = baseConfig();
        CredentialCipher cipher = CredentialCipher.forSecret("zk-token-test");
        ZkAttendanceSyncService svc = serviceWith(store, cipher);

        ZkSyncConfigDTO dto = new ZkSyncConfigDTO();
        dto.setEnabled(true);
        dto.setUsername("JG0012_admin");
        dto.setPassword("Pwd@123");
        dto.setToken("Bearer abc.def.ghi");
        Map<String, Object> view = svc.saveConfig(dto);

        String tokenEnc = store.get(AttConfigService.KEY_ZK_TOKEN);
        assertNotNull(tokenEnc);
        assertTrue(tokenEnc.startsWith(CredentialCipher.PREFIX), tokenEnc);
        assertEquals("abc.def.ghi", cipher.decrypt(tokenEnc), "Bearer 前缀应被去除后加密");
        assertEquals(true, view.get("tokenSet"));
        assertEquals("token", view.get("authMode"));
        String viewText = String.valueOf(view);
        assertFalse(viewText.contains("abc.def.ghi"), "视图不得回显令牌明文");
        assertFalse(viewText.contains("enc:v1:"), "视图不得回显密文");

        // CLEAR 清除令牌，回到密码模式
        ZkSyncConfigDTO clear = new ZkSyncConfigDTO();
        clear.setToken("__CLEAR__"); // 前端 CLEAR/NEW 关键字会被转换为此内部标记
        Map<String, Object> view2 = svc.saveConfig(clear);
        assertEquals("", store.get(AttConfigService.KEY_ZK_TOKEN));
        assertEquals(false, view2.get("tokenSet"));
        assertEquals("password", view2.get("authMode"));
        assertEquals("Pwd@123", cipher.decrypt(store.get(AttConfigService.KEY_ZK_PASSWORD)));
    }

    @Test
    @DisplayName("凭据解密失败：密文用另一密钥加密时明确要求重新填写，不得静默用空密码")
    void decryptFailureReportedClearly() {
        Map<String, String> store = baseConfig();
        // 保存时用密钥 A
        CredentialCipher cipherA = CredentialCipher.forSecret("key-A-for-save");
        ZkAttendanceSyncService svcA = serviceWith(store, cipherA);
        ZkSyncConfigDTO dto = new ZkSyncConfigDTO();
        dto.setUsername("JG0012_admin");
        dto.setPassword("RealPass@123");
        svcA.saveConfig(dto);

        // 读取时用密钥 B（模拟密钥丢失/变更）
        CredentialCipher cipherB = CredentialCipher.forSecret("key-B-lost");
        ZkAttendanceSyncService svcB = serviceWith(store, cipherB);
        com.att.dto.ZkSyncTestDTO test = new com.att.dto.ZkSyncTestDTO();
        // 不现场填密码 → 回退已保存密文 → 解密失败
        RuntimeException ex = assertThrows(RuntimeException.class, () -> svcB.testConnection(test));
        assertTrue(ex.getMessage().contains("无法解密"), ex.getMessage());
        assertTrue(ex.getMessage().contains("重新填写"), ex.getMessage());
    }

    @Test
    @DisplayName("错误分类：凭据解密失败与令牌失效直接透传明确提示，不被误归为账号密码")
    void safeCategoryCredentialBroken() throws Exception {
        java.lang.reflect.Method method = ZkAttendanceSyncService.class
            .getDeclaredMethod("safeCategoryMessage", Throwable.class);
        method.setAccessible(true);

        String broken = (String) method.invoke(null, new RuntimeException(
            "已保存的密码无法解密（加密密钥已变更或丢失），请在系统设置重新填写密码并保存"));
        assertTrue(broken.contains("无法解密"), broken);
        assertFalse(broken.contains("请检查账号与密码"), broken);

        String tokenExpired = (String) method.invoke(null, new RuntimeException("静态访问令牌已失效，请更新令牌"));
        assertTrue(tokenExpired.contains("令牌已失效"), tokenExpired);
        assertFalse(tokenExpired.contains("请检查账号与密码"), tokenExpired);
    }
}

package com.att.controller;

import com.att.common.Result;
import com.att.service.AttConfigService;
import com.att.service.AttDeviceService;
import com.att.service.DevicePullDispatcher;
import com.att.service.HikvisionIsapiService;
import com.att.service.OpLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 设备管理：抓取总开关与自动同步开关的读写与语义 */
class AttDevicePullConfigTest {

    private AttConfigService cfg;
    private OpLogService opLog;
    private AttDeviceController controller;

    @BeforeEach
    void setUp() {
        cfg = mock(AttConfigService.class);
        opLog = mock(OpLogService.class);
        controller = new AttDeviceController(mock(AttDeviceService.class), opLog,
            mock(DevicePullDispatcher.class), mock(HikvisionIsapiService.class), cfg);
    }

    private static Map<String, String> cfgMap(Object auto) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(AttConfigService.KEY_PULL_ENABLED, "1");
        m.put(AttConfigService.KEY_PULL_MODE, "INTERVAL");
        if (auto != null) m.put(AttConfigService.KEY_PULL_AUTO_ENABLED, String.valueOf(auto));
        return m;
    }

    @Test
    @DisplayName("自动同步开关缺省时按开启处理，存量库行为不变")
    void autoEnabledDefaultOn() {
        when(cfg.snapshot()).thenReturn(cfgMap(null));
        Result<?> r = controller.getPullConfig();
        assertEquals(200, r.getCode());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getData();
        assertEquals(Boolean.TRUE, data.get("autoEnabled"));
    }

    @Test
    @DisplayName("自动同步开关关闭时读取为 false，且不计算下次运行时间")
    void autoEnabledOff() {
        Map<String, String> m = cfgMap(0);
        m.put(AttConfigService.KEY_PULL_MODE, "FIXED");
        m.put(AttConfigService.KEY_PULL_TIMES, "08:30");
        when(cfg.snapshot()).thenReturn(m);
        Result<?> r = controller.getPullConfig();
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getData();
        assertEquals(Boolean.FALSE, data.get("autoEnabled"));
        assertNull(data.get("nextRun"), "自动同步关闭时不应显示下次运行时间");
    }

    @Test
    @DisplayName("保存配置：显式关闭写入0，缺省写入1并落到同一批配置")
    void saveAutoEnabled() {
        Map<String, Object> body = new HashMap<>();
        body.put("enabled", "1");
        body.put("autoEnabled", false);
        body.put("mode", "INTERVAL");
        assertEquals(200, controller.savePullConfig(body, null).getCode());
        verify(cfg).putAll(argThat(values ->
            "0".equals(values.get(AttConfigService.KEY_PULL_AUTO_ENABLED))
                && "1".equals(values.get(AttConfigService.KEY_PULL_ENABLED))));
        verify(opLog).log(isNull(), eq("DEVICE_PULL_CONFIG"), eq("抓取策略"), contains("自动同步:false"));

        Map<String, Object> body2 = new HashMap<>();
        body2.put("enabled", "1");
        body2.put("mode", "INTERVAL");
        assertEquals(200, controller.savePullConfig(body2, null).getCode());
        verify(cfg).putAll(argThat(values ->
            "1".equals(values.get(AttConfigService.KEY_PULL_AUTO_ENABLED))));
    }

    @Test
    @DisplayName("语义：总开关关闭时手动拉取被拒绝，自动同步关闭不影响手动拉取")
    void manualPullGate() {
        when(cfg.getBool(eq(AttConfigService.KEY_PULL_ENABLED), anyBoolean())).thenReturn(false);
        Result<?> off = controller.pullAll(null);
        assertEquals(409, off.getCode(), "总开关关闭时手动拉取应被拒绝");

        when(cfg.getBool(eq(AttConfigService.KEY_PULL_ENABLED), anyBoolean())).thenReturn(true);
        when(cfg.snapshot()).thenReturn(cfgMap(0));
        Result<?> on = controller.pullAll(null);
        assertNotEquals(409, on.getCode(), "总开关开启、自动同步关闭时手动拉取应可用");
    }
}

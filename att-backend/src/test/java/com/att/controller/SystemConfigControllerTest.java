package com.att.controller;

import com.att.common.Result;
import com.att.service.AttConfigService;
import com.att.service.OpLogService;
import com.att.service.TaskRunService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/** 系统设置：审计日志保留天数配置校验、后台任务健康接口与自定义 LOGO 校验 */
class SystemConfigControllerTest {

    /** 1x1 透明 PNG，魔数合法 */
    private static final String PNG_1PX =
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    private AttConfigService cfg;
    private OpLogService opLog;
    private TaskRunService taskRun;
    private SystemConfigController controller;

    @BeforeEach
    void setUp() {
        cfg = mock(AttConfigService.class);
        opLog = mock(OpLogService.class);
        taskRun = mock(TaskRunService.class);
        controller = new SystemConfigController(cfg, opLog, taskRun);
    }

    private static Map<String, Object> body(Object days) {
        Map<String, Object> m = new HashMap<>();
        if (days != null) m.put("oplogRetentionDays", days);
        return m;
    }

    @Test
    @DisplayName("保留天数校验：缺失/非数字/越界返回 400；合法值落库并写审计")
    void retentionValidation() {
        assertEquals(400, controller.saveRetention(body(null), null).getCode());
        assertEquals(400, controller.saveRetention(body("abc"), null).getCode());
        assertEquals(400, controller.saveRetention(body(-1), null).getCode());
        assertEquals(400, controller.saveRetention(body(5000), null).getCode());
        verify(cfg, never()).put(anyString(), anyString());

        assertEquals(200, controller.saveRetention(body(365), null).getCode());
        verify(cfg).put(AttConfigService.KEY_OPLOG_RETENTION_DAYS, "365");
        verify(opLog).log(isNull(), eq("OPLOG_RETENTION_CONFIG"), eq("审计日志保留策略"), contains("365 天"));

        // 0 = 不清理也是合法值
        assertEquals(200, controller.saveRetention(body(0), null).getCode());
        verify(cfg).put(AttConfigService.KEY_OPLOG_RETENTION_DAYS, "0");
    }

    @Test
    @DisplayName("读取保留天数：默认 730，最大值 3650")
    void getRetention() {
        when(cfg.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, 730)).thenReturn(730);
        Result<Map<String, Object>> r = controller.getRetention();
        assertEquals(200, r.getCode());
        assertEquals(730, r.getData().get("oplogRetentionDays"));
        assertEquals(3650, r.getData().get("oplogRetentionMax"));
    }

    @Test
    @DisplayName("任务健康接口直接透传台账快照")
    void taskHealth() {
        Map<String, Object> h = new HashMap<>();
        h.put("serverTime", "2026-12-17 08:00:00");
        h.put("tasks", List.of(Map.of("code", "DAILY_SUMMARY", "name", "日终汇总")));
        when(taskRun.health()).thenReturn(h);
        Result<Map<String, Object>> r = controller.taskHealth();
        assertEquals(200, r.getCode());
        assertEquals(1, ((List<?>) r.getData().get("tasks")).size());
    }

    @Test
    @DisplayName("自定义 LOGO 校验：拒绝 SVG/非法base64/魔数不符/超200KB，合法 PNG 落库且审计不记 base64")
    void logoValidation() {
        byte[] big = new byte[SystemConfigController.LOGO_MAX_BYTES + 1];
        byte[] magic = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        System.arraycopy(magic, 0, big, 0, magic.length);
        String bigLogo = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(big);

        Map<String, String> bad = new HashMap<>();
        bad.put("systemName", "考勤系统");
        bad.put("logo", "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=");
        assertEquals(400, controller.saveSystem(bad, null).getCode());
        bad.put("logo", "data:image/png;base64,@@@not-base64@@@");
        assertEquals(400, controller.saveSystem(bad, null).getCode());
        bad.put("logo", "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString("not an image".getBytes()));
        assertEquals(400, controller.saveSystem(bad, null).getCode());
        bad.put("logo", bigLogo);
        assertEquals(400, controller.saveSystem(bad, null).getCode());
        verify(cfg, never()).put(anyString(), anyString());

        bad.put("logo", PNG_1PX);
        assertEquals(200, controller.saveSystem(bad, null).getCode());
        verify(cfg).put(SystemConfigController.KEY_LOGO, PNG_1PX);
        verify(opLog).log(isNull(), eq("SYSTEM_CONFIG"), eq("修改系统设置"), argThat(d ->
            d != null && d.contains("LOGO:已设置") && !d.contains("base64")));
    }

    @Test
    @DisplayName("LOGO 读取/清除：公开与设置接口均返回，单键查询不触发全表 snapshot，审计不留 base64")
    void logoReadAndClear() {
        when(cfg.getOne(SystemConfigController.KEY_LOGO)).thenReturn(PNG_1PX);
        Result<Map<String, Object>> pub = controller.publicInfo();
        assertEquals(200, pub.getCode());
        assertEquals(PNG_1PX, pub.getData().get("logo"));
        assertEquals(PNG_1PX, controller.getSystem().getData().get("logo"));
        verify(cfg, never()).snapshot();

        Map<String, String> clear = new HashMap<>();
        clear.put("systemName", "考勤系统");
        clear.put("logo", "");
        assertEquals(200, controller.saveSystem(clear, null).getCode());
        verify(cfg).put(SystemConfigController.KEY_LOGO, "");
        verify(opLog).log(isNull(), eq("SYSTEM_CONFIG"), eq("修改系统设置"), contains("LOGO:已清除"));
    }

    @Test
    @DisplayName("老客户端只传 systemName 时不覆盖已保存的 LOGO")
    void saveSystemWithoutLogoKeepsExisting() {
        Map<String, String> body = new HashMap<>();
        body.put("systemName", "新名称");
        assertEquals(200, controller.saveSystem(body, null).getCode());
        verify(cfg, never()).put(eq(SystemConfigController.KEY_LOGO), anyString());
    }

    @Test
    @DisplayName("打卡时刻按需查看开关：GET 透出当前值、PUT 落库并记「旧值→新值」审计、非法取值 400")
    void punchTimeVisibleSwitch() {
        // 读：默认关闭
        when(cfg.punchTimeVisible()).thenReturn(false);
        assertEquals(Boolean.FALSE, controller.getSystem().getData().get("punchTimeVisible"));
        // 公开接口不暴露内部策略开关（无需登录的接口只给品牌信息）
        assertFalse(controller.publicInfo().getData().containsKey("punchTimeVisible"));

        // 写：关→开，落库 '1' 且审计带旧值→新值
        when(cfg.punchTimeVisible()).thenReturn(false);
        Map<String, String> on = new HashMap<>();
        on.put("systemName", "考勤系统");
        on.put("punchTimeVisible", "true");
        assertEquals(200, controller.saveSystem(on, null).getCode());
        verify(cfg).put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "1");
        verify(opLog).log(isNull(), eq("SYSTEM_CONFIG"), eq("修改系统设置"),
            argThat(d -> d != null && d.contains("打卡时刻按需查看:关→开")));

        // 写：开→关（兼容 0/1 写法）
        when(cfg.punchTimeVisible()).thenReturn(true);
        Map<String, String> off = new HashMap<>();
        off.put("systemName", "考勤系统");
        off.put("punchTimeVisible", "0");
        assertEquals(200, controller.saveSystem(off, null).getCode());
        verify(cfg).put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "0");
        verify(opLog).log(isNull(), eq("SYSTEM_CONFIG"), eq("修改系统设置"),
            argThat(d -> d != null && d.contains("打卡时刻按需查看:开→关")));

        // 非法取值直接 400，且不写任何配置
        Map<String, String> bad = new HashMap<>();
        bad.put("systemName", "考勤系统");
        bad.put("punchTimeVisible", "yes");
        assertEquals(400, controller.saveSystem(bad, null).getCode());
        verify(cfg, never()).put(eq(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE), eq("yes"));
    }

    @Test
    @DisplayName("未传 punchTimeVisible 时不改动开关（老客户端兼容）")
    void saveSystemWithoutSwitchKeepsExisting() {
        Map<String, String> body = new HashMap<>();
        body.put("systemName", "新名称");
        assertEquals(200, controller.saveSystem(body, null).getCode());
        verify(cfg, never()).put(eq(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE), anyString());
    }
}

package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttRecord;
import com.att.service.AttConfigService;
import com.att.service.AttRecordService;
import com.att.service.OpLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 打卡时刻「按需查看」权限矩阵与既有防御缺口封堵。
 * <p>
 * 口径（用户拍板）：
 * <ul>
 *   <li>批量接口（列表/按天/日汇总/导出）对非超管恒定不下发精确时刻；</li>
 *   <li>开关 {@code record.punch.time.visible} 默认关闭；开启后仅考勤管理员（MANAGER）可逐条按需查看；</li>
 *   <li>VIEWER 与 EMPLOYEE 恒定被拒（开关开了也不放行）；ADMIN 照旧全量可见且可单点查看；</li>
 *   <li>每次成功查看写操作审计 {@code RECORD_TIME_VIEW}，detail 不写时刻本身。</li>
 * </ul>
 */
class RecordPunchTimeViewTest {

    private static final LocalDateTime T = LocalDateTime.of(2026, 12, 7, 8, 30, 15);

    private AttRecordService recordService;
    private OpLogService opLog;
    private AttConfigService configService;
    private AttRecordController controller;

    @BeforeEach
    void setUp() {
        recordService = mock(AttRecordService.class);
        opLog = mock(OpLogService.class);
        configService = mock(AttConfigService.class);
        controller = new AttRecordController(recordService, opLog, configService, new ObjectMapper());
    }

    private static MockHttpServletRequest req(String role) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute("username", role == null ? "anon" : role.toLowerCase());
        if (role != null) r.setAttribute("role", role);
        return r;
    }

    private static AttRecord record(long id) {
        AttRecord r = new AttRecord();
        r.setId(id);
        r.setAttNumber("1001");
        r.setPersonName("张三");
        r.setPunchTime(T);
        r.setPunchType("MORNING_IN");
        r.setRawStatus("0");
        r.setMachineNo("M-01");
        r.setSource("DEVICE");
        r.setCompareMethod("FACE");
        r.setImportBatch("IMP-1");
        return r;
    }

    // ===================== 单点按需查看（开关 × 角色 矩阵） =====================

    @Test
    @DisplayName("开关关闭：MANAGER 单点查看被拒 403，且不查记录、不写审计")
    void managerRejectedWhenSwitchOff() {
        when(configService.punchTimeVisible()).thenReturn(false);

        Result<Map<String, Object>> r = controller.punchTime(9L, req("MANAGER"));

        assertEquals(403, r.getCode(), "开关关闭时 MANAGER 必须被拒");
        assertNull(r.getData());
        verify(recordService, never()).getById(any());
        verify(opLog, never()).log(any(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("开关开启：MANAGER 单点查看成功，只回时刻与最小定位字段，并写审计")
    void managerAllowedWhenSwitchOn() {
        when(configService.punchTimeVisible()).thenReturn(true);
        when(recordService.getById(9L)).thenReturn(record(9L));

        MockHttpServletRequest request = req("MANAGER");
        Result<Map<String, Object>> r = controller.punchTime(9L, request);

        assertEquals(200, r.getCode());
        Map<String, Object> data = r.getData();
        assertNotNull(data);
        assertEquals(9L, data.get("id"));
        assertEquals("2026-12-07", data.get("day"));
        assertEquals("MORNING_IN", data.get("punchType"));
        assertEquals(T, data.get("punchTime"));
        // 最小必要：不得带出设备原始状态/机器号/来源/比对方式/导入批次等内部字段
        for (String forbidden : List.of("rawStatus", "machineNo", "source", "compareMethod", "importBatch")) {
            assertTrue(!data.containsKey(forbidden), "单点接口不得下发 " + forbidden);
        }
        // 审计留痕：动作码 + detail 不写时刻本身（审计可见面比记录页更大）
        verify(opLog).log(eq(request), eq(AttRecordController.ACTION_TIME_VIEW), eq("1001"),
            org.mockito.ArgumentMatchers.argThat(d -> d != null && d.contains("记录ID:9")
                && d.contains("2026-12-07") && !d.contains("08:30")));
    }

    @Test
    @DisplayName("VIEWER / EMPLOYEE 恒定被拒 403：即使开关开启也不放行；未登录角色（null）同样拒绝")
    void viewerAndEmployeeAlwaysRejected() {
        when(configService.punchTimeVisible()).thenReturn(true, true);

        for (String role : new String[]{"VIEWER", "EMPLOYEE", null}) {
            Result<Map<String, Object>> r = controller.punchTime(9L, req(role));
            assertEquals(403, r.getCode(), "角色 " + role + " 必须被拒");
        }
        verify(recordService, never()).getById(any());
        verify(opLog, never()).log(any(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("ADMIN 不受开关限制（超管照旧全量可见）")
    void adminAlwaysAllowed() {
        when(configService.punchTimeVisible()).thenReturn(false);
        when(recordService.getById(9L)).thenReturn(record(9L));

        Result<Map<String, Object>> r = controller.punchTime(9L, req("ADMIN"));

        assertEquals(200, r.getCode());
        assertEquals(T, r.getData().get("punchTime"));
    }

    @Test
    @DisplayName("记录不存在/已删除返回 404；缺少或非法 id 返回 400，均不写审计")
    void notFoundAndBadRequest() {
        when(configService.punchTimeVisible()).thenReturn(true);
        when(recordService.getById(404L)).thenReturn(null);

        assertEquals(404, controller.punchTime(404L, req("MANAGER")).getCode());

        AttRecord noTime = record(7L);
        noTime.setPunchTime(null);
        when(recordService.getById(7L)).thenReturn(noTime);
        assertEquals(404, controller.punchTime(7L, req("MANAGER")).getCode(), "无时刻的记录按不存在处理");

        assertEquals(400, controller.punchTime(null, req("ADMIN")).getCode());
        assertEquals(400, controller.punchTime(0L, req("ADMIN")).getCode());
        verify(opLog, never()).log(any(), anyString(), anyString(), anyString());
    }

    // ===================== 既有防御缺口封堵 =====================

    @Test
    @DisplayName("/api/record/byDate：非超管 punchTime 置 null（来源字段仍可见），超管不变")
    void byDateMasksPunchTimeForNonAdmin() {
        List<AttRecord> forManager = new ArrayList<>(List.of(record(1L)));
        List<AttRecord> forAdmin = new ArrayList<>(List.of(record(2L)));
        when(recordService.listByDate("2026-12-07")).thenReturn(forManager, forAdmin);

        Result<List<AttRecord>> mgr = controller.byDate("2026-12-07", req("MANAGER"));
        assertEquals(200, mgr.getCode());
        assertEquals(1, mgr.getData().size());
        assertNull(mgr.getData().get(0).getPunchTime(), "非超管 byDate 不得下发精确打卡时刻");
        assertNull(mgr.getData().get(0).getRawStatus());
        assertNull(mgr.getData().get(0).getImportBatch());
        assertEquals("DEVICE", mgr.getData().get(0).getSource(), "来源字段对所有人可见（视同出勤需可辨识）");

        Result<List<AttRecord>> admin = controller.byDate("2026-12-07", req("ADMIN"));
        assertEquals(T, admin.getData().get(0).getPunchTime(), "超管照旧全量可见");
        assertEquals("0", admin.getData().get(0).getRawStatus());
    }
}

package com.att.service;

import com.att.dto.ImportReconcileDTO;
import com.att.entity.AttRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导入后自动对账单元测试（{@link AttImportReconciler} 纯函数，无 DB / 无 Mock）。
 * <p>
 * 锁口径：60 秒容差与 1:1 匹配、"文件有卡设备没有"只在有设备数据的日期判定、
 * 窗口外设备记录忽略、明细封顶 50 条但计数保持全量、无设备数据/无文件行的状态。
 */
class AttImportReconcilerTest {

    private static LocalDateTime t(int h, int m, int s) {
        return LocalDateTime.of(2026, 12, 7, h, m, s);
    }

    private static LocalDateTime tday(int day, int h, int m, int s) {
        return LocalDateTime.of(2026, 12, day, h, m, s);
    }

    private static Map<String, Object> file(String att, String name, LocalDateTime time, String machine) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attNumber", att);
        m.put("personName", name);
        m.put("punchTime", time);
        m.put("department", "办公室");
        m.put("machineNo", machine);
        return m;
    }

    private static AttRecord device(String att, String name, LocalDateTime time, String machine) {
        AttRecord r = new AttRecord();
        r.setAttNumber(att);
        r.setPersonName(name);
        r.setPunchTime(time);
        r.setMachineNo(machine);
        r.setDepartment("办公室");
        r.setSource("DEVICE");
        return r;
    }

    @Test
    @DisplayName("精确匹配 + 60 秒容差内匹配；相差 61 秒两侧各记一条差异")
    void exactAndToleranceMatching() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", t(8, 0, 0), "1"),
                file("1001", "张三", t(8, 10, 0), "1"),
                file("1001", "张三", t(9, 0, 0), "1")),
            List.of(device("1001", "张三", t(8, 0, 0), "1"),
                device("1001", "张三", t(8, 10, 40), "1"),
                device("1001", "张三", t(9, 1, 1), "1")));

        assertEquals("COMPARED", rc.getStatus());
        assertEquals("2026-12-07", rc.getStartDate());
        assertEquals("2026-12-07", rc.getEndDate());
        assertEquals(3, rc.getFileRows());
        assertEquals(3, rc.getDeviceRows());
        assertEquals(2, rc.getMatchedRows());
        assertEquals(1, rc.getDeviceOnlyCount());
        assertEquals(1, rc.getFileOnlyCount());
        assertEquals(1, rc.getDeviceActiveDays());
        assertEquals(0, rc.getFileUncoveredDays());
        // 差异条目带全展示字段
        Map<String, Object> d = rc.getDeviceOnly().get(0);
        assertEquals("1001", d.get("attNumber"));
        assertEquals("张三", d.get("personName"));
        assertEquals("2026-12-07 09:01:01", d.get("punchTime"));
        assertEquals("1", d.get("machineNo"));
        assertEquals("办公室", d.get("department"));
        Map<String, Object> f = rc.getFileOnly().get(0);
        assertEquals("2026-12-07 09:00:00", f.get("punchTime"));
        assertEquals("1", f.get("machineNo"));
    }

    @Test
    @DisplayName("1:1 匹配：文件一笔不能对上设备两笔，多出的设备记录算差异")
    void matchIsOneToOne() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", t(8, 0, 10), "1")),
            List.of(device("1001", "张三", t(8, 0, 0), "1"),
                device("1001", "张三", t(8, 0, 40), "1")));
        assertEquals(1, rc.getMatchedRows());
        assertEquals(1, rc.getDeviceOnlyCount());
        assertEquals(0, rc.getFileOnlyCount());
        assertEquals("2026-12-07 08:00:40", rc.getDeviceOnly().get(0).get("punchTime"));
    }

    @Test
    @DisplayName("不同人同一时间不能算匹配：各自落入两侧差异")
    void differentPersonNeverMatches() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", t(8, 0, 0), "1")),
            List.of(device("2002", "李四", t(8, 0, 0), "2")));
        assertEquals(0, rc.getMatchedRows());
        assertEquals(1, rc.getDeviceOnlyCount());
        assertEquals("2002", rc.getDeviceOnly().get(0).get("attNumber"));
        // 当天有设备数据（李四那一笔），所以张三的文件行判为"文件有、设备没有"
        assertEquals(1, rc.getFileOnlyCount());
        assertEquals("1001", rc.getFileOnly().get(0).get("attNumber"));
    }

    @Test
    @DisplayName("文件有卡设备没有：只在当天有设备原始记录时判差异，否则只计未覆盖天数")
    void fileOnlyJudgedOnlyOnDeviceActiveDays() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", tday(7, 8, 0, 0), "1"),
                file("1001", "张三", tday(8, 8, 0, 0), "1"),
                file("1001", "张三", tday(8, 17, 0, 0), "1")),
            List.of(device("1001", "张三", tday(7, 8, 0, 0), "1")));
        assertEquals("COMPARED", rc.getStatus());
        assertEquals(1, rc.getMatchedRows());
        assertEquals(0, rc.getDeviceOnlyCount());
        // 12-08 全天没有设备原始记录 → 两笔不判差异
        assertEquals(0, rc.getFileOnlyCount());
        assertEquals(1, rc.getDeviceActiveDays()); // 12-07 有数据
        assertEquals(1, rc.getFileUncoveredDays());
    }

    @Test
    @DisplayName("窗口内但文件未覆盖的日期，设备记录仍报「设备有卡、文件没有」；窗口外设备记录忽略")
    void windowBoundsAndDeviceGaps() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", tday(7, 8, 0, 0), "1"),
                file("1001", "张三", tday(9, 17, 0, 0), "1")),
            List.of(device("1001", "张三", tday(6, 8, 0, 0), "1"),   // 窗口外
                device("1001", "张三", tday(7, 8, 0, 0), "1"),      // 匹配
                device("1001", "李四", tday(8, 8, 0, 0), "2")));     // 窗口内 12-08
        assertEquals("2026-12-07", rc.getStartDate());
        assertEquals("2026-12-09", rc.getEndDate());
        // 窗口外那笔不计入 deviceRows
        assertEquals(2, rc.getDeviceRows());
        assertEquals(1, rc.getMatchedRows());
        // 12-08 的李四设备记录在窗口内且文件没有 → deviceOnly；12-09 文件行当天无设备数据不判差异
        assertEquals(1, rc.getDeviceOnlyCount());
        assertEquals("2026-12-08 08:00:00", rc.getDeviceOnly().get(0).get("punchTime"));
        assertEquals(0, rc.getFileOnlyCount());
        assertEquals(2, rc.getDeviceActiveDays()); // 12-07 与 12-08
        assertEquals(1, rc.getFileUncoveredDays()); // 12-09
    }

    @Test
    @DisplayName("范围内无设备原始记录：状态 NO_DEVICE_DATA，不计差异，未覆盖天数=文件日期数")
    void noDeviceDataStatus() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", tday(7, 8, 0, 0), "1"),
                file("1001", "张三", tday(8, 8, 0, 0), "1")),
            Collections.emptyList());
        assertEquals("NO_DEVICE_DATA", rc.getStatus());
        assertEquals(2, rc.getFileRows());
        assertEquals(0, rc.getDeviceRows());
        assertEquals(0, rc.getMatchedRows());
        assertEquals(0, rc.getDeviceOnlyCount());
        assertEquals(0, rc.getFileOnlyCount());
        assertEquals(2, rc.getFileUncoveredDays());
        assertTrue(rc.getDeviceOnly().isEmpty());
        assertTrue(rc.getFileOnly().isEmpty());
        assertEquals("2026-12-07", rc.getStartDate());
        assertEquals("2026-12-08", rc.getEndDate());
    }

    @Test
    @DisplayName("空文件/null 入参安全：状态 NO_FILE_ROWS")
    void noFileRowsStatus() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(Collections.emptyList(), null);
        assertEquals("NO_FILE_ROWS", rc.getStatus());
        assertEquals(0, rc.getFileRows());
        assertEquals(0, rc.getDeviceRows());
        assertNull(rc.getStartDate());
        assertNotNull(rc.getDeviceOnly());
        assertTrue(rc.getDeviceOnly().isEmpty());

        ImportReconcileDTO rc2 = AttImportReconciler.reconcile(null, List.of(device("1001", "张三", t(8, 0, 0), "1")));
        assertEquals("NO_FILE_ROWS", rc2.getStatus());
        assertEquals(1, rc2.getDeviceRows());
    }

    @Test
    @DisplayName("明细最多 50 条、计数保持全量，且按时间排序")
    void capsDetailListsAt50() {
        List<Map<String, Object>> files = new ArrayList<>();
        List<AttRecord> devices = new ArrayList<>();
        // 1 笔匹配
        files.add(file("1001", "张三", t(8, 0, 0), "1"));
        devices.add(device("1001", "张三", t(8, 0, 0), "1"));
        // 60 笔文件有设备没有（09:00 起）；60 笔设备有文件没有（11:00 起，间隔 > 60 秒）
        for (int i = 0; i < 60; i++) {
            files.add(file("1001", "张三", LocalDateTime.of(2026, 12, 7, 9, 0, 0).plusSeconds(i * 60L), "1"));
            devices.add(device("1001", "张三", LocalDateTime.of(2026, 12, 7, 11, 0, 0).plusSeconds(i * 60L), "1"));
        }
        ImportReconcileDTO rc = AttImportReconciler.reconcile(files, devices);
        assertEquals(1, rc.getMatchedRows());
        assertEquals(60, rc.getDeviceOnlyCount());
        assertEquals(60, rc.getFileOnlyCount());
        assertEquals(50, rc.getDeviceOnly().size());
        assertEquals(50, rc.getFileOnly().size());
        // 排序：首条是 11:00:00（设备）与 09:00:00（文件）
        assertEquals("2026-12-07 11:00:00", rc.getDeviceOnly().get(0).get("punchTime"));
        assertEquals("2026-12-07 09:00:00", rc.getFileOnly().get(0).get("punchTime"));
    }

    @Test
    @DisplayName("文件日期范围外无窗口概念：纯空设备也不报缺失明细")
    void emptyDeviceWithFileReturnsNoDeviceDataEvenNull() {
        ImportReconcileDTO rc = AttImportReconciler.reconcile(
            List.of(file("1001", "张三", t(8, 0, 0), "1")), null);
        assertEquals("NO_DEVICE_DATA", rc.getStatus());
        assertEquals(1, rc.getFileUncoveredDays());
        assertEquals(0, rc.getDeviceRows());
        assertTrue(rc.getDeviceOnly().isEmpty());
        assertTrue(rc.getFileOnly().isEmpty());
    }
}

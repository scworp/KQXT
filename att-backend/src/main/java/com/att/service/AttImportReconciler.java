package com.att.service;

import com.att.dto.ImportReconcileDTO;
import com.att.entity.AttRecord;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 导入后自动对账（纯函数，无 IO、无 Spring 依赖）。
 * <p>
 * 输入：本次文件的「有效打卡行」（已解析时间、已归属到档案考勤号，含因重复而跳过的行）
 * 与库内设备推送的原始记录（source=DEVICE）。
 * 输出差异清单：设备有卡但文件没有 / 文件有卡设备没有。
 * <p>
 * 口径说明：
 * <ul>
 *   <li>匹配按考勤号分组，组内按时间排序做 1:1 双指针匹配，时间差 ≤ 60 秒视为同一笔
 *       （导出只保留到分钟、设备推送带秒时不会互相报成两条差异）；</li>
 *   <li>「文件有卡、设备没有」只统计「当天有设备原始记录」的日期——
 *       若某天设备完全没有推送（未启用推送/断网/未接入），那是覆盖缺失而非单笔差异，
 *       不把当天所有文件行都报成"设备没有"，避免误导；这类日期数单独回传；</li>
 *   <li>不做任何写操作，不影响导入结果与考勤判定。</li>
 * </ul>
 */
public final class AttImportReconciler {

    /** 同一人两笔记录时间相差在该秒数内视为同一笔（容忍导出截断到分钟） */
    public static final int MATCH_TOLERANCE_SECONDS = 60;

    /** 明细列表最多返回条数（计数仍为全量） */
    public static final int MAX_ITEMS = 50;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AttImportReconciler() {
    }

    /**
     * @param fileRows   本次文件有效打卡：Map 键 attNumber / personName / punchTime(LocalDateTime) / department / machineNo
     * @param deviceRows 设备原始记录（att_record 中 source=DEVICE；调用方已按窗口过滤，本方法仍会再过滤一次）
     */
    public static ImportReconcileDTO reconcile(List<Map<String, Object>> fileRows, List<AttRecord> deviceRows) {
        ImportReconcileDTO out = new ImportReconcileDTO();
        List<Map<String, Object>> files = fileRows == null ? Collections.emptyList() : fileRows;
        List<AttRecord> devices = deviceRows == null ? Collections.emptyList() : deviceRows;

        if (files.isEmpty()) {
            out.setStatus("NO_FILE_ROWS");
            out.setDeviceRows(devices.size());
            return out;
        }

        // 对账窗口 = 文件有效行的最早~最晚日期
        LocalDate minDate = null, maxDate = null;
        Set<LocalDate> fileDates = new TreeSet<>();
        for (Map<String, Object> f : files) {
            Object t = f.get("punchTime");
            if (!(t instanceof LocalDateTime ft)) continue;
            LocalDate d = ft.toLocalDate();
            fileDates.add(d);
            if (minDate == null || d.isBefore(minDate)) minDate = d;
            if (maxDate == null || d.isAfter(maxDate)) maxDate = d;
        }
        if (minDate == null) {
            out.setStatus("NO_FILE_ROWS");
            out.setDeviceRows(devices.size());
            return out;
        }
        out.setStartDate(minDate.toString());
        out.setEndDate(maxDate.toString());
        out.setFileRows(files.size());

        // 只保留窗口内的设备记录（正常调用方已按窗口查询，这里兜底）
        List<AttRecord> inWindow = new ArrayList<>();
        for (AttRecord d : devices) {
            LocalDateTime t = d.getPunchTime();
            if (t == null) continue;
            LocalDate day = t.toLocalDate();
            if (day.isBefore(minDate) || day.isAfter(maxDate)) continue;
            inWindow.add(d);
        }
        out.setDeviceRows(inWindow.size());

        if (inWindow.isEmpty()) {
            out.setStatus("NO_DEVICE_DATA");
            out.setFileUncoveredDays(fileDates.size());
            return out;
        }
        out.setStatus("COMPARED");

        // 有设备原始记录的日期（只在文件窗口内，避免窗口外的设备日期干扰）
        Set<LocalDate> deviceDates = new TreeSet<>();
        for (AttRecord d : inWindow) deviceDates.add(d.getPunchTime().toLocalDate());
        out.setDeviceActiveDays(deviceDates.size());
        int uncovered = 0;
        for (LocalDate d : fileDates) {
            if (!deviceDates.contains(d)) uncovered++;
        }
        out.setFileUncoveredDays(uncovered);

        // 按考勤号分组
        Map<String, List<Map<String, Object>>> fByAtt = new TreeMap<>();
        for (Map<String, Object> f : files) {
            if (!(f.get("punchTime") instanceof LocalDateTime)) continue;
            fByAtt.computeIfAbsent(String.valueOf(f.get("attNumber")), k -> new ArrayList<>()).add(f);
        }
        Map<String, List<AttRecord>> dByAtt = new TreeMap<>();
        for (AttRecord d : inWindow) {
            dByAtt.computeIfAbsent(String.valueOf(d.getAttNumber()), k -> new ArrayList<>()).add(d);
        }
        Set<String> atts = new TreeSet<>(fByAtt.keySet());
        atts.addAll(dByAtt.keySet());

        List<Map<String, Object>> deviceOnly = new ArrayList<>();
        List<Map<String, Object>> fileOnly = new ArrayList<>();
        int matched = 0;
        for (String att : atts) {
            List<Map<String, Object>> fs = fByAtt.getOrDefault(att, Collections.emptyList());
            List<AttRecord> ds = dByAtt.getOrDefault(att, Collections.emptyList());
            fs.sort(Comparator.comparing(m -> (LocalDateTime) m.get("punchTime")));
            ds.sort(Comparator.comparing(AttRecord::getPunchTime));

            // 1:1 双指针：相差 ≤ 容差即配成同一笔，剩余未配上的分别落两侧清单
            boolean[] fHit = new boolean[fs.size()];
            boolean[] dHit = new boolean[ds.size()];
            int i = 0, j = 0;
            while (i < fs.size() && j < ds.size()) {
                LocalDateTime ft = (LocalDateTime) fs.get(i).get("punchTime");
                LocalDateTime dt = ds.get(j).getPunchTime();
                long gap = Math.abs(Duration.between(ft, dt).getSeconds());
                if (gap <= MATCH_TOLERANCE_SECONDS) {
                    matched++;
                    fHit[i] = true;
                    dHit[j] = true;
                    i++;
                    j++;
                } else if (ft.isBefore(dt)) {
                    i++; // ft 比当前 dt 早超过容差，后面的 dt 只会更晚，ft 不可能再配上
                } else {
                    j++;
                }
            }
            for (int k = 0; k < fs.size(); k++) {
                if (fHit[k]) continue;
                Map<String, Object> f = fs.get(k);
                LocalDate day = ((LocalDateTime) f.get("punchTime")).toLocalDate();
                // 当天没有设备原始记录 → 不判「文件有、设备没有」，只计入 fileUncoveredDays
                if (deviceDates.contains(day)) fileOnly.add(fileOnlyItem(f));
            }
            for (int k = 0; k < ds.size(); k++) {
                if (!dHit[k]) deviceOnly.add(deviceItem(ds.get(k)));
            }
        }

        Comparator<Map<String, Object>> byTimeThenAtt = Comparator
            .comparing((Map<String, Object> m) -> String.valueOf(m.get("punchTime")))
            .thenComparing(m -> String.valueOf(m.get("attNumber")));
        deviceOnly.sort(byTimeThenAtt);
        fileOnly.sort(byTimeThenAtt);

        out.setMatchedRows(matched);
        out.setDeviceOnlyCount(deviceOnly.size());
        out.setFileOnlyCount(fileOnly.size());
        out.setDeviceOnly(new ArrayList<>(deviceOnly.subList(0, Math.min(MAX_ITEMS, deviceOnly.size()))));
        out.setFileOnly(new ArrayList<>(fileOnly.subList(0, Math.min(MAX_ITEMS, fileOnly.size()))));
        return out;
    }

    private static Map<String, Object> deviceItem(AttRecord r) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("attNumber", r.getAttNumber());
        m.put("personName", r.getPersonName());
        m.put("punchTime", r.getPunchTime() == null ? null : r.getPunchTime().format(TS));
        m.put("machineNo", r.getMachineNo());
        m.put("department", r.getDepartment());
        return m;
    }

    private static Map<String, Object> fileOnlyItem(Map<String, Object> f) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("attNumber", f.get("attNumber"));
        m.put("personName", f.get("personName"));
        LocalDateTime t = (LocalDateTime) f.get("punchTime");
        m.put("punchTime", t == null ? null : t.format(TS));
        m.put("machineNo", f.get("machineNo"));
        m.put("department", f.get("department"));
        return m;
    }
}

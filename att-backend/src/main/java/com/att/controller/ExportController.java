package com.att.controller;

import com.alibaba.excel.EasyExcel;
import com.att.entity.AttRecord;
import com.att.service.AttRecordService;
import com.att.service.AttStatusService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

/**
 * 导出：日汇总/异常/打卡记录
 * 日汇总类导出为实时计算结果，状态列随规则动态生成（与页面一致），每个状态附带打卡时间。
 */
@RestController
@RequestMapping("/api/export")
public class ExportController {

    private final AttStatusService statusService;
    private final AttRecordService recordService;
    private final com.att.service.AttPersonService personService;
    private final com.att.mapper.AttUserMapper userMapper;

    public ExportController(AttStatusService statusService, AttRecordService recordService,
                            com.att.service.AttPersonService personService,
                            com.att.mapper.AttUserMapper userMapper) {
        this.statusService = statusService;
        this.recordService = recordService;
        this.personService = personService;
        this.userMapper = userMapper;
    }

    /**
     * 导出人员花名册：人事台账、报编制、年度审核与工作交接都要这份名单。
     * <p>
     * 与考勤类导出不同，这里<b>包含停用与离职人员</b>——台账看的是"曾经在册的全部人"，
     * 只导在职会让历史人员凭空消失。软删除人员不导出（那是明确误建后删掉的）。
     * 附带「登录账号」列，方便一眼看出谁还没开账号。
     */
    @GetMapping("/person")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public void exportPerson(@RequestParam(required = false) String department,
                             @RequestParam(required = false) Integer status,
                             HttpServletResponse response) throws IOException {
        List<com.att.entity.AttPerson> all = personService.listAll();
        if (department != null && !department.isBlank()) {
            all = all.stream().filter(p -> department.trim().equals(p.getDepartment())).toList();
        }
        if (status != null && (status == 0 || status == 1)) {
            all = all.stream().filter(p -> status.equals(p.getStatus())).toList();
        }
        // 最后一次打卡（白名单人员取最后一次自动生成时间，其他人排除 EXEMPT 取真实打卡），与人员列表同口径
        personService.fillLastPunchTime(all);
        // 账号绑定情况：一人一号，按考勤号反查
        Map<String, com.att.entity.AttUser> userByAtt = new HashMap<>();
        for (com.att.entity.AttUser u : userMapper.selectList(null)) {
            if (u.getAttNumber() != null && !u.getAttNumber().isBlank()) {
                userByAtt.put(u.getAttNumber(), u);
            }
        }

        List<List<String>> head = new ArrayList<>();
        for (String h : List.of("序号", "姓名", "考勤号", "部门", "在职状态", "入职日期",
            "离职日期", "登录账号", "账号状态", "免考勤", "免考勤开始", "免考勤结束", "免考勤说明",
            "最后一次打卡")) {
            head.add(List.of(h));
        }
        List<List<Object>> lines = new ArrayList<>();
        int idx = 1;
        for (com.att.entity.AttPerson p : all) {
            com.att.entity.AttUser u = userByAtt.get(p.getAttNumber());
            String state;
            if (Integer.valueOf(1).equals(p.getStatus())) {
                state = "在职";
            } else if (p.getLeaveDate() != null) {
                state = "离职";
            } else {
                state = "停用";
            }
            lines.add(Arrays.asList(
                String.valueOf(idx++),
                p.getName() == null ? "" : p.getName(),
                p.getAttNumber() == null ? "" : p.getAttNumber(),
                p.getDepartment() == null ? "" : p.getDepartment(),
                state,
                p.getHireDate() == null ? "" : p.getHireDate().toString(),
                p.getLeaveDate() == null ? "" : p.getLeaveDate().toString(),
                u == null ? "" : u.getUsername(),
                u == null ? "未开账号" : (Integer.valueOf(1).equals(u.getEnabled()) ? "启用" : "停用"),
                Integer.valueOf(1).equals(p.getAttendanceExempt()) ? "是" : "",
                Integer.valueOf(1).equals(p.getAttendanceExempt()) && p.getExemptStart() != null
                    ? p.getExemptStart().toString() : "",
                Integer.valueOf(1).equals(p.getAttendanceExempt()) && p.getExemptEnd() != null
                    ? p.getExemptEnd().toString() : (Integer.valueOf(1).equals(p.getAttendanceExempt()) ? "长期" : ""),
                Integer.valueOf(1).equals(p.getAttendanceExempt()) && p.getExemptReason() != null
                    ? p.getExemptReason() : "",
                lastPunchText(p)
            ));
        }

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename="
            + URLEncoder.encode("人员花名册_" + LocalDate.now() + ".xlsx", StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 EasyExcel.write(response.getOutputStream()).head(head).build()) {
            com.alibaba.excel.write.metadata.WriteSheet sh = EasyExcel.writerSheet(0, "人员花名册").build();
            writer.write(lines, sh);
        }
    }

    /** 花名册「最后一次打卡」单元格：在职且超 7 天未打卡附天数标注，一眼筛出疑似离职 */
    private static String lastPunchText(com.att.entity.AttPerson p) {
        boolean active = Integer.valueOf(1).equals(p.getStatus());
        if (p.getLastPunchTime() == null) return active ? "从未打卡" : "";
        String t = p.getLastPunchTime().toString().replace('T', ' ');
        if (t.length() >= 16) t = t.substring(0, 16);
        Integer days = p.getLastPunchIdleDays();
        if (active && days != null && days > 7) {
            return t + "（" + days + "天未打卡）";
        }
        return t;
    }

    /**
     * 导出日汇总（支持日期区间 + 部门/处置状态筛选，实时计算）
     * startDate/endDate 可只传其一；都不传时默认当天。
     */
    @GetMapping("/daily")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public void exportDaily(@RequestParam(required = false) String startDate,
                            @RequestParam(required = false) String endDate,
                            @RequestParam(required = false) String department,
                            @RequestParam(required = false) Integer handled,
                            @RequestParam(defaultValue = "NONE") String groupBy,
                            jakarta.servlet.http.HttpServletRequest request,
                            HttpServletResponse response) throws IOException {
        LocalDate[] range = resolveRange(startDate, endDate, 365, "导出区间不能超过 1 年");
        boolean admin = com.att.common.Roles.isSuperAdmin(request);
        writeDaily(response, range[0], range[1], department, null, handled, false, groupBy,
            "考勤日汇总_" + range[0] + "_" + range[1] + ".xlsx", "考勤日汇总", admin);
    }

    /**
     * 导出异常考勤（支持日期区间 + 部门/处置状态筛选，仅异常行）
     */
    @GetMapping("/exception")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_VIEW)
    public void exportException(@RequestParam(required = false) String startDate,
                                @RequestParam(required = false) String endDate,
                                @RequestParam(required = false) String department,
                                @RequestParam(required = false) Integer handled,
                                @RequestParam(defaultValue = "NONE") String groupBy,
                                jakarta.servlet.http.HttpServletRequest request,
                                HttpServletResponse response) throws IOException {
        LocalDate[] range = resolveRange(startDate, endDate, 365, "导出区间不能超过 1 年");
        boolean admin = com.att.common.Roles.isSuperAdmin(request);
        writeDaily(response, range[0], range[1], department, null, handled, true, groupBy,
            "异常考勤_" + range[0] + "_" + range[1] + ".xlsx", "异常考勤", admin);
    }

    /** 解析导出区间：只传 startDate→单日；都不传→当天；都传→区间 */
    private LocalDate[] resolveRange(String startDate, String endDate, int maxDays, String msg) {
        LocalDate today = LocalDate.now();
        LocalDate s = (startDate == null || startDate.isBlank()) ? today : LocalDate.parse(startDate);
        LocalDate e = (endDate == null || endDate.isBlank()) ? s : LocalDate.parse(endDate);
        if (s.isAfter(e)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (s.plusDays(maxDays).isBefore(e)) throw new IllegalArgumentException(msg);
        return new LocalDate[]{s, e};
    }

    private void guardRange(String startDate, String endDate, int maxDays, String msg) {
        LocalDate s = LocalDate.parse(startDate), e = LocalDate.parse(endDate);
        if (s.isAfter(e)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (s.plusDays(maxDays).isBefore(e)) throw new IllegalArgumentException(msg);
    }

    /**
     * 考勤一览导出：每人每天一行，列与「考勤记录页·按天合并视图」同源——
     * 日期/星期/姓名/考勤号码/部门 + 按考勤规则动态生成的各时段列（当前为上午签到/下午签到/下午下班；
     * 以后规则加时段，导出自动加列，无需改代码）+ 出勤状态汇总列。
     * 时段单元格：正常只写时刻，异常带状态字样（缺卡/迟到 08:31/待打卡），人工修正标(已修正)。
     * 出勤状态用底色区分（正常绿/迟到黄/缺卡橙/全天未打卡红/请假外出蓝/休息灰/待打卡浅蓝）。
     * 隐私口径：打卡时刻仅超管导出可见，非超管只写状态结论。附「统计」Sheet 汇总人天。
     */
    private void writeOverview(HttpServletResponse response, LocalDate start, LocalDate end,
                               String department, String personName, String groupBy,
                               String fileName, boolean admin) throws IOException {
        List<Map<String, Object>> rows = statusService.computeRange(start, end, department, null);
        if (personName != null && !personName.isBlank()) {
            rows.removeIf(r -> r.get("personName") == null
                || !String.valueOf(r.get("personName")).contains(personName.trim()));
        }
        String mode = groupBy == null ? "NONE" : groupBy.toUpperCase();
        if (!mode.equals("NONE") && !mode.equals("DEPARTMENT") && !mode.equals("PERSON")) {
            throw new IllegalArgumentException("分类方式只能是 NONE / DEPARTMENT / PERSON");
        }
        // 各时段列与页面 pointCols（/api/status/points）同一数据源：规则加/减时段，导出列自动跟随
        List<Map<String, Object>> columns = statusService.pointColumns();
        int n = columns.size();

        int[] cnt = new int[8]; // 正常/迟到/缺卡/全天未打卡/请假外出/休息/待打卡/其他
        List<OverviewRow> all = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            OverviewRow o = new OverviewRow();
            String dateStr = String.valueOf(r.get("date"));
            o.date = dateStr.length() >= 10 ? dateStr.substring(0, 10) : dateStr;
            try {
                o.week = "星期" + "一二三四五六日".charAt(LocalDate.parse(o.date).getDayOfWeek().getValue() - 1);
            } catch (Exception e) { o.week = ""; }
            o.personName = r.get("personName") == null ? "" : String.valueOf(r.get("personName"));
            o.attNumber = r.get("attNumber") == null ? "" : String.valueOf(r.get("attNumber"));
            o.department = r.get("department") == null ? "" : String.valueOf(r.get("department"));
            fillOverviewTimes(o, r); // 收集出勤判定 flag 与休息日判定所需的时刻
            // 动态时段单元格（与页面 pointCols 同 key：periodNo_kind）
            Map<String, Map<String, Object>> pointMap = new HashMap<>();
            Object ptsObj = r.get("points");
            if (ptsObj instanceof List<?> list) {
                for (Object obj : list) {
                    if (obj instanceof Map<?, ?> pt) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) pt;
                        pointMap.put(m.get("periodNo") + "_" + m.get("kind"), m);
                    }
                }
            }
            for (Map<String, Object> c : columns) {
                Map<String, Object> pt = pointMap.get(c.get("periodNo") + "_" + c.get("kind"));
                if (pt == null) { o.periodCells.add(""); continue; }
                String text = statusText((String) pt.get("status"));
                Object t = pt.get("punchTime");
                // 隐私口径：精确打卡时刻仅超管导出可见，非超管只写状态结论
                if (t != null && admin) text += " " + String.valueOf(t).substring(11, 16);
                if (Boolean.TRUE.equals(pt.get("fixed"))) text += "(已修正)";
                o.periodCells.add(text);
            }
            o.status = overviewStatus(o);
            switch (o.status) {
                case "正常" -> cnt[0]++;
                case "迟到" -> cnt[1]++;
                case "缺卡" -> cnt[2]++;
                case "全天未打卡" -> cnt[3]++;
                case "请假", "外出" -> cnt[4]++;
                case "休息日" -> cnt[5]++;
                case "待打卡" -> cnt[6]++;
                default -> cnt[7]++;
            }
            all.add(o);
        }
        // 排序：部门 → 姓名 → 日期，阅读更顺
        all.sort(java.util.Comparator.comparing((OverviewRow o) -> o.department)
            .thenComparing(o -> o.personName).thenComparing(o -> o.date));

        Map<String, List<OverviewRow>> grouped = new LinkedHashMap<>();
        for (OverviewRow o : all) {
            String key = switch (mode) {
                case "DEPARTMENT" -> o.department.isBlank() ? "未分组" : o.department;
                case "PERSON" -> (o.personName.isBlank() ? "未知" : o.personName);
                default -> "考勤一览";
            };
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(o);
        }
        if (mode.equals("PERSON") && grouped.size() > 50) {
            throw new IllegalArgumentException("按人员分 Sheet 时匹配到 " + grouped.size()
                + " 人，超过 50 个 Sheet 上限。请改用「按部门分类」或「不分类」。");
        }
        if (grouped.isEmpty()) grouped.put("考勤一览", new ArrayList<>());

        List<List<String>> head = new ArrayList<>();
        for (String h : List.of("日期", "星期", "姓名", "考勤号码", "部门")) {
            head.add(List.of(h));
        }
        for (Map<String, Object> c : columns) {
            head.add(List.of(c.get("name") + "（" + c.get("start") + "-" + c.get("end") + "）"));
        }
        head.add(List.of("出勤状态"));
        List<List<String>> statHead = new ArrayList<>();
        statHead.add(List.of("出勤状态"));
        statHead.add(List.of("人天次数"));

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename=" +
            URLEncoder.encode(fileName, StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 EasyExcel.write(response.getOutputStream()).head(head).build()) {
            Set<String> usedNames = new HashSet<>();
            int idx = 0;
            for (Map.Entry<String, List<OverviewRow>> e : grouped.entrySet()) {
                com.alibaba.excel.write.metadata.WriteSheet sh = EasyExcel
                    .writerSheet(idx++, safeSheetName(e.getKey(), usedNames))
                    // 出勤状态列索引 = 5 个固定列 + N 个动态时段列
                    .registerWriteHandler(new StatusFillHandler(5 + n)).build();
                // 先无条件写一次，保证 0 行时也生成带表头的 worksheet（历史上踩过零 sheet 损坏的坑）
                writer.write(new ArrayList<List<Object>>(), sh);
                List<List<Object>> lines = new ArrayList<>();
                for (OverviewRow o : e.getValue()) {
                    List<Object> line = new ArrayList<>();
                    line.add(o.date);
                    line.add(o.week);
                    line.add(o.personName);
                    line.add(o.attNumber);
                    line.add(o.department);
                    line.addAll(o.periodCells);
                    line.add(o.status);
                    lines.add(line);
                }
                writer.write(lines, sh);
            }
            // 统计 Sheet：人天分布，方便快速判断整体情况
            List<List<String>> statRows = new ArrayList<>();
            String[][] stats = {{"正常", String.valueOf(cnt[0])}, {"迟到", String.valueOf(cnt[1])},
                {"缺卡", String.valueOf(cnt[2])}, {"全天未打卡", String.valueOf(cnt[3])},
                {"请假/外出", String.valueOf(cnt[4])}, {"休息日", String.valueOf(cnt[5])},
                {"待打卡", String.valueOf(cnt[6])}};
            for (String[] s : stats) statRows.add(List.of(s[0], s[1]));
            com.alibaba.excel.write.metadata.WriteSheet statSheet = EasyExcel
                .writerSheet(idx, "统计").head(statHead).build();
            writer.write(statRows, statSheet);
        }
    }

    /** 从日汇总行中取上班（最早签到）与下班（最晚签退）时间，并判定当天出勤状态 */
    private void fillOverviewTimes(OverviewRow o, Map<String, Object> r) {
        boolean anyPunch = false, anyLate = false, anyMissing = false, anyPending = false, anyFixedNormal = false, allRest = true;
        String leave = null;
        Object ptsObj = r.get("points");
        if (ptsObj instanceof List<?> list) {
            for (Object obj : list) {
                if (!(obj instanceof Map<?, ?> pt)) continue;
                String st = String.valueOf(pt.get("status"));
                if (!"REST".equals(st)) allRest = false;
                if ("LATE".equals(st)) anyLate = true;
                if ("MISSING".equals(st)) anyMissing = true;
                if ("PENDING".equals(st)) anyPending = true;
                // 修正为正常的时段（免责/其他，fixType 可能为空）：无真实打卡但等同有效出勤，
                // 不能让它把整天拖成"全天未打卡"（否则修正后的记录在考勤一览里等于白做）
                if (Boolean.TRUE.equals(pt.get("fixed")) && "NORMAL".equals(st)) anyFixedNormal = true;
                if (Boolean.TRUE.equals(pt.get("fixed")) && pt.get("fixType") != null) {
                    String ft = String.valueOf(pt.get("fixType"));
                    if (ft.contains("外出")) leave = "外出";
                    else if (ft.contains("假")) { if (leave == null) leave = "请假"; }
                }
                Object t = pt.get("punchTime");
                boolean isIn = String.valueOf(pt.get("kind")).equals("IN");
                if (t != null) {
                    anyPunch = true;
                    String s = String.valueOf(t);
                    String hm = s.length() >= 16 ? s.substring(11, 16) : s;
                    if (isIn) {
                        if (o.inTime.isEmpty() || hm.compareTo(o.inTime) < 0) o.inTime = hm;
                    } else {
                        if (o.outTime.isEmpty() || hm.compareTo(o.outTime) > 0) o.outTime = hm;
                    }
                } else if (Boolean.TRUE.equals(pt.get("fixed")) && pt.get("fixTime") != null) {
                    // 人工修正为正常、无真实打卡：把修正操作时间填入对应列，表示这天何时被确认正常。
                    // 不设 anyPunch —— 修正时间不是打卡时刻，状态仍走"正常"分支，也不影响真实出勤统计。
                    String s = String.valueOf(pt.get("fixTime"));
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("\\d{2}:\\d{2}").matcher(s);
                    String hm = mm.find() ? mm.group() : "";
                    if (isIn) {
                        if (o.inTime.isEmpty() || hm.compareTo(o.inTime) < 0) o.inTime = hm;
                    } else {
                        if (o.outTime.isEmpty() || hm.compareTo(o.outTime) > 0) o.outTime = hm;
                    }
                }
            }
        }
        o.allRest = allRest;
        o.anyPunch = anyPunch;
        o.leave = leave;
        o.anyLate = anyLate;
        o.anyMissing = anyMissing;
        o.anyPending = anyPending;
        o.anyFixedNormal = anyFixedNormal;
    }

    private String overviewStatus(OverviewRow o) {
        if (o.leave != null) return o.leave;           // 请假/外出优先（与页面口径一致）
        if (o.allRest && o.inTime.isEmpty() && o.outTime.isEmpty()) return "休息日";
        // 修正为正常的时段等同有效出勤，不再判"全天未打卡"（用户口径：已修正正常就显示正常）
        if (!o.anyPunch && !o.anyFixedNormal) return "全天未打卡";
        // 修正过的无真实打卡日（如无考勤数据人员经人工修正）：显示全部时段正常，
        // 不能被同日其他未修正时段的"缺卡/待打卡"抢先覆盖，否则用户的人工修正等于白做。
        // 有真实打卡的人不受此分支影响，仍按 迟到/缺卡/待打卡 正常判定。
        if (o.anyFixedNormal && !o.anyPunch) return "正常";
        if (o.anyLate) return "迟到";
        if (o.anyMissing) return "缺卡";
        if (o.anyPending) return "待打卡";
        return "正常";
    }

    /** 导出行的中间对象 */
    private static class OverviewRow {
        String date = "", week = "", personName = "", attNumber = "", department = "";
        String inTime = "", outTime = "", status = "";
        /** 动态时段列单元格（与 pointColumns 一一对应）；inTime/outTime 仅作休息日判定中间量，不再导出 */
        final List<String> periodCells = new ArrayList<>();
        boolean allRest, anyPunch, anyLate, anyMissing, anyPending, anyFixedNormal;
        String leave;
    }

    /** 状态列底色：不给冗余信息，颜色即结论（状态列索引由导出口径动态传入） */
    private static class StatusFillHandler implements com.alibaba.excel.write.handler.CellWriteHandler {
        private final Map<String, org.apache.poi.ss.usermodel.CellStyle> cache = new HashMap<>();
        private final int statusCol;

        StatusFillHandler(int statusCol) { this.statusCol = statusCol; }

        @Override
        public void afterCellDispose(com.alibaba.excel.write.metadata.holder.WriteSheetHolder sheetHolder,
                                     com.alibaba.excel.write.metadata.holder.WriteTableHolder tableHolder,
                                     List<com.alibaba.excel.metadata.data.WriteCellData<?>> cellDataList,
                                     org.apache.poi.ss.usermodel.Cell cell,
                                     com.alibaba.excel.metadata.Head head,
                                     Integer relativeRowIndex, Boolean isHead) {
            if (Boolean.TRUE.equals(isHead) || cell.getColumnIndex() != statusCol) return;
            String v;
            try { v = cell.getStringCellValue(); } catch (Exception e) { return; }
            org.apache.poi.ss.usermodel.IndexedColors color = switch (v == null ? "" : v) {
                case "正常" -> org.apache.poi.ss.usermodel.IndexedColors.LIGHT_GREEN;
                case "迟到" -> org.apache.poi.ss.usermodel.IndexedColors.LIGHT_YELLOW;
                case "缺卡" -> org.apache.poi.ss.usermodel.IndexedColors.LIGHT_ORANGE;
                case "全天未打卡" -> org.apache.poi.ss.usermodel.IndexedColors.ROSE;
                case "请假", "外出" -> org.apache.poi.ss.usermodel.IndexedColors.LIGHT_BLUE;
                case "休息日" -> org.apache.poi.ss.usermodel.IndexedColors.GREY_25_PERCENT;
                case "待打卡" -> org.apache.poi.ss.usermodel.IndexedColors.PALE_BLUE;
                default -> null;
            };
            if (color == null) return;
            org.apache.poi.ss.usermodel.CellStyle style = cache.computeIfAbsent(v, k -> {
                org.apache.poi.ss.usermodel.CellStyle s = sheetHolder.getSheet().getWorkbook().createCellStyle();
                s.setFillForegroundColor(color.getIndex());
                s.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
                s.setAlignment(org.apache.poi.ss.usermodel.HorizontalAlignment.CENTER);
                s.setVerticalAlignment(org.apache.poi.ss.usermodel.VerticalAlignment.CENTER);
                return s;
            });
            cell.setCellStyle(style);
        }
    }

    private void writeDaily(HttpServletResponse response, LocalDate start, LocalDate end,
                            String department, String personName, Integer handled,
                            boolean onlyAbnormal, String groupBy,
                            String fileName, String sheetName, boolean admin) throws IOException {
        List<Map<String, Object>> rows = statusService.computeRange(start, end, department, null);
        if (personName != null && !personName.isBlank()) {
            rows.removeIf(r -> r.get("personName") == null
                || !String.valueOf(r.get("personName")).contains(personName.trim()));
        }
        if (onlyAbnormal) {
            rows.removeIf(r -> !Boolean.TRUE.equals(r.get("abnormal")));
        }
        if (handled != null && (handled == 0 || handled == 1)) {
            rows.removeIf(r -> (Integer.valueOf(1).equals(r.get("handled")) ? 1 : 0) != handled);
        }
        List<Map<String, Object>> columns = statusService.pointColumns();

        List<List<String>> head = new ArrayList<>();
        head.add(List.of("姓名"));
        head.add(List.of("考勤号码"));
        head.add(List.of("部门"));
        head.add(List.of("日期"));
        for (Map<String, Object> c : columns) {
            head.add(List.of(c.get("name") + "（" + c.get("start") + "-" + c.get("end") + "）"));
        }
        head.add(List.of("迟到次数"));
        head.add(List.of("缺卡次数"));
        head.add(List.of("处置状态"));

        String mode = groupBy == null ? "NONE" : groupBy.toUpperCase();
        if (!mode.equals("NONE") && !mode.equals("DEPARTMENT") && !mode.equals("PERSON")) {
            throw new IllegalArgumentException("分类方式只能是 NONE / DEPARTMENT / PERSON");
        }

        // 按分类维度把行分组：NONE=全部一个 Sheet；DEPARTMENT/PERSON=分组键 -> 行
        Map<String, List<List<Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String key = switch (mode) {
                case "DEPARTMENT" -> (r.get("department") == null || String.valueOf(r.get("department")).isBlank())
                    ? "未分组" : String.valueOf(r.get("department"));
                case "PERSON" -> (r.get("personName") == null ? "未知" : r.get("personName"))
                    + "(" + (r.get("attNumber") == null ? "-" : r.get("attNumber")) + ")";
                default -> sheetName;
            };
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(buildDailyLine(r, columns, admin));
        }
        // 校验前置：避免异常 JSON 写入已声明为 xlsx 的响应导致损坏文件
        if (mode.equals("PERSON") && grouped.size() > 50) {
            throw new IllegalArgumentException("按人员分 Sheet 时匹配到 " + grouped.size()
                + " 人，超过 50 个 Sheet 上限。请改用「按部门分类」或「不分类」。");
        }
        if (grouped.isEmpty()) grouped.put(mode.equals("NONE") ? sheetName : "无数据", new ArrayList<>());

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename=" +
            URLEncoder.encode(fileName, StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 EasyExcel.write(response.getOutputStream()).head(head).build()) {
            Set<String> usedNames = new HashSet<>();
            int idx = 0;
            for (Map.Entry<String, List<List<Object>>> e : grouped.entrySet()) {
                com.alibaba.excel.write.metadata.WriteSheet sh = EasyExcel
                    .writerSheet(idx++, safeSheetName(e.getKey(), usedNames)).build();
                writer.write(e.getValue(), sh);
            }
        }
    }

    /** 把一行日汇总 Map 转成 Excel 行（与页面展示口径一致） */
    private List<Object> buildDailyLine(Map<String, Object> r, List<Map<String, Object>> columns, boolean admin) {
        List<Object> line = new ArrayList<>();
        line.add(r.get("personName"));
        line.add(r.get("attNumber"));
        line.add(r.get("department"));
        line.add(String.valueOf(r.get("date")));
        Map<String, Map<String, Object>> pointMap = new HashMap<>();
        for (Object o : (List<?>) r.get("points")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pt = (Map<String, Object>) o;
            pointMap.put(pt.get("periodNo") + "_" + pt.get("kind"), pt);
        }
        for (Map<String, Object> c : columns) {
            Map<String, Object> pt = pointMap.get(c.get("periodNo") + "_" + c.get("kind"));
            if (pt == null) {
                line.add("");
            } else {
                String text = statusText((String) pt.get("status"));
                Object t = pt.get("punchTime");
                // 隐私口径：精确打卡时刻仅超管导出可见，非超管只写状态结论
                if (t != null && admin) text += " " + String.valueOf(t).substring(11);
                if (Boolean.TRUE.equals(pt.get("fixed"))) text += "(已修正)";
                line.add(text);
            }
        }
        line.add(r.get("lateCount"));
        line.add(r.get("missingCount"));
        line.add(Boolean.TRUE.equals(r.get("abnormal"))
            ? (Integer.valueOf(1).equals(r.get("handled"))
                ? "已处置(" + handleTypeText((String) r.get("handleType")) + ")" : "待处置")
            : "-");
        return line;
    }

    /**
     * 导出原始打卡记录（分批查询+流式写入，避免全量载入内存）
     * mode=FLOW 流水明细（逐条，含日期与状态列）/ mode=DAY 按天汇总（每人每天一行，各时段状态+次数+处置，供领导查看）
     * 数据来源与设备原始状态两列属内部技术字段，仅超管导出可见，其他角色留空
     */
    @GetMapping("/record")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_EXPORT)
    public void exportRecord(@RequestParam(required = false) String startDate,
                             @RequestParam(required = false) String endDate,
                             @RequestParam(required = false) String attNumber,
                             @RequestParam(required = false) String personName,
                             @RequestParam(required = false) String department,
                             @RequestParam(required = false) String punchType,
                             @RequestParam(defaultValue = "NONE") String groupBy,
                             @RequestParam(defaultValue = "FLOW") String mode,
                             jakarta.servlet.http.HttpServletRequest request,
                             HttpServletResponse response) throws IOException {
        boolean admin = com.att.common.Roles.isSuperAdmin(request);
        boolean hasStart = startDate != null && !startDate.isBlank();
        boolean hasEnd = endDate != null && !endDate.isBlank();
        if (hasStart && hasEnd) guardRange(startDate, endDate, 366, "导出区间不能超过 366 天");
        String sd = hasStart ? startDate : "全部", ed = hasEnd ? endDate : "全部";
        String gMode = groupBy == null ? "NONE" : groupBy.toUpperCase();
        if (!gMode.equals("NONE") && !gMode.equals("DEPARTMENT") && !gMode.equals("PERSON")) {
            throw new IllegalArgumentException("分类方式只能是 NONE / DEPARTMENT / PERSON");
        }
        String modeU = mode == null ? "FLOW" : mode.toUpperCase();

        // 考勤一览：每人每天一行，只保留"日期/姓名/部门/上下班/状态"，状态用颜色区分
        if (modeU.equals("SIMPLE")) {
            if (!hasStart || !hasEnd) {
                throw new IllegalArgumentException("考勤一览导出必须选择开始与结束日期（单次最长 1 年）");
            }
            LocalDate[] range = resolveRange(startDate, endDate, 365, "导出区间不能超过 1 年");
            writeOverview(response, range[0], range[1], department, personName, gMode,
                "考勤一览_" + sd + "_" + ed + ".xlsx", admin);
            return;
        }
        // 按天汇总口径：与日汇总导出同源（每人每天一行，含各时段状态/次数/处置），能体现缺卡
        if (modeU.equals("DAY")) {
            if (!hasStart || !hasEnd) {
                throw new IllegalArgumentException("按天汇总导出必须选择开始与结束日期（单次最长 1 年）");
            }
            LocalDate[] range = resolveRange(startDate, endDate, 365, "导出区间不能超过 1 年");
            writeDaily(response, range[0], range[1], department, personName, null, false, gMode,
                "考勤汇总_" + sd + "_" + ed + ".xlsx", "考勤汇总", admin);
            return;
        }
        if (!modeU.equals("FLOW")) {
            throw new IllegalArgumentException("导出口径 mode 只能是 FLOW（流水明细）或 DAY（按天汇总）");
        }

        // 关键：所有可能抛业务异常的校验必须在设置 xlsx 响应头之前完成，
        // 否则异常处理器返回的 JSON 无法写入已声明为 xlsx 的响应，用户会下载到损坏文件。
        List<String> deptGroups = null;
        List<AttRecord> personGroups = null;
        if (gMode.equals("DEPARTMENT")) {
            deptGroups = recordService.listExportDepartments(
                attNumber, personName, department, punchType, startDate, endDate);
        } else if (gMode.equals("PERSON")) {
            personGroups = recordService.listExportPersons(
                attNumber, personName, department, punchType, startDate, endDate);
            if (personGroups.size() > 50) {
                throw new IllegalArgumentException("按人员分 Sheet 时匹配到 "
                    + personGroups.size() + " 人，超过 50 个 Sheet 上限。请改用「按部门分类」或「不分类」，或用姓名/部门筛选缩小范围。");
            }
        }

        // 状态列数据源：与流水相同筛选但不含动作筛选（动作筛选会抽掉当天其他打卡，
        // 导致状态点被误算成缺卡）；仅在起止日期齐全时计算
        Map<String, Map<String, Object>> statusByKey = hasStart && hasEnd
            ? loadDayPoints(LocalDate.parse(startDate), LocalDate.parse(endDate), department, attNumber, personName)
            : Collections.emptyMap();

        String modeText = gMode.equals("DEPARTMENT") ? "按部门" : gMode.equals("PERSON") ? "按人员" : "";
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename=" +
            URLEncoder.encode("打卡记录" + (modeText.isEmpty() ? "" : "_" + modeText)
                + "_" + sd + "_" + ed + ".xlsx", StandardCharsets.UTF_8));

        try (com.alibaba.excel.ExcelWriter writer =
                 EasyExcel.write(response.getOutputStream(), RecordExportRow.class).build()) {
            Set<String> usedNames = new HashSet<>();
            if (deptGroups != null) {
                if (deptGroups.isEmpty()) deptGroups = List.of("无数据");
                for (String dept : deptGroups) {
                    com.alibaba.excel.write.metadata.WriteSheet sheet = EasyExcel
                        .writerSheet(safeSheetName(dept, usedNames)).build();
                    writeRecordSheet(writer, sheet, admin, attNumber, personName,
                        dept.equals("无数据") ? department : dept, punchType, startDate, endDate, statusByKey);
                }
            } else if (personGroups != null) {
                if (personGroups.isEmpty()) personGroups = List.of(new AttRecord());
                for (AttRecord p : personGroups) {
                    String label = (p.getPersonName() == null ? "未知" : p.getPersonName())
                        + "(" + (p.getAttNumber() == null ? "-" : p.getAttNumber()) + ")";
                    com.alibaba.excel.write.metadata.WriteSheet sheet = EasyExcel
                        .writerSheet(safeSheetName(label, usedNames)).build();
                    writeRecordSheet(writer, sheet, admin,
                        p.getAttNumber() == null ? attNumber : p.getAttNumber(),
                        personName, department, punchType, startDate, endDate, statusByKey);
                }
            } else {
                com.alibaba.excel.write.metadata.WriteSheet sheet =
                    EasyExcel.writerSheet("打卡记录").build();
                writeRecordSheet(writer, sheet, admin, attNumber, personName,
                    department, punchType, startDate, endDate, statusByKey);
            }
        }
    }

    /**
     * 按天加载状态点：key = attNumber|yyyy-MM-dd -> 日汇总行（含 points 列表）。
     * 用于流水导出的状态列反查；休息日（周末/节假日）不在返回中，对应流水状态列留空。
     */
    private Map<String, Map<String, Object>> loadDayPoints(LocalDate start, LocalDate end,
                                                           String department, String attNumber, String personName) {
        List<Map<String, Object>> rows = statusService.computeRange(start, end, department, attNumber);
        if (personName != null && !personName.isBlank()) {
            rows.removeIf(r -> r.get("personName") == null
                || !String.valueOf(r.get("personName")).contains(personName.trim()));
        }
        Map<String, Map<String, Object>> map = new HashMap<>();
        for (Map<String, Object> r : rows) {
            map.put(r.get("attNumber") + "|" + String.valueOf(r.get("date")), r);
        }
        return map;
    }

    /** 从一条流水的 punchTime + punchType 反查所属统计点的状态文本（含打卡时间与修正标记；非超管不拼时刻） */
    private String pointStatusText(AttRecord rec, Map<String, Map<String, Object>> statusByKey, boolean showPunchTime) {
        if (rec.getPunchTime() == null || rec.getAttNumber() == null || rec.getPunchType() == null) return "";
        Map<String, Object> dayRow = statusByKey.get(rec.getAttNumber() + "|" + rec.getPunchTime().toLocalDate());
        if (dayRow == null) return ""; // 休息日或日期区间外
        boolean isMorning = rec.getPunchType().startsWith("MORNING");
        String kind = rec.getPunchType().endsWith("_IN") ? "IN" : "OUT";
        Object pts = dayRow.get("points");
        if (!(pts instanceof List<?> list)) return "";
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> pt)) continue;
            Integer periodNo = (Integer) pt.get("periodNo");
            String k = String.valueOf(pt.get("kind"));
            boolean periodMatch = isMorning ? Integer.valueOf(1).equals(periodNo) : !Integer.valueOf(1).equals(periodNo);
            if (periodMatch && k.equals(kind)) {
                String text = statusText((String) pt.get("status"));
                Object t = pt.get("punchTime");
                if (t != null && showPunchTime) text += " " + String.valueOf(t).substring(11);
                if (Boolean.TRUE.equals(pt.get("fixed"))) {
                    text += "(已修正" + (pt.get("fixType") != null ? "·" + pt.get("fixType") : "") + ")";
                }
                return text;
            }
        }
        return "";
    }

    /** 单个 Sheet 内分批写入，避免全量载入内存 */
    private void writeRecordSheet(com.alibaba.excel.ExcelWriter writer,
                                  com.alibaba.excel.write.metadata.WriteSheet sheet,
                                  boolean admin, String attNumber, String personName,
                                  String department, String punchType,
                                  String startDate, String endDate,
                                  Map<String, Map<String, Object>> statusByKey) {
        // 关键：先无条件写一次（哪怕空列表）——EasyExcel 只有在 write 被调用后才会创建 worksheet，
        // 0 行数据时若跳过 write，产出的 xlsx 没有任何 sheet，Excel 打开直接报错（线上实锤）。
        writer.write(Collections.emptyList(), sheet);
        int pageNo = 1, pageSize = 2000;
        while (true) {
            List<AttRecord> batch = recordService.page(pageNo++, pageSize,
                attNumber, personName, department, punchType, startDate, endDate, true).getRecords();
            if (batch.isEmpty()) break;
            writer.write(batch.stream().map(r -> toRecordRow(r, admin, statusByKey)).toList(), sheet);
            if (batch.size() < pageSize) break;
        }
    }

    /** Excel Sheet 名非法字符清洗 + 重名去重 + 长度限制（Excel 上限 31 字符） */
    private String safeSheetName(String raw, Set<String> used) {
        String name = (raw == null || raw.isBlank()) ? "未分组" : raw.trim();
        name = name.replaceAll("[\\\\/*?:\\]\\[]", "_");
        if (name.length() > 24) name = name.substring(0, 24);
        String base = name;
        int i = 2;
        while (used.contains(name)) {
            name = base + "_" + i++;
        }
        used.add(name);
        return name;
    }

    private RecordExportRow toRecordRow(AttRecord r, boolean admin,
                                        Map<String, Map<String, Object>> statusByKey) {
        RecordExportRow row = new RecordExportRow();
        row.setPersonName(r.getPersonName());
        row.setAttNumber(r.getAttNumber());
        row.setDepartment(r.getDepartment());
        row.setPunchTime(admin && r.getPunchTime() != null ? r.getPunchTime().toString().replace('T', ' ') : "");
        row.setPunchType(punchTypeText(r.getPunchType()));
        row.setAttStatus(pointStatusText(r, statusByKey, admin));
        return row;
    }

    private String statusText(String s) {
        if (s == null) return "-";
        return switch (s) {
            case "NORMAL" -> "正常";
            case "LATE" -> "迟到";
            case "MISSING" -> "缺卡";
            case "REST" -> "休息";
            case "PENDING" -> "待打卡";
            case "EXEMPT" -> "免考勤";
            default -> s;
        };
    }

    private String handleTypeText(String t) {
        if (t == null) return "";
        return switch (t) {
            case "CORRECT" -> "补卡";
            case "EXEMPT" -> "免责";
            case "CONFIRM" -> "确认异常";
            default -> t;
        };
    }

    private String punchTypeText(String s) {
        if (s == null) return "-";
        return switch (s) {
            case "MORNING_IN" -> "上午签到";
            case "MORNING_OUT" -> "上午下班";
            case "AFTERNOON_IN" -> "下午签到";
            case "AFTERNOON_OUT" -> "下午下班";
            default -> s;
        };
    }

    private String sourceText(String s) {
        if (s == null) return "-";
        return switch (s) {
            case "DEVICE" -> "设备";
            case "EXEMPT" -> "视同出勤";
            case "AUTO" -> "自动(历史)";
            case "MANUAL" -> "手动导入";
            case "SUPPLEMENT" -> "补卡";
            case "ZK_API" -> "外部考勤";
            default -> s;
        };
    }

    // ---- 打卡记录导出行模型：5 列 + 考勤状态（"考勤状态"表头不在回导映射表中，自动忽略，闭环不受影响） ----
    @lombok.Data
    public static class RecordExportRow {
        @com.alibaba.excel.annotation.ExcelProperty("姓名")
        private String personName;
        @com.alibaba.excel.annotation.ExcelProperty("考勤号码")
        private String attNumber;
        @com.alibaba.excel.annotation.ExcelProperty("部门")
        private String department;
        @com.alibaba.excel.annotation.ExcelProperty("打卡时间")
        private String punchTime;
        @com.alibaba.excel.annotation.ExcelProperty("考勤动作")
        private String punchType;
        @com.alibaba.excel.annotation.ExcelProperty("考勤状态")
        private String attStatus;
    }
}
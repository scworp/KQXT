package com.att.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 人员花名册解析：把原始二维表按表头语义映射成人员行。
 * <p>
 * 只做「表格 → 字段」的语义识别，不碰数据库；格式嗅探、编码自适应、Excel/CSV 读取
 * 由 {@link ImportParser#parseRawTable} 统一承担。
 * <p>
 * 表头按名称识别而不按列序号，因此管理员自己整理的花名册（列顺序随意、多几列无关列）
 * 也能直接导入，不必迁就固定模板。
 */
public final class PersonImportParser {

    /** 解析出的一行人员数据；error 非空表示该行不可导入，原因是给管理员看的 */
    public static final class Row {
        private final int rowNo;
        private String name;
        private String attNumber;
        private String department;
        private String hireDate;
        private Integer status;
        private String leaveDate;
        private String error;

        Row(int rowNo) {
            this.rowNo = rowNo;
        }

        public int getRowNo() { return rowNo; }
        public String getName() { return name; }
        public String getAttNumber() { return attNumber; }
        public String getDepartment() { return department; }
        public String getHireDate() { return hireDate; }
        public Integer getStatus() { return status; }
        public String getLeaveDate() { return leaveDate; }
        public String getError() { return error; }

        void setError(String error) { this.error = error; }
        public boolean hasError() { return error != null; }
    }

    /** 表头别名 → 字段。命中顺序不影响匹配（按单元格文本全等/包含判断） */
    private static final Map<String, String> HEADER_FIELD = new LinkedHashMap<>();

    static {
        alias("name", "姓名", "名字", "员工姓名", "人员姓名", "员工名字", "姓 名");
        alias("attNumber", "考勤号", "考勤号码", "考勤编号", "考勤卡号", "考勤卡编号",
            "工号", "员工编号", "员工工号", "人员编号", "设备编号", "编号", "卡号");
        alias("department", "部门", "所属部门", "部门名称", "所在部门", "科室", "处室");
        alias("hireDate", "入职日期", "入职时间", "到岗日期", "参加工作日期", "参加工作时间");
        alias("status", "状态", "在职状态", "人员状态");
    }

    private static void alias(String field, String... names) {
        for (String n : names) HEADER_FIELD.put(n, field);
    }

    private PersonImportParser() { }

    /**
     * @throws IllegalArgumentException 表头无法识别（找不到「姓名」或「考勤号」列）
     */
    public static List<Row> parse(List<List<String>> table) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("文件内容为空，未读取到任何行");
        }
        int headerIdx = -1;
        Map<Integer, String> colField = null;
        for (int i = 0; i < table.size() && i <= 10; i++) {
            List<String> line = table.get(i);
            Map<Integer, String> cand = mapHeader(line);
            // 必须同时命中「姓名」与「考勤号」才算人员表头，避免把一行数据误当表头
            if (cand.containsValue("name") && cand.containsValue("attNumber")) {
                headerIdx = i;
                colField = cand;
                break;
            }
        }
        if (headerIdx < 0) {
            throw new IllegalArgumentException("表头无法识别：未找到同时包含「姓名」和「考勤号（或工号）」的表头行。"
                + "请确认首行（或前 10 行内）有这两列表头，且没有被合并单元格拆散。");
        }

        List<Row> out = new ArrayList<>();
        for (int i = headerIdx + 1; i < table.size(); i++) {
            List<String> line = table.get(i);
            if (isBlank(line)) continue;
            Row row = new Row(i + 1);   // 行号按用户在 Excel 里看到的行给（1 基）
            for (Map.Entry<Integer, String> e : colField.entrySet()) {
                int col = e.getKey();
                String v = col < line.size() ? line.get(col) : null;
                if (v == null) continue;
                v = v.trim();
                if (v.isEmpty()) continue;
                switch (e.getValue()) {
                    case "name" -> row.name = v;
                    case "attNumber" -> row.attNumber = normalizeAttNumber(v);
                    case "department" -> row.department = v;
                    case "hireDate" -> row.hireDate = normalizeDate(v);
                    case "status" -> applyStatus(row, v);
                    default -> { }
                }
            }
            validate(row);
            out.add(row);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("表头识别成功，但表头下方没有任何数据行");
        }
        return out;
    }

    private static void validate(Row row) {
        if (row.name == null || row.name.isBlank()) {
            row.setError("姓名为空");
            return;
        }
        if (row.attNumber == null || row.attNumber.isBlank()) {
            row.setError("考勤号为空");
            return;
        }
        if (row.attNumber.length() > 32) {
            row.setError("考勤号超过 32 个字符");
            return;
        }
        if (row.name.length() > 50) {
            row.setError("姓名超过 50 个字符");
        }
        if (row.hireDate != null && !row.hireDate.isEmpty() && !isValidDate(row.hireDate)) {
            row.setError("入职日期格式无法识别：" + row.hireDate);
        }
    }

    private static boolean isValidDate(String v) {
        try {
            java.time.LocalDate.parse(v);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Excel 里纯数字工号常被读成 "1001.0"（数值单元格）或 "1.001E+3"（科学计数）。
     * 直接入库会让设备端对不上号，因此在解析阶段就收敛成整数文本。
     */
    static String normalizeAttNumber(String raw) {
        String v = raw.trim();
        if (v.matches("^\\d+\\.0+$")) return v.substring(0, v.indexOf('.'));
        if (v.matches("^\\d+\\.\\d+[eE]\\+?\\d+$")) {
            try {
                return String.valueOf((long) Double.parseDouble(v));
            } catch (Exception ignored) { /* 落到原值 */ }
        }
        // 前导单引号是 Excel 强制文本的写法，不属于号码本身
        if (v.startsWith("'") && v.length() > 1) return v.substring(1);
        return v;
    }

    /** 日期统一成 YYYY-MM-DD；支持 2020/1/5、2020-1-5、20200105 与带时间的写法 */
    static String normalizeDate(String raw) {
        String v = raw.trim();
        if (v.isEmpty()) return v;
        String digits = v.replaceAll("[^0-9]", "");
        if (v.matches("^\\d{8}$")) return v.substring(0, 4) + "-" + v.substring(4, 6) + "-" + v.substring(6);
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})").matcher(v);
        if (m.find()) {
            return String.format("%04d-%02d-%02d",
                Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
        }
        if (digits.length() >= 8) {
            return digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8);
        }
        return v;
    }

    private static void applyStatus(Row row, String text) {
        if (text.contains("离职")) {
            row.status = 0;
            // 离职日期取状态列的括注，如「离职(2026-03-01)」
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{4})[-/.年]?(\\d{1,2})[-/.月]?(\\d{1,2})").matcher(text);
            if (m.find()) {
                row.leaveDate = String.format("%04d-%02d-%02d",
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            }
            return;
        }
        if (text.contains("停用") || text.contains("暂停") || text.contains("离岗")) {
            row.status = 0;
            return;
        }
        if (text.contains("在职") || text.contains("正常") || text.contains("启用")) {
            row.status = 1;
        }
    }

    private static Map<Integer, String> mapHeader(List<String> line) {
        Map<Integer, String> m = new LinkedHashMap<>();
        if (line == null) return m;
        for (int c = 0; c < line.size(); c++) {
            String cell = line.get(c);
            if (cell == null) continue;
            String key = cell.trim().replaceAll("\\s+", "");
            if (key.isEmpty()) continue;
            String field = HEADER_FIELD.get(key);
            if (field == null) {
                // 表头常带括注，如「考勤号码(必填)」「部门（默认）」：取括号前的主干再匹配一次
                String stem = key.replaceAll("[(（\\[【].*$", "");
                field = HEADER_FIELD.get(stem);
            }
            if (field != null && !m.containsValue(field)) m.put(c, field);
        }
        return m;
    }

    private static boolean isBlank(List<String> line) {
        if (line == null) return true;
        for (String s : line) {
            if (s != null && !s.isBlank()) return false;
        }
        return true;
    }
}

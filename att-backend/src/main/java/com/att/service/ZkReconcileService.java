package com.att.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部考勤同步对账服务。
 * <p>
 * 统计口径（固定，不随页面变化）：
 * <ol>
 *   <li>原始行：中控云接口返回的“人 × 天 × 时段”行，每人每天 3 行（上午上班/下午上班/下午下班），含未打卡；</li>
 *   <li>未打卡：workAttendanceDate 为空或 0001-01-01 的占位行，不投影；</li>
 *   <li>有效打卡：有真实打卡时间的行 = 原始行 - 未打卡；</li>
 *   <li>已投影：有效打卡中 project_state=PROJECTED，已写入 att_record（source=ZK_API）；</li>
 *   <li>人工删除/人工修改保留：MANUAL_DELETED / MANUAL_EDITED，普通同步不覆盖、不复活；</li>
 *   <li>重复/冲突/异常/其他：DUPLICATE / CONFLICT / ERROR / 无状态或未知状态。</li>
 * </ol>
 * 对账页所有汇总与明细均按上述同一口径由数据库实时计算，不使用“最近一次同步摘要”的数字。
 */
@Service
public class ZkReconcileService {

    private static final String NO_PUNCH_SQL =
        "(work_attendance_date IS NULL OR TRIM(work_attendance_date)='' OR work_attendance_date LIKE '0001-01-01%')";
    private static final String EFFECTIVE_SQL = "NOT " + NO_PUNCH_SQL;
    private static final String OTHER_STATE_SQL =
        "(project_state IS NULL OR project_state NOT IN ('PROJECTED','MANUAL_DELETED','MANUAL_EDITED','DUPLICATE','CONFLICT','ERROR'))";

    private final JdbcTemplate jdbc;

    public ZkReconcileService(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public Map<String, Object> reconcile(String startDate, String endDate, String state,
                                         String keyword, int page, int size) {
        LocalDate start = parseDateOrDefault(startDate, LocalDate.now().minusDays(6), "开始日期");
        LocalDate end = parseDateOrDefault(endDate, LocalDate.now(), "结束日期");
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusDays(366).isBefore(end)) throw new IllegalArgumentException("对账日期范围不能超过 366 天");
        String sd = start.toString();
        String ed = end.toString();
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 200);
        String st = state == null || state.isBlank() || "ALL".equalsIgnoreCase(state.trim())
            ? "ALL" : state.trim().toUpperCase();
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.length() > 64) kw = kw.substring(0, 64);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("startDate", sd);
        out.put("endDate", ed);
        out.put("state", st);
        out.put("keyword", kw);
        out.put("definitions", definitions());

        // 按日汇总：所有卡片与表格同一口径，避免多套 SQL 数字不一致
        List<Map<String, Object>> dailyRows = jdbc.queryForList(
            "SELECT substr(attendance_date,1,10) AS day, COUNT(*) AS total, " +
                "SUM(CASE WHEN " + NO_PUNCH_SQL + " THEN 1 ELSE 0 END) AS no_punch, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " THEN 1 ELSE 0 END) AS effective, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='PROJECTED' THEN 1 ELSE 0 END) AS projected, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='MANUAL_DELETED' THEN 1 ELSE 0 END) AS manual_deleted, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='MANUAL_EDITED' THEN 1 ELSE 0 END) AS manual_edited, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='DUPLICATE' THEN 1 ELSE 0 END) AS duplicate, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='CONFLICT' THEN 1 ELSE 0 END) AS conflict, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND project_state='ERROR' THEN 1 ELSE 0 END) AS error, " +
                "SUM(CASE WHEN " + EFFECTIVE_SQL + " AND " + OTHER_STATE_SQL + " THEN 1 ELSE 0 END) AS other " +
                "FROM att_zk_attendance WHERE substr(attendance_date,1,10) BETWEEN ? AND ? " +
                "GROUP BY substr(attendance_date,1,10) ORDER BY day", sd, ed);

        long total = 0, noPunch = 0, effective = 0, projected = 0, manualDeleted = 0, manualEdited = 0;
        long duplicate = 0, conflict = 0, error = 0, other = 0;
        List<Map<String, Object>> byDay = new ArrayList<>();
        for (Map<String, Object> r : dailyRows) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("day", str(r.get("day")));
            long t = num(r.get("total"));
            long np = num(r.get("no_punch"));
            long ef = num(r.get("effective"));
            long pj = num(r.get("projected"));
            long md = num(r.get("manual_deleted"));
            long me = num(r.get("manual_edited"));
            long dp = num(r.get("duplicate"));
            long cf = num(r.get("conflict"));
            long er = num(r.get("error"));
            long ot = num(r.get("other"));
            d.put("total", t);
            d.put("noPunch", np);
            d.put("effective", ef);
            d.put("projected", pj);
            d.put("manualDeleted", md);
            d.put("manualEdited", me);
            d.put("duplicate", dp);
            d.put("conflict", cf);
            d.put("error", er);
            d.put("other", ot);
            byDay.add(d);
            total += t; noPunch += np; effective += ef; projected += pj;
            manualDeleted += md; manualEdited += me; duplicate += dp; conflict += cf; error += er; other += ot;
        }

        // 本地实际写入的外部考勤记录数（用于和镜像 PROJECTED 交叉核对，发现人工改/删后状态是否同步）
        long localProjected = queryLong(
            "SELECT COUNT(*) FROM att_record WHERE source='ZK_API' AND punch_time >= ? AND punch_time <= ?",
            sd + " 00:00:00", ed + " 23:59:59");

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", total);
        summary.put("noPunch", noPunch);
        summary.put("effective", effective);
        summary.put("projected", projected);
        summary.put("localProjected", localProjected);
        summary.put("manualDeleted", manualDeleted);
        summary.put("manualEdited", manualEdited);
        summary.put("manualKept", manualDeleted + manualEdited);
        summary.put("duplicate", duplicate);
        summary.put("conflict", conflict);
        summary.put("error", error);
        summary.put("other", other);
        summary.put("balanced", total == noPunch + effective
            && effective == projected + manualDeleted + manualEdited + duplicate + conflict + error + other);
        summary.put("projectionConsistent", projected == localProjected);
        out.put("summary", summary);
        out.put("byDay", byDay);

        // 明细分页
        StringBuilder where = new StringBuilder(" WHERE substr(attendance_date,1,10) BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(sd); args.add(ed);
        appendStateFilter(where, args, st);
        if (!kw.isEmpty()) {
            where.append(" AND (user_code LIKE ? OR user_name LIKE ? OR department_name LIKE ? OR attendance_id LIKE ?) ");
            String like = "%" + kw + "%";
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        long rowTotal = queryLong("SELECT COUNT(*) FROM att_zk_attendance" + where, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rawRows = jdbc.queryForList(
            "SELECT attendance_id, user_code, user_name, department_name, attendance_date, work_attendance_date, " +
                "check_type, check_type_name, attendance_status_name, project_state, project_note, projected_record_id " +
                "FROM att_zk_attendance" + where +
                " ORDER BY attendance_date DESC, user_code ASC, check_type_name ASC LIMIT ? OFFSET ?",
            pageArgs.toArray());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : rawRows) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("attendanceId", str(r.get("attendance_id")));
            x.put("userCode", str(r.get("user_code")));
            x.put("userName", str(r.get("user_name")));
            x.put("departmentName", str(r.get("department_name")));
            x.put("attendanceDate", str(r.get("attendance_date")));
            x.put("workAttendanceDate", str(r.get("work_attendance_date")));
            x.put("checkType", str(r.get("check_type")));
            x.put("checkTypeName", str(r.get("check_type_name")));
            x.put("attendanceStatusName", str(r.get("attendance_status_name")));
            x.put("projectState", str(r.get("project_state")));
            x.put("projectNote", str(r.get("project_note")));
            x.put("projectedRecordId", r.get("projected_record_id"));
            rows.add(x);
        }
        Map<String, Object> pageInfo = new LinkedHashMap<>();
        pageInfo.put("page", safePage);
        pageInfo.put("size", safeSize);
        pageInfo.put("total", rowTotal);
        pageInfo.put("pages", rowTotal == 0 ? 0 : (rowTotal + safeSize - 1) / safeSize);
        out.put("rows", rows);
        out.put("pageInfo", pageInfo);
        return out;
    }

    /**
     * 数据准确性测试工作台：在对账汇总基础上做跨层一致性检查（恒等式、投影数、打卡时间、人员匹配、未投影、本地多余记录）。
     * 每项检查返回 PASS/WARN/FAIL、问题数量、说明与最多 20 条样例，方便定位具体数据。
     */
    public Map<String, Object> accuracy(String startDate, String endDate) {
        LocalDate start = parseDateOrDefault(startDate, LocalDate.now().minusDays(6), "开始日期");
        LocalDate end = parseDateOrDefault(endDate, LocalDate.now(), "结束日期");
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusDays(366).isBefore(end)) throw new IllegalArgumentException("对账日期范围不能超过 366 天");
        String sd = start.toString();
        String ed = end.toString();
        String fromTs = sd + " 00:00:00";
        String toTs = ed + " 23:59:59";

        Map<String, Object> rec = reconcile(sd, ed, "ALL", "", 1, 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> s = (Map<String, Object>) rec.get("summary");
        long total = ((Number) s.get("total")).longValue();
        long noPunch = ((Number) s.get("noPunch")).longValue();
        long effective = ((Number) s.get("effective")).longValue();
        long projected = ((Number) s.get("projected")).longValue();
        long localProjected = ((Number) s.get("localProjected")).longValue();
        long manualKept = ((Number) s.get("manualKept")).longValue();
        long duplicate = ((Number) s.get("duplicate")).longValue();
        long conflict = ((Number) s.get("conflict")).longValue();
        long error = ((Number) s.get("error")).longValue();
        long other = ((Number) s.get("other")).longValue();
        boolean balanced = Boolean.TRUE.equals(s.get("balanced"));

        List<Map<String, Object>> checks = new ArrayList<>();

        // 1) 对账恒等式
        checks.add(check("balanced", "对账恒等式", balanced ? "PASS" : "FAIL", balanced ? 0 : 1,
            "原始行 " + total + " = 未打卡 " + noPunch + " + 有效打卡 " + effective
                + "；有效打卡 " + effective + " = 已投影 " + projected + " + 人工保留 " + manualKept
                + " + 重复 " + duplicate + " + 冲突 " + conflict + " + 异常 " + error + " + 其他 " + other,
            List.of()));

        // 2) 镜像已投影 vs 本地实际外部考勤记录
        long projDiff = Math.abs(projected - localProjected);
        checks.add(check("projection", "镜像投影数量 vs 本地外部记录", projDiff == 0 ? "PASS" : "FAIL", projDiff,
            "镜像 project_state=PROJECTED：" + projected + " 条；本地来源=外部考勤（ZK_API）：" + localProjected + " 条"
                + (projDiff == 0 ? "，一致" : "，不一致，可能有记录被修改/删除或状态未同步"),
            List.of()));

        // 3) 已投影打卡时间与镜像 workAttendanceDate 一致性
        long timeMismatch = queryLong(
            "SELECT COUNT(*) FROM att_record r JOIN att_zk_attendance m ON m.attendance_id=r.external_id " +
                "WHERE r.source='ZK_API' AND r.punch_time >= ? AND r.punch_time <= ? " +
                "AND REPLACE(SUBSTR(r.punch_time,1,19),'T',' ') <> SUBSTR(REPLACE(m.work_attendance_date,'T',' '),1,19)",
            fromTs, toTs);
        List<Map<String, Object>> timeSamples = new ArrayList<>();
        if (timeMismatch > 0) {
            for (Map<String, Object> r : jdbc.queryForList(
                "SELECT r.person_name, r.att_number, r.punch_time, m.work_attendance_date, r.external_id " +
                    "FROM att_record r JOIN att_zk_attendance m ON m.attendance_id=r.external_id " +
                    "WHERE r.source='ZK_API' AND r.punch_time >= ? AND r.punch_time <= ? " +
                    "AND REPLACE(SUBSTR(r.punch_time,1,19),'T',' ') <> SUBSTR(REPLACE(m.work_attendance_date,'T',' '),1,19) " +
                    "ORDER BY r.punch_time DESC LIMIT 20", fromTs, toTs)) {
                timeSamples.add(sample(str(r.get("person_name")) + "（" + str(r.get("att_number")) + "）",
                    "本地 " + str(r.get("punch_time")) + " ≠ 外部 " + str(r.get("work_attendance_date"))
                        + "，记录ID " + str(r.get("external_id"))));
            }
        }
        checks.add(check("time", "打卡时间一致性", timeMismatch == 0 ? "PASS" : "FAIL", timeMismatch,
            timeMismatch == 0 ? "已投影记录时间与外部实际打卡时间一致"
                : "有 " + timeMismatch + " 条已投影记录的打卡时间与外部实际打卡时间不一致",
            timeSamples));

        // 4) 外部人员匹配
        String personWhere = " FROM att_zk_attendance m " +
            "LEFT JOIN att_person p ON p.att_number=m.user_code AND COALESCE(p.deleted,0)=0 " +
            "LEFT JOIN att_zk_user_map mp ON mp.external_code=m.user_code " +
            "WHERE substr(m.attendance_date,1,10) BETWEEN ? AND ? AND " + EFFECTIVE_SQL_M +
            " AND p.id IS NULL AND mp.person_id IS NULL ";
        Map<String, Object> personAgg = jdbc.queryForMap(
            "SELECT COUNT(*) AS rows_cnt, COUNT(DISTINCT m.user_code) AS code_cnt" + personWhere, sd, ed);
        long personRows = num(personAgg.get("rows_cnt"));
        long personCodes = num(personAgg.get("code_cnt"));
        List<Map<String, Object>> personSamples = new ArrayList<>();
        if (personCodes > 0) {
            for (Map<String, Object> r : jdbc.queryForList(
                "SELECT m.user_code, MAX(m.user_name) AS user_name, MAX(m.department_name) AS department_name, COUNT(*) AS cnt"
                    + personWhere + " GROUP BY m.user_code ORDER BY cnt DESC LIMIT 20", sd, ed)) {
                personSamples.add(sample(str(r.get("user_code")) + " " + str(r.get("user_name")),
                    str(r.get("department_name")) + "，涉及 " + r.get("cnt") + " 条有效打卡（未匹配且未绑定）"));
            }
        }
        checks.add(check("person", "外部工号与人员匹配", personCodes == 0 ? "PASS" : "WARN", personCodes,
            personCodes == 0 ? "所选范围内所有有效打卡的外部工号均已匹配本系统人员"
                : "未匹配 " + personCodes + " 个外部工号，涉及 " + personRows + " 条有效打卡；可在下方「外部人员匹配治理」中绑定到已有人员",
            personSamples));

        // 5) 未投影的有效打卡（重复/冲突/异常/其他）
        long unprojected = duplicate + conflict + error + other;
        List<Map<String, Object>> unprojSamples = new ArrayList<>();
        if (unprojected > 0) {
            for (Map<String, Object> r : jdbc.queryForList(
                "SELECT user_name, user_code, attendance_date, project_state, project_note FROM att_zk_attendance " +
                    "WHERE substr(attendance_date,1,10) BETWEEN ? AND ? AND " + EFFECTIVE_SQL +
                    " AND (project_state IS NULL OR project_state NOT IN ('PROJECTED','MANUAL_DELETED','MANUAL_EDITED')) " +
                    "ORDER BY attendance_date DESC LIMIT 20", sd, ed)) {
                String st = str(r.get("project_state"));
                unprojSamples.add(sample(str(r.get("user_code")) + " " + str(r.get("user_name")),
                    str(r.get("attendance_date")) + " · " + (st == null ? "无状态" : st) + " · "
                        + (str(r.get("project_note")) == null ? "无备注" : str(r.get("project_note")))));
            }
        }
        checks.add(check("unprojected", "有效打卡已全部投影/人工保留", unprojected == 0 ? "PASS" : "WARN", unprojected,
            unprojected == 0 ? "有效打卡均已投影、人工保留或已明确归类"
                : "有 " + unprojected + " 条有效打卡未投影（重复 " + duplicate + " / 冲突 " + conflict
                    + " / 异常 " + error + " / 其他 " + other + "）",
            unprojSamples));

        // 6) 本地多余外部记录（本地 ZK_API 无对应镜像）
        long orphanLocal = queryLong(
            "SELECT COUNT(*) FROM att_record r WHERE r.source='ZK_API' AND r.punch_time >= ? AND r.punch_time <= ? " +
                "AND (r.external_id IS NULL OR NOT EXISTS (SELECT 1 FROM att_zk_attendance m WHERE m.attendance_id=r.external_id))",
            fromTs, toTs);
        List<Map<String, Object>> orphanSamples = new ArrayList<>();
        if (orphanLocal > 0) {
            for (Map<String, Object> r : jdbc.queryForList(
                "SELECT r.person_name, r.att_number, r.punch_time, r.external_id FROM att_record r " +
                    "WHERE r.source='ZK_API' AND r.punch_time >= ? AND r.punch_time <= ? " +
                    "AND (r.external_id IS NULL OR NOT EXISTS (SELECT 1 FROM att_zk_attendance m WHERE m.attendance_id=r.external_id)) " +
                    "ORDER BY r.punch_time DESC LIMIT 20", fromTs, toTs)) {
                orphanSamples.add(sample(str(r.get("person_name")) + "（" + str(r.get("att_number")) + "）",
                    str(r.get("punch_time")) + "，external_id=" + str(r.get("external_id")) + " 在镜像表中不存在"));
            }
        }
        checks.add(check("orphan", "本地外部记录可回溯镜像", orphanLocal == 0 ? "PASS" : "WARN", orphanLocal,
            orphanLocal == 0 ? "本地所有外部考勤记录均能对应到镜像行"
                : "本地有 " + orphanLocal + " 条外部考勤记录找不到对应镜像（可能是镜像被清理或历史残留）",
            orphanSamples));

        String overall = "PASS";
        for (Map<String, Object> c : checks) {
            if ("FAIL".equals(c.get("status"))) { overall = "FAIL"; break; }
            if ("WARN".equals(c.get("status"))) overall = "WARN";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("startDate", sd);
        out.put("endDate", ed);
        out.put("runAt", java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        out.put("overall", overall);
        out.put("summary", s);
        out.put("checks", checks);
        return out;
    }

    private static final String EFFECTIVE_SQL_M = "NOT (m.work_attendance_date IS NULL OR TRIM(m.work_attendance_date)='' OR m.work_attendance_date LIKE '0001-01-01%')";

    private static Map<String, Object> check(String key, String name, String status, long count,
                                             String message, List<Map<String, Object>> samples) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("key", key);
        c.put("name", name);
        c.put("status", status);
        c.put("count", count);
        c.put("message", message);
        c.put("samples", samples);
        return c;
    }

    private static Map<String, Object> sample(String title, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("detail", detail);
        return m;
    }

    private static void appendStateFilter(StringBuilder where, List<Object> args, String st) {
        switch (st) {
            case "ALL":
                return;
            case "NO_PUNCH":
                where.append(" AND ").append(NO_PUNCH_SQL);
                return;
            case "OTHER":
                where.append(" AND ").append(EFFECTIVE_SQL).append(" AND ").append(OTHER_STATE_SQL);
                return;
            case "PROJECTED":
            case "MANUAL_DELETED":
            case "MANUAL_EDITED":
            case "DUPLICATE":
            case "CONFLICT":
            case "ERROR":
                where.append(" AND ").append(EFFECTIVE_SQL).append(" AND project_state=?");
                args.add(st);
                return;
            default:
                throw new IllegalArgumentException("不支持的对账状态: " + st);
        }
    }

    private static Map<String, String> definitions() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("total", "拉取原始行：中控云接口返回的“人×天×时段”行，每人每天固定 3 行（上午上班/下午上班/下午下班），包含未打卡。");
        m.put("noPunch", "未打卡：实际打卡时间为空或 0001-01-01 的占位行，不投影到考勤记录。");
        m.put("effective", "有效打卡：有真实打卡时间的行 = 拉取原始行 - 未打卡。");
        m.put("projected", "已投影：有效打卡中已写入本系统「考勤记录」的数量（来源=外部考勤），不包含人工删除/修改保留的行。");
        m.put("localProjected", "本地外部考勤记录：当前「考勤记录」表中来源=外部考勤（ZK_API）、打卡时间落在所选日期范围内的实际记录数。");
        m.put("manualKept", "人工保留：管理员删除或修改过、且外部打卡时间未变化而被保留的行；普通同步不会覆盖/复活，勾选“本次同步恢复已删除记录”才会恢复。");
        m.put("duplicate", "重复：同一人员同一打卡时间在本系统已有其他记录，未重复写入。");
        m.put("conflict", "冲突：外部改时间/换人后目标时间被其他记录占用，未覆盖其他来源记录。");
        m.put("error", "异常：人员已删除、自动建档超限、时间非法等原因未能投影，鼠标查看明细备注。");
        m.put("other", "其他：无投影状态或未知状态的镜像行（通常为历史数据/同步中断残留）。");
        return m;
    }

    private LocalDate parseDateOrDefault(String value, LocalDate def, String label) {
        if (value == null || value.isBlank()) return def;
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + "格式应为 YYYY-MM-DD");
        }
    }

    private long queryLong(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        return v == null ? 0L : v;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}

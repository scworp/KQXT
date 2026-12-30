package com.att.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部考勤人员匹配治理：
 * <ul>
 *   <li>列出未匹配到本系统在职人员、也未显式绑定的外部工号；</li>
 *   <li>支持把外部工号显式绑定到已有人员（不改人员考勤号，投影时优先使用映射）；</li>
 *   <li>支持查看已绑定映射并解除绑定。</li>
 * </ul>
 * 映射表 att_zk_user_map 由 {@link com.att.mapper.AttZkAttendanceMapper#selectMappedPersonId} 在投影时读取。
 */
@Service
public class ZkPersonMapService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String EFFECTIVE_M = "NOT (m.work_attendance_date IS NULL OR TRIM(m.work_attendance_date)='' OR m.work_attendance_date LIKE '0001-01-01%')";

    private final JdbcTemplate jdbc;

    public ZkPersonMapService(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public Map<String, Object> list(String status, String keyword, int page, int size) {
        String st = "MAPPED".equalsIgnoreCase(status == null ? "" : status.trim()) ? "MAPPED" : "UNMATCHED";
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 200);
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.length() > 64) kw = kw.substring(0, 64);
        String like = "%" + kw + "%";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", st);
        out.put("keyword", kw);

        if ("MAPPED".equals(st)) {
            String where = " FROM att_zk_user_map mp LEFT JOIN att_person p ON p.id=mp.person_id " +
                "WHERE (mp.external_code LIKE ? OR COALESCE(p.name,'') LIKE ? OR COALESCE(p.att_number,'') LIKE ?) ";
            long total = queryLong("SELECT COUNT(*) " + where, like, like, like);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList(
                "SELECT mp.external_code, mp.person_id, p.name AS person_name, p.att_number AS person_att_number, " +
                    "p.department AS person_department, mp.update_time, " +
                    "(SELECT COUNT(*) FROM att_zk_attendance m WHERE m.user_code=mp.external_code) AS total_rows " +
                    where + " ORDER BY mp.update_time DESC, mp.external_code ASC LIMIT ? OFFSET ?",
                like, like, like, safeSize, (safePage - 1) * safeSize)) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("externalCode", str(r.get("external_code")));
                x.put("personId", num(r.get("person_id")));
                x.put("personName", str(r.get("person_name")));
                x.put("personAttNumber", str(r.get("person_att_number")));
                x.put("personDepartment", str(r.get("person_department")));
                x.put("totalRows", num(r.get("total_rows")));
                x.put("updateTime", str(r.get("update_time")));
                rows.add(x);
            }
            out.put("rows", rows);
            out.put("pageInfo", pageInfo(safePage, safeSize, total));
            out.put("unmatchedCount", countUnmatched());
            out.put("mappedCount", total);
            return out;
        }

        // 未匹配：按外部工号聚合镜像行，且既无同考勤号在职人员、也无显式映射
        String baseFrom = " FROM att_zk_attendance m " +
            "LEFT JOIN att_person p ON p.att_number=m.user_code AND COALESCE(p.deleted,0)=0 " +
            "LEFT JOIN att_zk_user_map mp ON mp.external_code=m.user_code " +
            "WHERE p.id IS NULL AND mp.person_id IS NULL ";
        List<Object> args = new ArrayList<>();
        String where = baseFrom;
        if (!kw.isEmpty()) {
            where += " AND (m.user_code LIKE ? OR m.user_name LIKE ? OR m.department_name LIKE ?) ";
            args.add(like); args.add(like); args.add(like);
        }
        long total;
        if (kw.isEmpty()) {
            total = countUnmatched();
        } else {
            total = queryLong("SELECT COUNT(*) FROM (SELECT m.user_code FROM att_zk_attendance m " +
                "LEFT JOIN att_person p ON p.att_number=m.user_code AND COALESCE(p.deleted,0)=0 " +
                "LEFT JOIN att_zk_user_map mp ON mp.external_code=m.user_code " +
                "WHERE p.id IS NULL AND mp.person_id IS NULL " +
                "AND (m.user_code LIKE ? OR m.user_name LIKE ? OR m.department_name LIKE ?) " +
                "GROUP BY m.user_code HAVING SUM(CASE WHEN " + EFFECTIVE_M + " THEN 1 ELSE 0 END) > 0)",
                like, like, like);
        }
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add((safePage - 1) * safeSize);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
            "SELECT m.user_code, MAX(m.user_name) AS user_name, MAX(m.department_name) AS department_name, " +
                "COUNT(*) AS total_rows, " +
                "SUM(CASE WHEN " + EFFECTIVE_M + " THEN 1 ELSE 0 END) AS effective_rows, " +
                "MIN(substr(m.attendance_date,1,10)) AS first_date, MAX(substr(m.attendance_date,1,10)) AS last_date" +
                where + " GROUP BY m.user_code HAVING effective_rows > 0 " +
                "ORDER BY effective_rows DESC, m.user_code ASC LIMIT ? OFFSET ?",
            pageArgs.toArray())) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("externalCode", str(r.get("user_code")));
            x.put("externalName", str(r.get("user_name")));
            x.put("departmentName", str(r.get("department_name")));
            x.put("totalRows", num(r.get("total_rows")));
            x.put("effectiveRows", num(r.get("effective_rows")));
            x.put("firstDate", str(r.get("first_date")));
            x.put("lastDate", str(r.get("last_date")));
            rows.add(x);
        }
        out.put("rows", rows);
        out.put("pageInfo", pageInfo(safePage, safeSize, total));
        out.put("unmatchedCount", total);
        out.put("mappedCount", countMapped());
        return out;
    }

    public Map<String, Object> bind(String externalCode, Long personId) {
        String code = externalCode == null ? "" : externalCode.trim();
        if (code.isEmpty()) throw new IllegalArgumentException("外部工号不能为空");
        if (code.length() > 64) throw new IllegalArgumentException("外部工号超过 64 字符");
        if (personId == null) throw new IllegalArgumentException("请选择要绑定的人员");
        List<Map<String, Object>> persons = jdbc.queryForList(
            "SELECT id, name, att_number, department FROM att_person WHERE id=? AND COALESCE(deleted,0)=0", personId);
        if (persons.isEmpty()) throw new IllegalArgumentException("所选人员不存在或已删除");
        Map<String, Object> p = persons.get(0);
        Long sameNumber = queryLong("SELECT COUNT(*) FROM att_person WHERE att_number=? AND COALESCE(deleted,0)=0", code);
        if (sameNumber > 0) {
            throw new IllegalArgumentException("已有在职人员的考勤号等于该外部工号，无需再绑定");
        }
        String now = LocalDateTime.now().format(TS);
        jdbc.update("INSERT INTO att_zk_user_map(external_code, person_id, create_time, update_time) VALUES(?,?,?,?) " +
            "ON CONFLICT(external_code) DO UPDATE SET person_id=excluded.person_id, update_time=excluded.update_time",
            code, personId, now, now);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("externalCode", code);
        out.put("personId", personId);
        out.put("personName", str(p.get("name")));
        out.put("personAttNumber", str(p.get("att_number")));
        out.put("personDepartment", str(p.get("department")));
        return out;
    }

    public int unbind(String externalCode) {
        String code = externalCode == null ? "" : externalCode.trim();
        if (code.isEmpty()) throw new IllegalArgumentException("外部工号不能为空");
        return jdbc.update("DELETE FROM att_zk_user_map WHERE external_code=?", code);
    }

    public List<Map<String, Object>> searchPersons(String keyword, int limit) {
        String kw = keyword == null ? "" : keyword.trim();
        int safeLimit = Math.min(Math.max(1, limit), 50);
        String like = "%" + kw + "%";
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> rows;
        if (kw.isEmpty()) {
            rows = jdbc.queryForList(
                "SELECT id, name, att_number, department FROM att_person WHERE COALESCE(deleted,0)=0 " +
                    "ORDER BY id LIMIT ?", safeLimit);
        } else {
            rows = jdbc.queryForList(
                "SELECT id, name, att_number, department FROM att_person WHERE COALESCE(deleted,0)=0 " +
                    "AND (name LIKE ? OR att_number LIKE ? OR COALESCE(department,'') LIKE ?) ORDER BY id LIMIT ?",
                like, like, like, safeLimit);
        }
        for (Map<String, Object> r : rows) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", r.get("id"));
            x.put("name", str(r.get("name")));
            x.put("attNumber", str(r.get("att_number")));
            x.put("department", str(r.get("department")));
            out.add(x);
        }
        return out;
    }

    private long countUnmatched() {
        String sql = "SELECT COUNT(*) FROM (SELECT m.user_code FROM att_zk_attendance m " +
            "LEFT JOIN att_person p ON p.att_number=m.user_code AND COALESCE(p.deleted,0)=0 " +
            "LEFT JOIN att_zk_user_map mp ON mp.external_code=m.user_code " +
            "WHERE p.id IS NULL AND mp.person_id IS NULL " +
            "GROUP BY m.user_code HAVING SUM(CASE WHEN " + EFFECTIVE_M + " THEN 1 ELSE 0 END) > 0)";
        return queryLong(sql);
    }

    private long countMapped() {
        return queryLong("SELECT COUNT(*) FROM att_zk_user_map");
    }

    private static Map<String, Object> pageInfo(int page, int size, long total) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("page", page);
        p.put("size", size);
        p.put("total", total);
        p.put("pages", total == 0 ? 0 : (total + size - 1) / size);
        return p;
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

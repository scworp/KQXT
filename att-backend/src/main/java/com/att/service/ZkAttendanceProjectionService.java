package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttZkAttendance;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttZkAttendanceMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 外部考勤镜像入库 + 投影服务。
 * <p>
 * 流程（每页一个事务）：
 * <ol>
 *   <li>按外部唯一 attendanceId 全量 upsert 到 {@code att_zk_attendance}（保留全部字段与原始 JSON）；</li>
 *   <li>若 workAttendanceDate 是有效实际打卡（非 0001-01-01、时间合法且不晚于当前），
 *       把该行投影到 {@code att_record}，source=ZK_API、external_id=attendanceId；</li>
 *   <li>投影时复用本系统人员档案与规则引擎判定 punch_type（外部状态仅留档，不直接采用），
 *       未匹配到人员时按「不覆盖已有档案」口径自动建立占位人员（source=ZK_SYNC，不恢复软删除人员，
 *       单次同步自动建档数量有上限）；</li>
 *   <li>同 attendanceId 外部补卡/改时间：原地更新同一条记录；改为未打卡：删除原投影记录；
 *       目标时间冲突（同人同时间已有其他记录）：不覆盖其他来源记录，标记 CONFLICT/DUPLICATE；</li>
 *   <li>人工删除/改时间过的外部投影（MANUAL_DELETED / MANUAL_EDITED）：外部数据未变化时同步不覆盖/不复活；</li>
 *   <li>删除投影仅按 external_id 精确命中，绝不按「人+日期」误删设备/手动/补卡记录。</li>
 * </ol>
 */
@Service
public class ZkAttendanceProjectionService {

    private static final Logger log = LoggerFactory.getLogger(ZkAttendanceProjectionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String SOURCE_ZK_API = "ZK_API";
    public static final String STATE_PROJECTED = "PROJECTED";
    public static final String STATE_NO_PUNCH = "NO_PUNCH";
    public static final String STATE_DUPLICATE = "DUPLICATE";
    public static final String STATE_CONFLICT = "CONFLICT";
    public static final String STATE_ERROR = "ERROR";
    /** 人工删除投影记录（外部数据未变化时同步不再复活该投影） */
    public static final String STATE_MANUAL_DELETED = "MANUAL_DELETED";
    /** 人工修改投影记录时间（外部数据未变化时同步不覆盖人工修改） */
    public static final String STATE_MANUAL_EDITED = "MANUAL_EDITED";

    /** 单次同步最多自动建档人数（超过部分标记 ERROR 留待下轮，避免脏工号无限扩充人员档案） */
    public static final int MAX_AUTO_CREATE_PER_SYNC = 200;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int RAW_JSON_MAX_LEN = 64 * 1024;
    private static final int RAW_JSON_PREVIEW_LEN = 4096;

    private final AttZkAttendanceMapper mirrorMapper;
    private final AttRecordMapper recordMapper;
    private final AttPersonService personService;
    private final AttRuleEngine ruleEngine;

    public ZkAttendanceProjectionService(AttZkAttendanceMapper mirrorMapper, AttRecordMapper recordMapper,
                                         AttPersonService personService, AttRuleEngine ruleEngine) {
        this.mirrorMapper = mirrorMapper;
        this.recordMapper = recordMapper;
        this.personService = personService;
        this.ruleEngine = ruleEngine;
    }

    /** 单页入库/投影统计 */
    @Data
    public static class PageStats {
        private int fetched;
        private int mirrorNew;
        private int mirrorUpdated;
        private int projectedNew;
        private int projectedUpdated;
        private int removed;
        private int noPunch;
        private int duplicate;
        private int conflict;
        private int invalid;
        private int error;
        /** 本次自动建立占位人员数 */
        private int autoCreated;
        /** 因单次自动建档上限被跳过数 */
        private int autoCreateBlocked;
        /** 因人工删除/改时间保留现状（外部未变化）跳过数 */
        private int manualKept;
    }

    /**
     * 处理一页外部考勤记录（使用默认自动建档预算）。每行异常单独兜底，避免单条脏数据拖垮整页。
     */
    @Transactional
    public PageStats ingestPage(List<JsonNode> rows) {
        return ingestPage(rows, MAX_AUTO_CREATE_PER_SYNC);
    }

    /**
     * 处理一页外部考勤记录，并受剩余自动建档预算约束。
     * 单页使用一个事务保证镜像与投影一致（单页失败由调用方决定是否继续后续页）。
     */
    @Transactional
    public PageStats ingestPage(List<JsonNode> rows, int autoCreateBudget) {
        PageStats stats = new PageStats();
        if (rows == null || rows.isEmpty()) return stats;
        String now = nowStr();
        Map<String, AttPerson> personCache = new HashMap<>();
        int[] budget = {Math.max(0, autoCreateBudget)};
        for (JsonNode row : rows) {
            stats.fetched++;
            if (row == null || !row.isObject()) {
                stats.invalid++;
                continue;
            }
            String attendanceId = trimToNull(text(row, "attendanceId"));
            if (attendanceId == null) {
                stats.invalid++;
                continue;
            }
            if (attendanceId.length() > 128) {
                stats.invalid++;
                continue;
            }
            try {
                ingestRow(row, attendanceId, now, personCache, stats, budget);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // 并发或边界唯一冲突：保持幂等，不覆盖已有记录
                stats.duplicate++;
                safeMark(attendanceId, currentProjectedId(attendanceId), STATE_DUPLICATE,
                    "投影触发唯一约束冲突，已跳过", now);
            } catch (Exception e) {
                stats.error++;
                log.warn("外部考勤记录处理失败 attendanceId={}: {}", attendanceId, e.getMessage());
                safeMark(attendanceId, currentProjectedId(attendanceId), STATE_ERROR,
                    truncate("投影异常: " + e.getMessage(), 200), now);
            }
        }
        return stats;
    }

    private Long currentProjectedId(String attendanceId) {
        try {
            AttZkAttendance cur = mirrorMapper.selectByAttendanceId(attendanceId);
            return cur == null ? null : cur.getProjectedRecordId();
        } catch (Exception ignore) {
            return null;
        }
    }

    private void ingestRow(JsonNode row, String attendanceId, String now,
                           Map<String, AttPerson> personCache, PageStats stats, int[] budget) {
        AttZkAttendance mirror = toMirror(row, attendanceId, now);
        AttZkAttendance existing = mirrorMapper.selectByAttendanceId(attendanceId);
        String prevWork = existing == null ? null : existing.getWorkAttendanceDate();
        String prevState = existing == null ? null : existing.getProjectState();
        Long prevProjectedId = existing == null ? null : existing.getProjectedRecordId();
        if (existing == null) {
            mirror.setCreateTime(now);
            mirror.setUpdateTime(now);
            mirrorMapper.insert(mirror);
            stats.mirrorNew++;
        } else {
            mirror.setId(existing.getId());
            mirror.setCreateTime(existing.getCreateTime());
            mirror.setUpdateTime(now);
            mirrorMapper.updateFull(mirror);
            stats.mirrorUpdated++;
        }
        project(mirror, prevWork, prevState, prevProjectedId, now, personCache, stats, budget);
    }

    /** 把一行镜像投影到 att_record（幂等） */
    private void project(AttZkAttendance m, String prevWork, String prevState, Long prevProjectedId,
                         String now, Map<String, AttPerson> personCache, PageStats stats, int[] budget) {
        String attendanceId = m.getAttendanceId();
        String rawWork = trimToNull(m.getWorkAttendanceDate());
        Long keepId = prevProjectedId;

        // 0) 人工删除/改时间且外部实际打卡时间未变：尊重人工操作，不复活/不覆盖
        if (prevState != null && sameWorkTime(prevWork, rawWork)) {
            if (STATE_MANUAL_DELETED.equals(prevState)) {
                stats.manualKept++;
                return;
            }
            if (STATE_MANUAL_EDITED.equals(prevState)) {
                stats.manualKept++;
                return;
            }
        }

        // 1) 未打卡（0001-01-01 或空）：原投影记录若存在则按 external_id 精确删除
        if (rawWork == null || rawWork.startsWith("0001-01-01")) {
            AttRecord old = recordMapper.selectByExternalId(attendanceId);
            if (old != null) {
                recordMapper.deleteById(old.getId());
                stats.removed++;
            }
            markProjection(attendanceId, null, STATE_NO_PUNCH, null, now);
            stats.noPunch++;
            return;
        }

        // 2) 时间合法性（非法数据标记 ERROR 并保留原投影，不静默删除）
        LocalDateTime punch = parsePunchTime(rawWork);
        if (punch == null) {
            markProjection(attendanceId, keepId, STATE_ERROR,
                truncate("实际打卡时间格式无法识别: " + rawWork, 200), now);
            stats.error++;
            return;
        }
        if (punch.getYear() <= 2000) {
            markProjection(attendanceId, keepId, STATE_ERROR, "实际打卡时间早于 2000 年，已忽略", now);
            stats.error++;
            return;
        }
        if (punch.isAfter(LocalDateTime.now().plusMinutes(5))) {
            markProjection(attendanceId, keepId, STATE_ERROR, "实际打卡时间晚于当前时间，请检查外部系统时钟", now);
            stats.error++;
            return;
        }

        // 3) 工号匹配（外部 userCode 对应本系统 att_number）
        String userCode = trimToNull(m.getUserCode());
        if (userCode == null) {
            markProjection(attendanceId, keepId, STATE_ERROR, "缺少工号 userCode，无法归属人员", now);
            stats.error++;
            return;
        }
        if (userCode.length() > 64) {
            markProjection(attendanceId, keepId, STATE_ERROR, "工号超过 64 字符，已忽略", now);
            stats.error++;
            return;
        }
        String userName = trimToNull(m.getUserName());
        String deptName = trimToNull(m.getDepartmentName());
        AttPerson person = personCache.get(userCode);
        if (person == null) {
            // 人员匹配治理：显式映射优先于“按考勤号匹配”；映射失效明确报错，不静默改走自动建档
            Long mappedId = mirrorMapper.selectMappedPersonId(userCode);
            if (mappedId != null && mappedId > 0) {
                AttPerson mapped = personService.getById(mappedId);
                if (mapped == null || Integer.valueOf(1).equals(mapped.getDeleted())) {
                    markProjection(attendanceId, keepId, STATE_ERROR,
                        "外部工号已绑定的人员不存在或已删除，请到人员匹配治理解除或重新绑定", now);
                    stats.error++;
                    return;
                }
                person = mapped;
                personCache.put(userCode, person);
            }
        }
        if (person == null) {
            AttPerson found = personService.getByAttNumberAny(userCode);
            if (found != null) {
                if (Integer.valueOf(1).equals(found.getDeleted())) {
                    // 外部同步不自动恢复软删除人员：避免清理掉的错误建档被历史工号静默复活
                    markProjection(attendanceId, keepId, STATE_ERROR,
                        "人员档案已删除，不自动恢复（如需恢复请在人员管理中操作）", now);
                    stats.error++;
                    return;
                }
                person = personService.autoCreateOrUpdate(
                    userName != null ? userName : userCode, userCode, deptName, false);
                if (person == null) {
                    markProjection(attendanceId, keepId, STATE_ERROR, "人员档案建立失败", now);
                    stats.error++;
                    return;
                }
            } else {
                if (budget[0] <= 0) {
                    markProjection(attendanceId, keepId, STATE_ERROR,
                        "本次同步自动建档数量已达上限（" + MAX_AUTO_CREATE_PER_SYNC + "），下轮再试", now);
                    stats.error++;
                    stats.autoCreateBlocked++;
                    return;
                }
                person = personService.createZkPlaceholder(
                    userName != null ? userName : userCode, userCode, deptName);
                if (person == null) {
                    markProjection(attendanceId, keepId, STATE_ERROR, "人员档案建立失败", now);
                    stats.error++;
                    return;
                }
                budget[0]--;
                stats.autoCreated++;
            }
            personCache.put(userCode, person);
        }
        String attNumber = nonBlank(person.getAttNumber()) ? person.getAttNumber() : userCode;
        String displayName = nonBlank(person.getName()) ? person.getName()
            : (userName != null ? userName : userCode);
        String dept = nonBlank(person.getDepartment()) ? person.getDepartment() : deptName;

        // 4) 按本系统当前规则判定 punch_type（与设备/导入同一口径）
        String punchType = judgePunchType(dept, attNumber, punch);
        String rawStatus = buildRawStatus(m);

        AttRecord target = new AttRecord();
        target.setPersonId(person.getId());
        target.setPersonName(displayName);
        target.setAttNumber(attNumber);
        target.setDepartment(dept);
        target.setPunchTime(punch);
        target.setPunchType(punchType);
        target.setRawStatus(rawStatus);
        target.setMachineNo(null);
        target.setCompareMethod(null);
        target.setHasMask(0);
        target.setTemperature(0);
        target.setSource(SOURCE_ZK_API);
        target.setSerialNo(attendanceId);
        target.setExternalId(attendanceId);

        AttRecord existing = recordMapper.selectByExternalId(attendanceId);
        if (existing != null) {
            // 外部改时间/换人后，新键若被其他记录占用：删掉本行旧投影并标记冲突，绝不覆盖其他来源数据
            AttRecord clash = recordMapper.findByPersonTime(attNumber, punch);
            if (clash != null && !Objects.equals(clash.getId(), existing.getId())) {
                recordMapper.deleteById(existing.getId());
                stats.removed++;
                markProjection(attendanceId, null, STATE_CONFLICT,
                    "目标时间已有其他打卡记录 id=" + clash.getId() + " 来源=" + clash.getSource(), now);
                stats.conflict++;
                return;
            }
            target.setId(existing.getId());
            recordMapper.updateExternalProjection(target);
            stats.projectedUpdated++;
            markProjection(attendanceId, existing.getId(), STATE_PROJECTED, null, now);
            return;
        }

        // 无本行投影：同人同时间若已有别的记录（设备/手工/其他外部行），按重复跳过并留痕
        AttRecord clash = recordMapper.findByPersonTime(attNumber, punch);
        if (clash != null) {
            markProjection(attendanceId, null, STATE_DUPLICATE,
                "同人同时间已有记录 id=" + clash.getId() + " 来源=" + clash.getSource(), now);
            stats.duplicate++;
            return;
        }
        recordMapper.insert(target);
        stats.projectedNew++;
        markProjection(attendanceId, target.getId(), STATE_PROJECTED, null, now);
    }

    private String judgePunchType(String dept, String attNumber, LocalDateTime punch) {
        AttRule rule = ruleEngine.resolveRule(dept, attNumber, punch.toLocalDate());
        List<AttRulePeriod> periods = rule == null
            ? Collections.emptyList() : ruleEngine.getRulePeriods(rule.getId());
        return ruleEngine.judgePunchType(punch, rule, periods);
    }

    private static String buildRawStatus(AttZkAttendance m) {
        String status = nonBlank(m.getAttendanceStatusName()) ? m.getAttendanceStatusName() : m.getAttendanceStatus();
        String type = nonBlank(m.getCheckTypeName()) ? m.getCheckTypeName() : m.getCheckType();
        String s;
        if (nonBlank(status) && nonBlank(type)) s = status + " · " + type;
        else if (nonBlank(status)) s = status;
        else if (nonBlank(type)) s = type;
        else s = null;
        return truncate(s, 100);
    }

    private AttZkAttendance toMirror(JsonNode row, String attendanceId, String now) {
        AttZkAttendance m = new AttZkAttendance();
        m.setAttendanceId(attendanceId);
        m.setUserId(clip(text(row, "userId"), 128));
        m.setUserCode(clip(text(row, "userCode"), 128));
        m.setUserName(clip(text(row, "userName"), 128));
        m.setDepartmentId(clip(text(row, "departmentId"), 128));
        m.setDepartmentName(clip(text(row, "departmentName"), 255));
        m.setAttendanceYearMonth(clip(text(row, "attendanceYearMonth"), 64));
        m.setAttendanceWeek(clip(text(row, "attendanceWeek"), 64));
        m.setAttendanceDate(clip(text(row, "attendanceDate"), 64));
        m.setWorkAttendanceDate(clip(text(row, "workAttendanceDate"), 64));
        m.setCheckType(clip(text(row, "checkType"), 128));
        m.setCheckTypeName(clip(text(row, "checkTypeName"), 128));
        m.setAttendanceStatus(clip(text(row, "attendanceStatus"), 64));
        m.setAttendanceStatusName(clip(text(row, "attendanceStatusName"), 128));
        m.setHandleStatus(clip(text(row, "handleStatus"), 32));
        m.setUpdateMode(clip(text(row, "updateMode"), 32));
        m.setAttendanceTimes(clip(text(row, "attendanceTimes"), 64));
        m.setPunchTimes(clip(text(row, "punchTimes"), 64));
        m.setRemark(clip(text(row, "remark"), 500));
        m.setOrgId(clip(text(row, "orgId"), 128));
        m.setRoleName(clip(text(row, "roleName"), 128));
        m.setRawJson(clipRawJson(row.toString()));
        m.setSyncedAt(now);
        return m;
    }

    /** 原始 JSON 留档：超长时不截成非法串，改写为合法 JSON 摘要（含原长度与前 4096 字符预览） */
    private static String clipRawJson(String raw) {
        if (raw == null) return null;
        if (raw.length() <= RAW_JSON_MAX_LEN) return raw;
        int end = Math.min(raw.length(), RAW_JSON_PREVIEW_LEN);
        if (end > 0 && end < raw.length() && Character.isHighSurrogate(raw.charAt(end - 1))) end--;
        try {
            ObjectNode node = JSON.createObjectNode();
            node.put("_truncated", true);
            node.put("length", raw.length());
            node.put("preview", raw.substring(0, end));
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return "{\"_truncated\":true,\"length\":" + raw.length() + "}";
        }
    }

    private static boolean sameWorkTime(String a, String b) {
        String x = trimToNull(a);
        String y = trimToNull(b);
        if (x == null || y == null) return x == null && y == null;
        LocalDateTime tx = parsePunchTime(x);
        LocalDateTime ty = parsePunchTime(y);
        return tx != null && ty != null ? tx.equals(ty) : x.equals(y);
    }

    /**
     * 清理过期镜像：按最近同步时间保留最近 retentionDays 天（0=不清理），只删 att_zk_attendance，
     * 不删除 att_record 投影记录（历史考勤记录仍按原口径保留）。
     */
    @Transactional
    public int cleanupExpired(int retentionDays) {
        if (retentionDays <= 0) return 0;
        String cutoff = LocalDateTime.now().minusDays(retentionDays).format(TS);
        return mirrorMapper.deleteOlderThan(cutoff);
    }

    /**
     * 显式恢复被人工删除的外部投影：清空 MANUAL_DELETED 标记，下一次同步会重新创建投影记录。
     * 普通同步不会调用本方法，避免人工删除的记录被静默复活；仅由“恢复已删除并重新同步”入口触发。
     */
    @Transactional
    public int resetManualDeleted() {
        return mirrorMapper.resetManualDeleted();
    }

    /** 当前“人工删除后保留”的外部镜像行数，供页面恢复前提示 */
    public int countManualDeleted() {
        return mirrorMapper.countManualDeleted();
    }

    private void markProjection(String attendanceId, Long recordId, String state, String note, String now) {
        mirrorMapper.updateProjection(attendanceId, recordId, state, note, now);
    }

    private void safeMark(String attendanceId, Long recordId, String state, String note, String now) {
        try {
            markProjection(attendanceId, recordId, state, note, now);
        } catch (Exception e) {
            log.warn("更新外部镜像投影状态失败 attendanceId={}: {}", attendanceId, e.getMessage());
        }
    }

    /** 从 JSON 节点取文本字段（缺失/null -> null；数字/布尔转文本） */
    private static String text(JsonNode row, String field) {
        JsonNode v = row.get(field);
        if (v == null || v.isNull()) return null;
        String s = v.asText();
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static LocalDateTime parsePunchTime(String raw) {
        String v = raw.trim().replace('T', ' ');
        int dot = v.indexOf('.');
        if (dot > 0) v = v.substring(0, dot);
        if (v.length() == 16) v = v + ":00";
        try {
            return LocalDateTime.parse(v, TS);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String nowStr() {
        return LocalDateTime.now().format(TS);
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String v = s.trim();
        return v.isEmpty() ? null : v;
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String clip(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}

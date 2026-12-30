package com.att.service;

import com.att.dto.RuleSandboxDTO;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * I6 规则沙盘试算（what-if）。
 * <p>
 * 只做三件事：取人、取当天生效规则、把假设打卡塞进内存算一遍。
 * 不写 att_rule / att_rule_period / att_record，也不写操作日志——
 * "试算不改库"是这个功能的契约，用户才有可能放心把参数往极端里调。
 * <p>
 * 判定必须复用 {@link AttStatusService#simulatePersonDay}（它与日汇总/异常页同源），
 * 不能复用 {@link RuleCoverageService#previewImpact} 里按固化 punch_type 的那套预览逻辑。
 */
@Service
public class RuleSandboxService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    private final AttPersonMapper personMapper;
    private final AttRecordMapper recordMapper;
    private final AttHolidayMapper holidayMapper;
    private final AttRuleEngine ruleEngine;
    private final AttRuleService ruleService;
    private final AttStatusService statusService;

    public RuleSandboxService(AttPersonMapper personMapper, AttRecordMapper recordMapper,
                              AttHolidayMapper holidayMapper, AttRuleEngine ruleEngine,
                              AttRuleService ruleService, AttStatusService statusService) {
        this.personMapper = personMapper;
        this.recordMapper = recordMapper;
        this.holidayMapper = holidayMapper;
        this.ruleEngine = ruleEngine;
        this.ruleService = ruleService;
        this.statusService = statusService;
    }

    /** 载入试算上下文：人员、当天生效规则、时段、真实打卡（供前端预填沙盘） */
    public Map<String, Object> context(String attNumber, String dateText) {
        AttPerson p = requirePerson(attNumber);
        LocalDate date = parseDate(dateText);
        boolean holiday = ruleEngine.isHoliday(date, holidayMapper);
        AttRule rule = ruleEngine.resolveRule(p.getDepartment(), p.getAttNumber(), date);
        List<AttRulePeriod> periods = rule == null ? List.of() : ruleEngine.getRulePeriods(rule.getId());
        List<AttRecord> actual = loadActual(p.getAttNumber(), date);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attNumber", p.getAttNumber());
        out.put("personName", p.getName());
        out.put("department", p.getDepartment());
        out.put("date", date.toString());
        out.put("holiday", holiday);
        out.put("rule", rule);
        out.put("periods", periods);
        out.put("actualCount", actual.size());
        out.put("actualPunches", actual.stream()
            .map(r -> r.getPunchTime().format(TS)).collect(Collectors.toList()));
        return out;
    }

    /** 执行一次 what-if：同一组打卡分别用当前规则与候选规则判定，输出差异 */
    public Map<String, Object> simulate(RuleSandboxDTO dto) {
        if (dto == null) throw new IllegalArgumentException("试算参数不能为空");
        AttPerson p = requirePerson(dto.getAttNumber());
        LocalDate date = parseDate(dto.getDate());
        boolean holiday = ruleEngine.isHoliday(date, holidayMapper);

        List<AttRecord> recs = new ArrayList<>();
        if (dto.isUseActual()) recs.addAll(loadActual(p.getAttNumber(), date));
        if (dto.getPunches() != null) {
            for (String raw : dto.getPunches()) {
                if (raw != null && !raw.isBlank()) recs.add(hypothetical(p, date, raw));
            }
        }
        if (recs.isEmpty()) {
            throw new IllegalArgumentException("请至少填写一个假设打卡时刻，或勾选「叠加当天真实打卡」");
        }
        recs.sort(Comparator.comparing(AttRecord::getPunchTime));

        AttRule currentRule = ruleEngine.resolveRule(p.getDepartment(), p.getAttNumber(), date);
        List<AttRulePeriod> currentPeriods = currentRule == null
            ? List.of() : ruleEngine.getRulePeriods(currentRule.getId());

        // 候选时段来自前端整份回传：只改一个宽限也要把全部时段传回来，
        // 避免出现"前端以为改了 A 时段、后端却从库里取了 B 时段"的隐蔽偏差。
        List<AttRulePeriod> candidatePeriods = currentPeriods;
        if (dto.getCandidatePeriods() != null && !dto.getCandidatePeriods().isEmpty()) {
            candidatePeriods = normalizePeriods(dto.getCandidatePeriods());
            ruleService.validatePeriods(candidatePeriods);
        }
        if (candidatePeriods == null || candidatePeriods.isEmpty()) {
            throw new IllegalArgumentException("候选规则至少要配置一个时段；当前人员当天也没有生效规则可供试算");
        }

        AttRule candidateRule = dto.getCandidateRule();
        if (candidateRule == null) {
            if (currentRule != null) {
                candidateRule = currentRule;
            } else {
                candidateRule = new AttRule();
                candidateRule.setRuleName("沙盘规则（未落库）");
            }
        }

        Map<String, Object> before = statusService.simulatePersonDay(
            p, date, currentRule, currentPeriods, recs, holiday);
        Map<String, Object> after = statusService.simulatePersonDay(
            p, date, candidateRule, candidatePeriods, recs, holiday);
        decorate(before, currentPeriods);
        decorate(after, candidatePeriods);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attNumber", p.getAttNumber());
        out.put("personName", p.getName());
        out.put("department", p.getDepartment());
        out.put("date", date.toString());
        out.put("holiday", holiday);
        out.put("punchSource", dto.isUseActual() ? "真实打卡 + 假设打卡" : "假设打卡");
        out.put("punches", recs.stream()
            .map(r -> r.getPunchTime().format(TS)).collect(Collectors.toList()));
        out.put("before", before);
        out.put("after", after);
        out.put("changes", diff(before, after));
        return out;
    }

    // ==================== 内部工具 ====================

    private AttPerson requirePerson(String attNumber) {
        if (attNumber == null || attNumber.isBlank()) throw new IllegalArgumentException("请选择人员");
        AttPerson p = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getAttNumber, attNumber.trim()));
        if (p == null) throw new IllegalArgumentException("找不到考勤号 " + attNumber + " 对应的人员档案");
        return p;
    }

    private LocalDate parseDate(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("请选择试算日期");
        try {
            return LocalDate.parse(text.trim().length() > 10 ? text.trim().substring(0, 10) : text.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd：" + text);
        }
    }

    private List<AttRecord> loadActual(String attNumber, LocalDate date) {
        List<AttRecord> found = recordMapper.selectByPersonsAndRange(
            List.of(attNumber), date.atStartOfDay(), date.atTime(23, 59, 59));
        if (found == null) return List.of();
        return found.stream()
            .filter(r -> r != null && r.getPunchTime() != null)
            .sorted(Comparator.comparing(AttRecord::getPunchTime))
            .collect(Collectors.toList());
    }

    private AttRecord hypothetical(AttPerson p, LocalDate date, String raw) {
        String s = raw.trim();
        int t = s.indexOf('T');
        if (t > 0) s = s.substring(0, t) + " " + s.substring(t + 1);
        LocalDateTime when;
        try {
            if (s.matches("\\d{1,2}:\\d{2}(:\\d{2})?")) {
                String fixed = s.length() == 5 ? s + ":00" : s;
                when = date.atTime(LocalTime.parse(fixed));
            } else if (s.matches("\\d{4}-\\d{2}-\\d{2} \\d{1,2}:\\d{2}(:\\d{2})?")) {
                String fixed = s.length() == 16 ? s + ":00" : s;
                when = LocalDateTime.parse(fixed, TS);
            } else {
                throw new IllegalArgumentException("打卡时间格式不正确：" + raw
                    + "（支持 09:05 或 2026-12-15 09:05:00）");
            }
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("打卡时间格式不正确：" + raw
                + "（支持 09:05 或 2026-12-15 09:05:00）");
        }
        AttRecord r = new AttRecord();
        r.setAttNumber(p.getAttNumber());
        r.setPersonName(p.getName());
        r.setDepartment(p.getDepartment());
        r.setPunchTime(when);
        r.setSource("SANDBOX");
        return r;
    }

    /** 复制候选时段并强制从 1 连续编号（与保存规则时的口径一致），避免 periodNo 为空时拆箱 NPE */
    private List<AttRulePeriod> normalizePeriods(List<AttRulePeriod> src) {
        List<AttRulePeriod> out = new ArrayList<>();
        int no = 1;
        for (AttRulePeriod s : src) {
            if (s == null) continue;
            AttRulePeriod p = new AttRulePeriod();
            p.setId(s.getId());
            p.setRuleId(s.getRuleId());
            p.setPeriodNo(no++);
            p.setPeriodName(s.getPeriodName());
            p.setInStart(s.getInStart());
            p.setInEnd(s.getInEnd());
            p.setOutStart(s.getOutStart());
            p.setOutEnd(s.getOutEnd());
            p.setNoJudge(s.getNoJudge());
            p.setLateGraceMin(s.getLateGraceMin());
            p.setEarlyGraceMin(s.getEarlyGraceMin());
            p.setLateMatchMaxMin(s.getLateMatchMaxMin());
            p.setEarliestPunch(s.getEarliestPunch());
            out.add(p);
        }
        return out;
    }

    /** 给每个统计点补"为什么是这个状态"，与判定结果同源，不另写一套阈值 */
    private void decorate(Map<String, Object> row, List<AttRulePeriod> periods) {
        Object raw = row.get("points");
        if (!(raw instanceof List<?> list)) return;
        Map<Integer, AttRulePeriod> byNo = new LinkedHashMap<>();
        if (periods != null) {
            for (AttRulePeriod p : periods) byNo.putIfAbsent(p.getPeriodNo(), p);
        }
        boolean holiday = Boolean.TRUE.equals(row.get("holiday"));
        for (Object o : list) {
            if (!(o instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> pt = (Map<String, Object>) o;
            int no = ((Number) pt.get("periodNo")).intValue();
            String kind = String.valueOf(pt.get("kind"));
            String status = String.valueOf(pt.get("status"));
            AttRulePeriod p = byNo.get(no);
            StringBuilder why = new StringBuilder();

            if (holiday) {
                why.append("休息日，不参与判定");
            } else if (p == null) {
                why.append("没有命中任何时段配置，无法判定");
            } else if (pt.get("punchTime") == null) {
                why.append("窗口内没有有效打卡，判缺卡");
            } else if ("IN".equals(kind)) {
                int grace = AttRuleEngine.grace(p, true);
                LocalTime lateLine = p.getInEnd() == null ? null : p.getInEnd().plusMinutes(grace);
                pt.put("lateLine", lateLine);
                pt.put("graceMin", grace);
                why.append("签到窗 ").append(fmt(p.getInStart())).append("–").append(fmt(p.getInEnd()))
                    .append("，迟到线 ").append(fmt(lateLine)).append("（宽限 ").append(grace).append(" 分钟）")
                    .append("，实际 ").append(fmt(pt.get("punchTime")))
                    .append("，判").append(statusText(status));
                if ("LATE".equals(status)) {
                    why.append("，迟到 ").append(num(pt.get("lateMinutes"))).append(" 分钟");
                }
            } else {
                why.append("签退窗 ").append(fmt(p.getOutStart())).append("–").append(fmt(p.getOutEnd()))
                    .append("，实际 ").append(fmt(pt.get("punchTime")))
                    .append("，判").append(statusText(status));
            }
            pt.put("reason", why.toString());
        }
    }

    private List<Map<String, Object>> diff(Map<String, Object> before, Map<String, Object> after) {
        Map<String, Map<String, Object>> b = pointsByKey(before);
        Map<String, Map<String, Object>> a = pointsByKey(after);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : a.entrySet()) {
            Map<String, Object> old = b.get(e.getKey());
            Map<String, Object> now = e.getValue();
            String from = old == null ? "新增" : String.valueOf(old.get("status"));
            String to = String.valueOf(now.get("status"));
            int oldMin = old == null ? 0 : num(old.get("lateMinutes"));
            int nowMin = num(now.get("lateMinutes"));
            boolean punchChanged = old == null
                || !Objects.equals(fmt(old.get("punchTime")), fmt(now.get("punchTime")));
            if (from.equals(to) && oldMin == nowMin && !punchChanged) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("point", now.get("name"));
            m.put("from", from);
            m.put("to", to);
            m.put("fromLateMinutes", oldMin);
            m.put("toLateMinutes", nowMin);
            m.put("fromPunch", fmt(old == null ? null : old.get("punchTime")));
            m.put("toPunch", fmt(now.get("punchTime")));
            m.put("reason", now.get("reason"));
            out.add(m);
        }
        for (Map.Entry<String, Map<String, Object>> e : b.entrySet()) {
            if (a.containsKey(e.getKey())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("point", e.getValue().get("name"));
            m.put("from", String.valueOf(e.getValue().get("status")));
            m.put("to", "移除");
            m.put("fromLateMinutes", num(e.getValue().get("lateMinutes")));
            m.put("toLateMinutes", 0);
            m.put("reason", "候选规则不再配置这个统计点");
            out.add(m);
        }
        return out;
    }

    private Map<String, Map<String, Object>> pointsByKey(Map<String, Object> row) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Object raw = row.get("points");
        if (!(raw instanceof List<?> list)) return out;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> pt = (Map<String, Object>) o;
            out.put(pt.get("periodNo") + "_" + pt.get("kind"), pt);
        }
        return out;
    }

    private static String fmt(Object t) {
        if (t == null) return "—";
        if (t instanceof LocalTime time) return time.format(HM);
        if (t instanceof LocalDateTime time) return time.toLocalTime().format(HM);
        String s = String.valueOf(t);
        return s.length() > 10 ? s.substring(11, 16) : s.substring(0, Math.min(5, s.length()));
    }

    private static int num(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v == null) return 0;
        try { return Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException e) { return 0; }
    }

    private static String statusText(String s) {
        return Map.of("NORMAL", "正常", "LATE", "迟到", "MISSING", "缺卡",
            "REST", "休息", "PENDING", "待打卡").getOrDefault(s, s);
    }
}

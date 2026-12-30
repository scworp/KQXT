package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 规则覆盖面与变更影响面计算（只读）。
 * <p>
 * 解决的问题：规则配置在界面上只有"启用"两个字，管理员无从判断
 * <ul>
 *   <li>这条规则实际管了多少人；</li>
 *   <li>有没有人的考勤处于"没有任何规则"状态（其考勤会全部判缺卡，页面也不提示原因）；</li>
 *   <li>改动时段后，近 30 天历史判定会变成什么样。</li>
 * </ul>
 * 全部为内存模拟，不写任何数据，也不影响实时判定口径。
 */
@Service
public class RuleCoverageService {

    /** 影响面预览最多回溯天数：只作决策参考，不做全量重算 */
    private static final int IMPACT_DAYS = 30;
    /** 单次预览最多模拟人数，防止大单位一次保存卡住界面 */
    private static final int MAX_SIMULATE_PERSONS = 600;
    /** 列表里最多回传的人员明细条数 */
    private static final int MAX_SAMPLE_PERSONS = 200;

    private final AttRuleMapper ruleMapper;
    private final AttPersonMapper personMapper;
    private final AttRecordMapper recordMapper;
    private final AttHolidayMapper holidayMapper;
    private final AttRuleEngine ruleEngine;

    public RuleCoverageService(AttRuleMapper ruleMapper, AttPersonMapper personMapper,
                               AttRecordMapper recordMapper, AttHolidayMapper holidayMapper,
                               AttRuleEngine ruleEngine) {
        this.ruleMapper = ruleMapper;
        this.personMapper = personMapper;
        this.recordMapper = recordMapper;
        this.holidayMapper = holidayMapper;
        this.ruleEngine = ruleEngine;
    }

    // ==================== 覆盖面 ====================

    /**
     * 单条规则的覆盖面：直接范围人数、其中真正以本规则生效的人数、受影响的部门。
     */
    public Map<String, Object> coverage(Long ruleId) {
        AttRule rule = ruleMapper.selectById(ruleId);
        if (rule == null) throw new IllegalArgumentException("规则不存在");
        List<AttRule> allRules = enabledRules();
        List<AttPerson> persons = activePersons();

        List<Map<String, Object>> direct = new ArrayList<>();
        List<Map<String, Object>> shadowed = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (AttPerson p : persons) {
            if (!inScope(rule, p, allRules)) continue;
            Map<String, Object> item = personItem(p);
            AttRule effective = ruleEngine.pick(allRules, p.getDepartment(), p.getAttNumber(), today);
            boolean isEffective = effective != null && rule.getId().equals(effective.getId());
            item.put("effective", isEffective ? 1 : 0);
            if (isEffective) {
                direct.add(item);
            } else {
                // 落在本规则范围内，但被更高优先级的 PERSON/DEPT 规则接管——提示出来，
                // 否则管理员会以为"改了这条规则，这些人就该变"，实际他们根本不走这条
                item.put("shadowedBy", effective == null ? null : effective.getRuleName());
                item.put("shadowedByType", effective == null ? null : effective.getScopeType());
                shadowed.add(item);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ruleId", rule.getId());
        out.put("scopeType", rule.getScopeType());
        out.put("effectiveCount", direct.size());
        out.put("shadowedCount", shadowed.size());
        out.put("departments", direct.stream().map(m -> (String) m.get("department"))
            .filter(java.util.Objects::nonNull).distinct().sorted().collect(Collectors.toList()));
        out.put("persons", direct.size() > MAX_SAMPLE_PERSONS ? direct.subList(0, MAX_SAMPLE_PERSONS) : direct);
        out.put("shadowed", shadowed.size() > MAX_SAMPLE_PERSONS
            ? shadowed.subList(0, MAX_SAMPLE_PERSONS) : shadowed);
        return out;
    }

    /**
     * 全局覆盖概览：谁没有规则兜底。
     * <p>
     * 有人（或除全局外的唯一规则被删/停用）没有任何规则时，其每日考勤会全判缺卡，
     * 而考勤记录页看起来只是"这个人一直缺卡"，很难联想到是规则问题。
     */
    public Map<String, Object> overview() {
        List<AttRule> allRules = enabledRules();
        List<AttPerson> persons = activePersons();
        List<Map<String, Object>> uncovered = new ArrayList<>();
        Map<Long, Integer> perRule = new HashMap<>();
        LocalDate today = LocalDate.now();
        for (AttPerson p : persons) {
            AttRule effective = ruleEngine.pick(allRules, p.getDepartment(), p.getAttNumber(), today);
            if (effective == null) {
                uncovered.add(personItem(p));
            } else {
                perRule.merge(effective.getId(), 1, Integer::sum);
            }
        }
        List<Map<String, Object>> rules = new ArrayList<>();
        for (AttRule r : allRules) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.getId());
            item.put("ruleName", r.getRuleName());
            item.put("scopeType", r.getScopeType());
            item.put("scopeValue", r.getScopeValue());
            item.put("effectiveCount", perRule.getOrDefault(r.getId(), 0));
            rules.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalPersons", persons.size());
        out.put("coveredPersons", persons.size() - uncovered.size());
        out.put("uncoveredCount", uncovered.size());
        out.put("uncovered", uncovered.size() > MAX_SAMPLE_PERSONS
            ? uncovered.subList(0, MAX_SAMPLE_PERSONS) : uncovered);
        out.put("rules", rules);
        return out;
    }

    // ==================== 变更影响面 ====================

    /**
     * 保存前预览：按待保存的规则与时段，模拟近 30 个工作日的历史判定，统计会变动的状态点。
     * <p>
     * 不改任何数据。新建规则时对比的是"这些人当前实际生效的规则"，
     * 编辑规则时对比的是"库里尚未覆盖的旧时段"，两种情况都能给出正确的变化量。
     */
    public Map<String, Object> previewImpact(AttRule rule, List<AttRulePeriod> periods) {
        if (rule == null) throw new IllegalArgumentException("规则内容不能为空");
        List<AttRule> allRules = enabledRules();
        List<AttPerson> persons = activePersons();

        List<AttPerson> targets = new ArrayList<>();
        for (AttPerson p : persons) {
            if (inScope(rule, p, allRules)) targets.add(p);
        }
        boolean truncated = targets.size() > MAX_SIMULATE_PERSONS;
        if (truncated) targets = targets.subList(0, MAX_SIMULATE_PERSONS);

        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(IMPACT_DAYS - 1L);

        Map<String, List<AttRecord>> byPersonDay = new HashMap<>();
        for (AttRecord r : recordMapper.selectByDateRange(start.atStartOfDay(), end.atTime(23, 59, 59))) {
            byPersonDay.computeIfAbsent(r.getAttNumber() + "|" + r.getPunchTime().toLocalDate(), k -> new ArrayList<>())
                .add(r);
        }

        Map<Long, List<AttRulePeriod>> periodCache = new HashMap<>();
        int changedPoints = 0, changedDays = 0, workdays = 0;
        Map<String, Integer> breakdown = new LinkedHashMap<>();
        List<Map<String, Object>> samples = new ArrayList<>();

        for (AttPerson p : targets) {
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                if (ruleEngine.isHoliday(d, holidayMapper)) continue;
                // 新规则在该日尚未生效（如夏季作息自 7/1 起）→ 历史判定不受影响，不算变化
                if (!AttRuleEngine.activeOn(rule, d)) continue;
                workdays++;
                // 编辑同一条规则时 pick 返回这条本身，getRulePeriods 读的仍是库里未覆盖的旧时段，
                // 因此"新 periods vs 旧 periods"的对比成立；新建时 oldRule 是这人当天实际生效的规则。
                AttRule oldRule = ruleEngine.pick(allRules, p.getDepartment(), p.getAttNumber(), d);
                List<AttRulePeriod> oldPeriods = oldRule == null ? List.of()
                    : periodCache.computeIfAbsent(oldRule.getId(), ruleEngine::getRulePeriods);
                List<AttRecord> recs = byPersonDay.getOrDefault(p.getAttNumber() + "|" + d, List.of());
                Map<String, String> before = statusesOf(oldPeriods, recs);
                Map<String, String> after = statusesOf(periods, recs);
                boolean dayChanged = false;
                for (Map.Entry<String, String> e : after.entrySet()) {
                    String old = before.get(e.getKey());
                    if (old == null && "MISSING".equals(e.getValue())) continue; // 新增时段且没打卡：只是多了个缺卡点
                    if (old != null && old.equals(e.getValue())) continue;
                    changedPoints++;
                    dayChanged = true;
                    String key = (old == null ? "新增" : old) + " → " + e.getValue();
                    breakdown.merge(key, 1, Integer::sum);
                    if (samples.size() < 12) {
                        Map<String, Object> s = new LinkedHashMap<>();
                        s.put("attNumber", p.getAttNumber());
                        s.put("personName", p.getName());
                        s.put("date", d.toString());
                        s.put("point", e.getKey());
                        s.put("from", old);
                        s.put("to", e.getValue());
                        samples.add(s);
                    }
                }
                if (dayChanged) changedDays++;
            }
        }

        List<Map<String, Object>> breakdownList = new ArrayList<>();
        breakdown.entrySet().stream()
            .sorted((a, b) -> b.getValue() - a.getValue())
            .forEach(e -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("change", e.getKey());
                m.put("count", e.getValue());
                breakdownList.add(m);
            });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("targetCount", targets.size());
        out.put("truncated", truncated);
        out.put("days", IMPACT_DAYS);
        out.put("workdays", workdays);
        out.put("changedPoints", changedPoints);
        out.put("changedDays", changedDays);
        out.put("breakdown", breakdownList);
        out.put("samples", samples);
        return out;
    }

    // ==================== 范围选择器 ====================

    /**
     * 规则范围的人员候选：按考勤号批量回显（编辑时用），或按关键字搜索（选择时用）。
     */
    public List<Map<String, Object>> scopePersons(String attNumbers, String keyword) {
        List<AttPerson> found;
        if (attNumbers != null && !attNumbers.isBlank()) {
            List<String> numbers = AttRuleEngine.splitScope(attNumbers);
            if (numbers.isEmpty()) return List.of();
            found = personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getDeleted, 0)
                .in(AttPerson::getAttNumber, numbers));
        } else {
            LambdaQueryWrapper<AttPerson> q = new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getDeleted, 0);
            if (keyword != null && !keyword.isBlank()) {
                String k = keyword.trim();
                q.and(w -> w.like(AttPerson::getName, k).or().like(AttPerson::getAttNumber, k));
            }
            q.orderByAsc(AttPerson::getAttNumber).last("LIMIT 20");
            found = personMapper.selectList(q);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (AttPerson p : found) {
            Map<String, Object> m = personItem(p);
            m.put("value", p.getAttNumber());
            m.put("label", p.getName() + "（" + p.getAttNumber() + "）");
            out.add(m);
        }
        return out;
    }

    // ==================== 内部工具 ====================

    private List<AttRule> enabledRules() {
        return ruleMapper.selectList(new LambdaQueryWrapper<AttRule>()
            .eq(AttRule::getEnabled, 1).eq(AttRule::getDeleted, 0));
    }

    private List<AttPerson> activePersons() {
        return personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getDeleted, 0).eq(AttPerson::getStatus, 1));
    }

    private Map<String, Object> personItem(AttPerson p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attNumber", p.getAttNumber());
        m.put("personName", p.getName());
        m.put("department", p.getDepartment());
        return m;
    }

    /** 是否落在规则声明的范围内（不考虑优先级，只看范围本身） */
    private boolean inScope(AttRule rule, AttPerson p, List<AttRule> allRules) {
        String type = rule.getScopeType();
        if ("PERSON".equals(type)) {
            return AttRuleEngine.scopeMatches(rule.getScopeValue(), p.getAttNumber());
        }
        if ("DEPT".equals(type)) {
            return AttRuleEngine.scopeMatches(rule.getScopeValue(), p.getDepartment());
        }
        if ("GLOBAL".equals(type)) {
            // 全局规则只对"没被专属规则直接圈定"的人生效，否则会把专属人群也算进影响面，数字虚高
            for (AttRule r : allRules) {
                if ("PERSON".equals(r.getScopeType())
                    && AttRuleEngine.scopeMatches(r.getScopeValue(), p.getAttNumber())) return false;
                if ("DEPT".equals(r.getScopeType())
                    && AttRuleEngine.scopeMatches(r.getScopeValue(), p.getDepartment())) return false;
            }
            return true;
        }
        return false;
    }

    /** 一套时段在某人某天的状态点集合（键 = periodNo_kind），口径与 AttStatusService 一致 */
    private Map<String, String> statusesOf(List<AttRulePeriod> periods, List<AttRecord> recs) {
        Map<String, String> m = new LinkedHashMap<>();
        if (periods == null) return m;
        int idx = 0;
        for (AttRulePeriod p : periods) {
            idx++;
            if (Integer.valueOf(1).equals(p.getNoJudge())) continue;
            // 预览请求里的时段可能还没落库（periodNo 为空，保存时才由 service 连续编号），
            // 这里按顺序兜底编号，避免拆箱 NPE，也保证与保存后的编号口径一致
            int no = p.getPeriodNo() != null ? p.getPeriodNo() : idx;
            if (p.getInStart() != null && p.getInEnd() != null) {
                LocalDateTime punch = earliest(recs, punchTypeName(no, true));
                m.put(no + "_IN", punch == null ? "MISSING" : ruleEngine.judgeStatus(punch, p, false));
            }
            if (p.getOutStart() != null && p.getOutEnd() != null) {
                LocalDateTime punch = earliest(recs, punchTypeName(no, false));
                m.put(no + "_OUT", punch == null ? "MISSING" : ruleEngine.judgeStatus(punch, p, true));
            }
        }
        return m;
    }

    private LocalDateTime earliest(List<AttRecord> recs, String type) {
        return recs.stream()
            .filter(r -> type.equals(r.getPunchType()))
            .map(AttRecord::getPunchTime)
            .filter(java.util.Objects::nonNull)
            .min(Comparator.naturalOrder())
            .orElse(null);
    }

    private String punchTypeName(int periodNo, boolean isIn) {
        if (periodNo == 1) return isIn ? "MORNING_IN" : "MORNING_OUT";
        return isIn ? "AFTERNOON_IN" : "AFTERNOON_OUT";
    }
}

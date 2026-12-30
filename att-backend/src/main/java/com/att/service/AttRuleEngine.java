package com.att.service;

import com.att.entity.*;
import com.att.mapper.*;
import org.springframework.stereotype.Component;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

/**
 * 考勤规则引擎 —— 核心判定逻辑
 * 基于时间窗判定打卡动作，不依赖设备原始标签
 */
@Component
public class AttRuleEngine {

    private final AttRuleMapper ruleMapper;
    private final AttRulePeriodMapper periodMapper;
    private final AttPersonMapper personMapper;

    public AttRuleEngine(AttRuleMapper ruleMapper, AttRulePeriodMapper periodMapper, AttPersonMapper personMapper) {
        this.ruleMapper = ruleMapper;
        this.periodMapper = periodMapper;
        this.personMapper = personMapper;
    }

    /**
     * 按人员解析"当前生效"规则（等价于传入今天）。
     * 历史日期判定必须用 {@link #resolveRule(String, String, LocalDate)} 传对应日期，
     * 否则夏季/冬季两套作息会被今天的版本口径污染。
     */
    public AttRule resolveRule(String department, String attNumber) {
        return resolveRule(department, attNumber, LocalDate.now());
    }

    /**
     * 按人员与日期解析生效规则，优先级：PERSON专属 > DEPT专属 > GLOBAL 回退。
     * <p>
     * 同一优先级可能并存多条（不同生效区间，如夏季作息/冬季作息）：
     * 取「生效开始日期最晚」的一条；都未设置生效日期时保持历史行为，取 id 最大（最后创建）。
     */
    public AttRule resolveRule(String department, String attNumber, LocalDate date) {
        return pick(listActive(), department, attNumber, date);
    }

    /** 全部启用规则（一次查出，供按天批量解析复用，避免每人每天回表） */
    public java.util.List<AttRule> listActive() {
        return ruleMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttRule>()
                .eq(AttRule::getEnabled, 1)
                .eq(AttRule::getDeleted, 0)
        );
    }

    /** 从已查出的规则集合里解析某人某天的生效规则（纯内存计算） */
    public AttRule pick(java.util.List<AttRule> rules, String department, String attNumber, LocalDate date) {
        if (rules == null || rules.isEmpty()) return null;
        AttRule person = null, dept = null, global = null;
        for (AttRule r : rules) {
            if (!activeOn(r, date)) continue;
            String type = r.getScopeType();
            if ("PERSON".equals(type) && scopeMatches(r.getScopeValue(), attNumber)) {
                person = better(person, r);
            } else if ("DEPT".equals(type) && scopeMatches(r.getScopeValue(), department)) {
                dept = better(dept, r);
            } else if ("GLOBAL".equals(type)) {
                global = better(global, r);
            }
        }
        if (person != null) return person;
        if (dept != null) return dept;
        return global;
    }

    /** 规则在指定日期是否处于生效区间（未设置区间表示始终生效） */
    public static boolean activeOn(AttRule r, LocalDate date) {
        if (r == null) return false;
        if (date == null) return true;
        if (r.getEffectiveFrom() != null && date.isBefore(r.getEffectiveFrom())) return false;
        if (r.getEffectiveTo() != null && date.isAfter(r.getEffectiveTo())) return false;
        return true;
    }

    /** 同优先级择一：生效开始日期更晚者优先（未设置视为最早），同日或都未设置时 id 更大者优先 */
    private static AttRule better(AttRule cur, AttRule cand) {
        if (cur == null) return cand;
        java.time.LocalDate a = cur.getEffectiveFrom();
        java.time.LocalDate b = cand.getEffectiveFrom();
        if (a == null && b != null) return cand;
        if (a != null && b == null) return cur;
        if (a != null && b != null) {
            int c = a.compareTo(b);
            if (c > 0) return cur;
            if (c < 0) return cand;
        }
        return cand.getId() > cur.getId() ? cand : cur;
    }

    /**
     * 适用范围值匹配：支持一条规则挂多个部门/多个考勤号（逗号或分号分隔）。
     * <p>
     * 历史实现是单值 {@code equals}，管理员填多个部门时（如「办公室,财务科」）整条规则静默失效——
     * 页面显示「启用」，实际一个人都匹配不到，且完全没有报错提示。多值匹配即为此修正。
     */
    public static boolean scopeMatches(String scopeValue, String value) {
        if (scopeValue == null || scopeValue.isBlank() || value == null || value.isBlank()) return false;
        if (scopeValue.equals(value)) return true;
        for (String part : scopeValue.split("[,，;；]")) {
            if (part.trim().equals(value)) return true;
        }
        return false;
    }

    /** 适用范围值的拆分与规整（去空白、去重、忽略空项），供保存与改名联动复用 */
    public static java.util.List<String> splitScope(String scopeValue) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (scopeValue == null) return out;
        for (String part : scopeValue.split("[,，;；]")) {
            String v = part.trim();
            if (!v.isEmpty() && !out.contains(v)) out.add(v);
        }
        return out;
    }

    /**
     * 获取规则下的所有时段
     * 按 periodNo 去重保留最早一行，防御历史种子重复数据干扰判定顺序
     */
    public List<AttRulePeriod> getRulePeriods(Long ruleId) {
        List<AttRulePeriod> all = periodMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttRulePeriod>()
                .eq(AttRulePeriod::getRuleId, ruleId)
                .orderByAsc(AttRulePeriod::getPeriodNo)
                .orderByAsc(AttRulePeriod::getId)
        );
        java.util.Map<Integer, AttRulePeriod> distinct = new java.util.LinkedHashMap<>();
        for (AttRulePeriod p : all) distinct.putIfAbsent(p.getPeriodNo(), p);
        return new java.util.ArrayList<>(distinct.values());
    }

    /**
     * 根据打卡时间判定考勤动作
     * 返回: MORNING_IN / AFTERNOON_IN / AFTERNOON_OUT / MORNING_OUT / AFTERNOON_EARLY_OUT / null
     */
    public String judgePunchType(LocalDateTime punchTime, AttRule rule, List<AttRulePeriod> periods) {
        if (rule == null || periods == null || periods.isEmpty()) return null;
        LocalTime time = punchTime.toLocalTime();

        for (AttRulePeriod p : periods) {
            // 匹配上班签到窗
            if (p.getInStart() != null && p.getInEnd() != null) {
                if (!time.isBefore(p.getInStart()) && !time.isAfter(p.getInEnd())) {
                    return punchTypeName(p.getPeriodNo(), true);
                }
            }
            // 匹配下班签退窗
            if (p.getOutStart() != null && p.getOutEnd() != null) {
                if (!time.isBefore(p.getOutStart()) && !time.isAfter(p.getOutEnd())) {
                    return punchTypeName(p.getPeriodNo(), false);
                }
            }
        }
        // 早到归入首个签到时段：规则里的 in_start 是"签到窗起点"，不是"最早允许打卡时间"。
        // 若 06:30 到岗打卡被判为 null，该记录既不进任何统计点，又会让此人显示"缺卡"——语义相反。
        // 此处把"早于首个签到窗起点、但不早于可配置下限"的打卡归为该时段签到（状态由 judgeStatus 判 NORMAL）。
        // 下限默认 04:00（可用 earliest_punch 调整），用于拦截设备时钟错乱产生的凌晨脏数据。
        AttRulePeriod firstIn = null;
        for (AttRulePeriod p : periods) {
            if (p.getInStart() != null && p.getInEnd() != null
                && (firstIn == null || p.getInStart().isBefore(firstIn.getInStart()))) {
                firstIn = p;
            }
        }
        if (firstIn != null && time.isBefore(firstIn.getInStart())) {
            int low = earliestPunch(firstIn);
            LocalTime lowTime = LocalTime.of(low / 60, low % 60);
            if (!time.isBefore(lowTime)) {
                return punchTypeName(firstIn.getPeriodNo(), true);
            }
        }
        // 当日最后一个有效窗口结束时间：签退窗用 outEnd，签到窗用 inEnd+补匹配上限。
        // 原实现签到窗兜底用 inEnd，导致迟到补匹配分支永远走不到（打卡在 dayEnd 处就被 return null）；
        // 上午有签退窗时 outEnd 较晚掩盖了该问题，仅签到窗的规则（如弹性上班）会暴露。
        int tSec = time.toSecondOfDay();
        int dayEndSec = -1;
        for (AttRulePeriod p : periods) {
            if (p.getOutEnd() != null) {
                dayEndSec = Math.max(dayEndSec, p.getOutEnd().toSecondOfDay());
            } else if (p.getInEnd() != null) {
                dayEndSec = Math.max(dayEndSec, p.getInEnd().toSecondOfDay() + lateMatchMax(p) * 60);
            }
        }
        if (dayEndSec >= 0 && tSec > dayEndSec) {
            // 加班/跨日等窗口外打卡不参与考勤判定，避免被误判为"下午迟到签到"
            return null;
        }
        // 迟到补匹配：签到截止后、且在可配置上限内的打卡，仍归为该时段签到（由 judgeStatus 判 LATE）。
        // 上限取「下一时段起点」与「截止+lateMatchMaxMin」的较小值，避免中午打卡被算成上午迟到。
        // 超出上限的打卡不归类（null），不参与任何判定，避免脏数据/加班打卡污染统计点。
        for (int i = 0; i < periods.size(); i++) {
            AttRulePeriod p = periods.get(i);
            if (p.getInEnd() != null) {
                int inEndSec = p.getInEnd().toSecondOfDay();
                int nextInStartSec = LocalTime.MAX.toSecondOfDay();
                if (i + 1 < periods.size() && periods.get(i + 1).getInStart() != null) {
                    nextInStartSec = periods.get(i + 1).getInStart().toSecondOfDay();
                }
                int matchEndSec = Math.min(inEndSec + lateMatchMax(p) * 60, nextInStartSec);
                if (tSec > inEndSec && tSec <= matchEndSec) {
                    return punchTypeName(p.getPeriodNo(), true);
                }
            }
        }
        return null;
    }

    private String punchTypeName(int periodNo, boolean isIn) {
        if (periodNo == 1) {
            return isIn ? "MORNING_IN" : "MORNING_OUT";
        } else {
            return isIn ? "AFTERNOON_IN" : "AFTERNOON_OUT";
        }
    }

    // ===== 可配置缓冲的默认值与读取（null/负数/越界均回落默认）=====
    private static final int DEFAULT_EARLIEST_PUNCH = 240;   // 04:00
    private static final int DEFAULT_LATE_MATCH_MAX = 120;   // 签到截止后最多 120 分钟仍归本时段

    /** 迟到宽限分钟数（null/负数回落 0，上限 240）。白名单覆盖判定等处复用，保持口径一致 */
    public static int grace(AttRulePeriod p, boolean late) {
        Integer v = late ? p.getLateGraceMin() : p.getEarlyGraceMin();
        return (v == null || v < 0) ? 0 : Math.min(v, 240); // 宽限最多 4 小时，防误配
    }

    private static int lateMatchMax(AttRulePeriod p) {
        Integer v = p.getLateMatchMaxMin();
        return (v == null || v <= 0) ? DEFAULT_LATE_MATCH_MAX : Math.min(v, 720); // 最多 12 小时
    }

    private static int earliestPunch(AttRulePeriod p) {
        Integer v = p.getEarliestPunch();
        return (v == null || v < 0 || v > 1439) ? DEFAULT_EARLIEST_PUNCH : v;
    }

    /**
     * 判定打卡状态：NORMAL / LATE / MISSING
     * EARLY 状态已取消：窗口外的打卡不参与判定，因此不存在"提前下班打卡"这一依据；
     * 没有下班卡的情形统一由 AttStatusService 记为缺卡（MISSING），不用窗口外卡去推断。
     */
    public String judgeStatus(LocalDateTime punchTime, AttRulePeriod period, boolean isOut) {
        if (period == null) return "MISSING";
        if (Integer.valueOf(1).equals(period.getNoJudge())) return "NORMAL"; // 免打时段直接正常

        // 下班打卡：窗口内（>=下班起）一律正常；窗口外卡不参与判定。
        if (isOut) return "NORMAL";

        // 上班打卡：晚于「上班截止 + 迟到宽限」才算迟到；宽限内仍算正常
        LocalTime time = punchTime.toLocalTime();
        if (period.getInEnd() != null) {
            LocalTime lateLine = period.getInEnd().plusMinutes(grace(period, true));
            if (time.isAfter(lateLine)) return "LATE";
        }
        return "NORMAL";
    }

    /**
     * 判断某天是否为休息日
     * 规则：att_holiday 有记录时以记录为准（WORK=调休上班，不算休息）；
     *       无记录时周六/周日默认休息，无需逐年手工录入
     */
    public boolean isHoliday(LocalDate date, AttHolidayMapper holidayMapper) {
        AttHoliday h = holidayMapper.findByDate(date);
        if (h != null) return !"WORK".equals(h.getType());
        DayOfWeek dow = date.getDayOfWeek();
        return dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
    }
}

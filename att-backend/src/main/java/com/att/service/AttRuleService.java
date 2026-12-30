package com.att.service;

import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalTime;
import java.util.List;

@Service
public class AttRuleService {

    /** 当前判定模型（punchTypeName 只区分 1=上午 / 其余=下午）能正确支撑的时段数上限 */
    private static final int MAX_PERIODS = 2;

    private final AttRuleMapper ruleMapper;
    private final AttRulePeriodMapper periodMapper;

    public AttRuleService(AttRuleMapper ruleMapper, AttRulePeriodMapper periodMapper) {
        this.ruleMapper = ruleMapper;
        this.periodMapper = periodMapper;
    }

    public List<AttRule> listAll() {
        return ruleMapper.selectList(
            new LambdaQueryWrapper<AttRule>()
                .eq(AttRule::getDeleted, 0)
                .orderByDesc(AttRule::getCreateTime)
        );
    }

    public AttRule getById(Long id) {
        return ruleMapper.selectById(id);
    }

    public List<AttRulePeriod> getPeriods(Long ruleId) {
        return periodMapper.selectList(
            new LambdaQueryWrapper<AttRulePeriod>()
                .eq(AttRulePeriod::getRuleId, ruleId)
                .orderByAsc(AttRulePeriod::getPeriodNo)
        );
    }

    /**
     * 保存规则及其时段（新建或更新）。
     * <p>
     * 语义约定（重要）：{@code periods == null} 表示"只修改规则基本信息，不动时段"；
     * 传入非 null 列表（含空列表）才覆盖时段。
     * 历史实现无条件先删光时段，一旦调用方未回传时段，规则即变成"没有任何时段"，
     * 该规则覆盖的所有人 {@link AttRuleEngine#judgePunchType} 全部返回 null，
     * 表现为"全员缺卡"，且界面上看不出异常。
     */
    @Transactional
    public boolean saveRuleWithPeriods(AttRule rule, List<AttRulePeriod> periods) {
        validateRule(rule);
        // 新建时必须带时段：没有时段的规则会让 judgePunchType 恒返回 null，
        // 其覆盖范围内所有人当天都无法判定动作（全员缺卡），且界面上完全看不出原因
        if (rule.getId() == null && (periods == null || periods.isEmpty())) {
            throw new IllegalArgumentException("新建规则必须至少配置一个时段，否则该规则覆盖的人员将无法进行考勤判定");
        }
        if (periods != null) validatePeriods(periods);

        if (rule.getId() == null) {
            if (rule.getVersion() == null) rule.setVersion(1);
            if (rule.getDeleted() == null) rule.setDeleted(0);
            ruleMapper.insert(rule);
        } else {
            AttRule old = ruleMapper.selectById(rule.getId());
            if (old == null || Integer.valueOf(1).equals(old.getDeleted())) {
                throw new IllegalArgumentException("规则不存在或已删除: " + rule.getId());
            }
            // 每次修改递增版本号，日汇总记录的 rule_version 才有追溯意义
            int oldVer = old.getVersion() != null ? old.getVersion() : 0;
            rule.setVersion(oldVer + 1);
            // 必须用显式 set（含 null 值）：updateById 默认 NOT_NULL 策略会跳过 null 字段，
            // 导致「清空生效日期」和「DEPT 改 GLOBAL 时清掉 scopeValue」两种合法操作保存后静默失效——
            // 接口照样返回 200、前端提示成功，库里却留着旧值。
            ruleMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttRule>()
                .eq(AttRule::getId, rule.getId())
                .set(AttRule::getRuleName, rule.getRuleName())
                .set(AttRule::getScopeType, rule.getScopeType())
                .set(AttRule::getScopeValue, rule.getScopeValue())
                .set(AttRule::getEnabled, rule.getEnabled())
                .set(AttRule::getVersion, rule.getVersion())
                .set(AttRule::getEffectiveFrom, rule.getEffectiveFrom())
                .set(AttRule::getEffectiveTo, rule.getEffectiveTo()));
            if (periods != null) {
                periodMapper.delete(new LambdaQueryWrapper<AttRulePeriod>()
                    .eq(AttRulePeriod::getRuleId, rule.getId()));
            }
        }

        if (periods != null) {
            int no = 1;
            for (AttRulePeriod p : periods) {
                p.setId(null);
                // 强制从 1 连续编号：punchType 仅区分"1=上午 / 非1=下午"，
                // 若前端删掉中间时段留下 periodNo=3，会与 2 共用 AFTERNOON_* 判定，
                // 两个时段抢同一个 punchType，其中一个永远匹配不到记录而恒定缺卡。
                p.setPeriodNo(no++);
                p.setRuleId(rule.getId());
                periodMapper.insert(p);
            }
        }
        return true;
    }

    public boolean delete(Long id) {
        AttRule r = ruleMapper.selectById(id);
        if (r == null || Integer.valueOf(1).equals(r.getDeleted())) {
            throw new IllegalArgumentException("规则不存在或已删除");
        }
        // 唯一启用的全局规则是所有人的兜底：删掉后未被 PERSON/DEPT 覆盖的人全部判缺卡，
        // 且页面不会显示任何"规则缺失"，看起来就像全员旷工。此处硬拦，改为提示先建替代规则。
        if ("GLOBAL".equals(r.getScopeType()) && Integer.valueOf(1).equals(r.getEnabled())) {
            Long others = ruleMapper.selectCount(new LambdaQueryWrapper<AttRule>()
                .eq(AttRule::getScopeType, "GLOBAL")
                .eq(AttRule::getEnabled, 1)
                .eq(AttRule::getDeleted, 0)
                .ne(AttRule::getId, id));
            if (others == null || others == 0) {
                throw new IllegalArgumentException(
                    "这是当前唯一启用的全局规则。删除后所有未被专属规则覆盖的人员将全部判为缺卡，且界面不会提示原因。"
                        + "请先新建一条全局规则再删除本条。");
            }
        }
        AttRule upd = new AttRule();
        upd.setId(id);
        upd.setDeleted(1);
        upd.setEnabled(0);
        ruleMapper.updateById(upd);
        periodMapper.delete(new LambdaQueryWrapper<AttRulePeriod>()
            .eq(AttRulePeriod::getRuleId, id));
        return true;
    }

    /** 启用/停用。停用唯一全局规则同样会让兜底人群全部缺卡，故与删除同口径拦截 */
    public boolean setEnabled(Long id, boolean enabled) {
        AttRule r = ruleMapper.selectById(id);
        if (r == null || Integer.valueOf(1).equals(r.getDeleted())) {
            throw new IllegalArgumentException("规则不存在或已删除");
        }
        if (!enabled && "GLOBAL".equals(r.getScopeType())) {
            Long others = ruleMapper.selectCount(new LambdaQueryWrapper<AttRule>()
                .eq(AttRule::getScopeType, "GLOBAL")
                .eq(AttRule::getEnabled, 1)
                .eq(AttRule::getDeleted, 0)
                .ne(AttRule::getId, id));
            if (others == null || others == 0) {
                throw new IllegalArgumentException(
                    "这是当前唯一启用的全局规则，停用后未被专属规则覆盖的人员将全部判为缺卡。请先启用另一条全局规则。");
            }
        }
        AttRule upd = new AttRule();
        upd.setId(id);
        upd.setEnabled(enabled ? 1 : 0);
        ruleMapper.updateById(upd);
        return true;
    }

    // ==================== 校验 ====================

    private void validateGrace(Integer v, String label, int max) {
        if (v != null && (v < 0 || v > max)) {
            throw new IllegalArgumentException(label + "须在 0-" + max + " 分钟之间");
        }
    }

    private void validateRule(AttRule rule) {
        if (rule == null) throw new IllegalArgumentException("规则内容不能为空");
        if (rule.getRuleName() == null || rule.getRuleName().isBlank()) {
            throw new IllegalArgumentException("规则名称不能为空");
        }
        String scopeType = rule.getScopeType();
        if (scopeType == null || scopeType.isBlank()) {
            throw new IllegalArgumentException("适用范围不能为空");
        }
        if (!"GLOBAL".equals(scopeType) && !"DEPT".equals(scopeType) && !"PERSON".equals(scopeType)) {
            throw new IllegalArgumentException("适用范围只能是 GLOBAL / DEPT / PERSON");
        }
        if ("GLOBAL".equals(scopeType)) {
            // 全局规则不应带作用值，否则 resolveRule 的匹配逻辑会产生歧义
            rule.setScopeValue(null);
        } else {
            // 支持多部门/多人员：统一规整为逗号分隔，去空白去重；空项直接判错，
            // 否则会存成「办公室,,财务科」这类含空项的值，匹配结果难以预料
            List<String> values = AttRuleEngine.splitScope(rule.getScopeValue());
            if (values.isEmpty()) {
                throw new IllegalArgumentException("适用范围为部门/人员时，至少要选择一个部门或考勤号码");
            }
            if (values.size() > 200) {
                throw new IllegalArgumentException("单条规则最多绑定 200 个部门/人员，更多人员请使用部门规则");
            }
            rule.setScopeValue(String.join(",", values));
        }
        if (rule.getEffectiveFrom() != null && rule.getEffectiveTo() != null
            && rule.getEffectiveTo().isBefore(rule.getEffectiveFrom())) {
            throw new IllegalArgumentException("生效结束日期不能早于开始日期");
        }
    }

    /** 供规则沙盘复用同一套时段校验；传入的时段会被规整（补 noJudge、校验后不改时间窗） */
    public void validatePeriods(List<AttRulePeriod> periods) {
        if (periods.isEmpty()) {
            throw new IllegalArgumentException("至少需要配置一个时段；如需删除全部时段，请直接删除该规则");
        }
        if (periods.size() > MAX_PERIODS) {
            throw new IllegalArgumentException(
                "当前判定模型最多支持 " + MAX_PERIODS + " 个时段（上午/下午）。"
                    + "如需三班倒，请为对应人员分别建立 PERSON 规则，或联系管理员扩展判定模型。");
        }
        for (int i = 0; i < periods.size(); i++) {
            AttRulePeriod p = periods.get(i);
            String tag = "第" + (i + 1) + "个时段";
            boolean hasIn = p.getInStart() != null || p.getInEnd() != null;
            boolean hasOut = p.getOutStart() != null || p.getOutEnd() != null;
            if (!hasIn && !hasOut) {
                throw new IllegalArgumentException(tag + "未配置任何时间窗");
            }
            if (hasIn && (p.getInStart() == null || p.getInEnd() == null)) {
                throw new IllegalArgumentException(tag + "上班签到窗需同时填写开始与结束时间");
            }
            if (hasOut && (p.getOutStart() == null || p.getOutEnd() == null)) {
                throw new IllegalArgumentException(tag + "下班签退窗需同时填写开始与结束时间");
            }
            if (hasIn && !p.getInStart().isBefore(p.getInEnd())) {
                throw new IllegalArgumentException(tag + "上班签到开始时间必须早于结束时间");
            }
            if (hasOut && !p.getOutStart().isBefore(p.getOutEnd())) {
                throw new IllegalArgumentException(tag + "下班签退开始时间必须早于结束时间");
            }
            if (hasIn && hasOut && p.getOutStart().isBefore(p.getInEnd())) {
                throw new IllegalArgumentException(tag + "下班签退开始时间不能早于上班签到结束时间");
            }
            // 可配置缓冲：null 视为不配置（引擎按默认值处理），配置了则限制合理区间
            validateGrace(p.getLateGraceMin(), tag + "迟到宽限", 240);
            validateGrace(p.getEarlyGraceMin(), tag + "下班宽限（历史兼容）", 240);
            validateGrace(p.getLateMatchMaxMin(), tag + "迟到补匹配上限", 720);
            if (p.getEarliestPunch() != null) {
                int e = p.getEarliestPunch();
                if (e < 0 || e > 1439) throw new IllegalArgumentException(tag + "早到下限须在 00:00-23:59 之间（分钟）");
            }
            if (p.getNoJudge() == null) p.setNoJudge(0);
        }
        // 相邻时段不得重叠，否则同一时刻可能命中两个时段，判定结果取决于遍历顺序。
        // 前段取最晚窗口终点（有签退窗用 outEnd，否则 inEnd）；后段取最早窗口起点
        // （签到/签退窗取较早者，二者可只配其一）。原实现只看后段 inStart，
        // 后段只配签退窗时 inStart=null 导致整段校验被跳过——重叠配置可保存且判定乱序。
        for (int i = 1; i < periods.size(); i++) {
            AttRulePeriod prev = periods.get(i - 1);
            AttRulePeriod cur = periods.get(i);
            LocalTime prevEnd = prev.getOutEnd() != null ? prev.getOutEnd() : prev.getInEnd();
            LocalTime curStart = null;
            if (cur.getInStart() != null) curStart = cur.getInStart();
            if (cur.getOutStart() != null && (curStart == null || cur.getOutStart().isBefore(curStart))) {
                curStart = cur.getOutStart();
            }
            if (prevEnd != null && curStart != null && curStart.isBefore(prevEnd)) {
                throw new IllegalArgumentException(
                    "第" + i + "时段与第" + (i + 1) + "时段时间重叠（前段结束 " + prevEnd
                        + "，后段开始 " + curStart + "）");
            }
        }
    }
}

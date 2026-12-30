package com.att.dto;

import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import lombok.Data;

import java.util.List;

/**
 * I6 规则沙盘试算入参。
 * <p>
 * 约定：所有内容都只存在于本次请求内存里，服务端不会写 att_rule / att_rule_period / att_record。
 * candidateRule/candidatePeriods 为 null 时表示「沿用当天实际生效的规则」，
 * 只改迟到宽限等参数时由前端把整份时段回传，避免再维护一套"局部覆盖"的口径。
 */
@Data
public class RuleSandboxDTO {
    /** 考勤号（必填，规则按该人员所属部门/本人解析） */
    private String attNumber;
    /** 日期 yyyy-MM-dd（必填，按当天生效的规则版本判定） */
    private String date;
    /**
     * 假设打卡时刻，支持 HH:mm、HH:mm:ss、yyyy-MM-dd HH:mm(:ss)。
     * 日期部分缺省时自动套用上面的 date。
     */
    private List<String> punches;
    /** true=在假设打卡之外叠加当天真实打卡（便于"真实数据 + 新规则"对比） */
    private boolean useActual;
    /** 候选规则；null=使用当前生效规则 */
    private AttRule candidateRule;
    /** 候选时段；null=使用当前规则的时段 */
    private List<AttRulePeriod> candidatePeriods;
}

package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalTime;

@Data
@TableName("att_rule_period")
public class AttRulePeriod {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long ruleId;          // 关联 att_rule.id
    private Integer periodNo;     // 时段序号 1=上午 2=下午 ...
    private String periodName;    // 时段名称
    private LocalTime inStart;    // 上班签到起
    private LocalTime inEnd;      // 上班签到止（迟到截止）
    private LocalTime outStart;   // 下班签退起
    private LocalTime outEnd;     // 下班签退止
    private Integer noJudge;      // 1=只记录不判定 0=正常判定

    // ===== 可配置缓冲（分钟，null/0 表示不启用）=====
    private Integer lateGraceMin;      // 迟到宽限：签到截止后可再晚 N 分钟仍算正常
    /** @deprecated 该判定已取消（窗口外打卡不参与判定），此字段保留仅为兼容历史数据，前端表单与判定均不再使用 */
    @Deprecated
    private Integer earlyGraceMin;     // 历史兼容字段：签退开始前 N 分钟打卡仍算正常
    private Integer lateMatchMaxMin;   // 迟到补匹配上限：签到截止后最多 N 分钟内打卡仍归本时段（超出不归类）
    private Integer earliestPunch;     // 早到下限：允许的最早打卡时刻(分钟,0-1439)，早于此视为脏数据；null=默认240(04:00)
}

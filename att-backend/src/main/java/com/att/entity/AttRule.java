package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("att_rule")
public class AttRule {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String ruleName;       // 规则名称
    private String scopeType;      // 适用范围: GLOBAL / DEPT / PERSON
    private String scopeValue;     // 适用值（全局为空，部门为部门名，人员为考勤号码）
    private Integer enabled;       // 1启用 0停用
    private Integer version;       // 版本号
    /**
     * 生效开始日期 / 结束日期（null = 不限）。
     * <p>
     * 用于「同一范围、不同时期作息」：如夏季 14:30 上班、冬季 14:00 上班。
     * 历史判定按当天命中的版本计算，改作息不再篡改历史。
     */
    private java.time.LocalDate effectiveFrom;
    private java.time.LocalDate effectiveTo;
    private Integer deleted;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}

package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("att_daily")
public class AttDaily {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long personId;
    private String personName;
    private String attNumber;
    private String department;
    private LocalDate date;
    // 各时段状态，逗号分隔，如: NORMAL,LATE,MISSING
    private String morningStatus;   // 上午状态
    private String afternoonStatus;  // 下午状态
    private Integer lateCount;       // 迟到次数
    private Integer earlyCount;      // 历史兼容字段（恒 0，界面与导出不再展示）
    private Integer missingCount;    // 缺卡次数
    private Integer ruleVersion;     // 规则版本号
    private Integer handled;         // 是否已处置 0=待处置 1=已处置
    private String handleType;       // CORRECT=补卡 EXEMPT=免责 CONFIRM=确认异常
    private String handleRemark;     // 处置原因
    private LocalDateTime handleTime;
    /** 本次处置的引用号：与 att_status_fix.handle_ref 对应，撤销时按此精确回滚修正记录 */
    private String handleRef;
    private LocalDateTime createTime;
}

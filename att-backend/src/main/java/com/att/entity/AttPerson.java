package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("att_person")
public class AttPerson {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String name;          // 姓名
    private String attNumber;      // 考勤号码（设备分配）
    private String department;      // 部门
    private Integer status;        // 1启用 0停用（停用+leave_date=离职）
    private Integer deleted;       // 逻辑删除
    private String source;         // 建档来源：ZK_SYNC=外部考勤同步自动占位（手工/设备/导入为空）
    private LocalDate leaveDate;   // 离职日期：离职当天（含）之前仍计入统计，之后不再纳入
    private LocalDate hireDate;    // 入职日期：花名册台账用，不参与考勤判定
    /** 免考勤：1=经领导批准不参与日常打卡考核（不计入应出勤/异常考核，在职身份与人数不变） */
    private Integer attendanceExempt;
    private LocalDate exemptStart; // 免考勤开始日期（含），空=不限
    private LocalDate exemptEnd;   // 免考勤结束日期（含），空=长期
    private String exemptReason;   // 批准依据/备注
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /** 展示字段（不落库）：最后一次打卡时间（白名单人员取最后一次自动生成时间；其他人员取真实打卡，排除 EXEMPT） */
    @TableField(exist = false)
    private LocalDateTime lastPunchTime;
    /** 展示字段（不落库）：距最后一次打卡的自然日数，null=无打卡记录 */
    @TableField(exist = false)
    private Integer lastPunchIdleDays;
}

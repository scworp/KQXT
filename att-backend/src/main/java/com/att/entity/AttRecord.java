package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("att_record")
public class AttRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long personId;        // 关联 att_person.id
    private String personName;    // 姓名（冗余，方便查询）
    private String attNumber;     // 考勤号码（冗余）
    private String department;     // 部门（冗余）
    private LocalDateTime punchTime;  // 打卡时间
    private String punchType;     // 判定后的考勤动作: MORNING_IN / AFTERNOON_IN / AFTERNOON_OUT / MORNING_OUT
    private String rawStatus;     // 设备原始状态: 上班签到 / 下班签退
    private String machineNo;     // 机器号
    private String compareMethod; // 比对方式: 面部 / 指纹
    private Integer hasMask;      // 是否有口罩: 0无 255有
    private Integer temperature;  // 体温
    private String source;        // 来源: DEVICE / AUTO / MANUAL / EXEMPT / SUPPLEMENT / ZK_API
    private String serialNo;      // 原始流水号（设备推送/外部考勤 attendanceId）
    private String externalId;    // 外部系统记录主键（仅 source=ZK_API 的行有值，用于幂等投影更新）
    private String importBatch;   // 导入批次号（手动导入时）
    private String importUser;    // 导入人账号（手动导入时；非超管只能查看/撤销自己上传的批次）
    private LocalDateTime createTime;
}

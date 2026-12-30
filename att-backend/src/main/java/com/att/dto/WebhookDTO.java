package com.att.dto;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class WebhookDTO {
    private String department;     // 部门
    private String name;           // 姓名
    private String attNumber;      // 考勤号码
    private LocalDateTime punchTime; // 日期时间
    private String recordStatus;   // 记录状态（上班签到/下班签退）
    private String machineNo;      // 机器号
    private String sn;             // 设备 SN（D-13：部分推送设备只上报 SN，用于匹配设备并刷新心跳）
    private String compareMethod;  // 比对方式
    private Integer hasMask;       // 是否有口罩
    private Integer temperature;   // 体温
    private String serialNo;       // 流水号
}

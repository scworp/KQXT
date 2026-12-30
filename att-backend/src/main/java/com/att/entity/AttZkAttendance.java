package com.att.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 外部考勤接口镜像行（att_zk_attendance）。
 * <p>
 * 按外部唯一 {@code attendanceId} 幂等 upsert，完整保留接口原始字段（含外部判定状态、handleStatus），
 * 再由 {@code ZkAttendanceProjectionService} 把有效的实际打卡投影到 {@code att_record(source=ZK_API)}。
 * 外部补卡/申诉后同一 attendanceId 的时间与状态会变化，镜像表始终保存最新值。
 */
@Data
@TableName("att_zk_attendance")
public class AttZkAttendance {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String attendanceId;
    private String userId;
    private String userCode;
    private String userName;
    private String departmentId;
    private String departmentName;
    private String attendanceYearMonth;
    private String attendanceWeek;
    private String attendanceDate;
    private String workAttendanceDate;
    private String checkType;
    private String checkTypeName;
    private String attendanceStatus;
    private String attendanceStatusName;
    private String handleStatus;
    private String updateMode;
    private String attendanceTimes;
    private String punchTimes;
    private String remark;
    private String orgId;
    private String roleName;
    private String rawJson;
    private Long projectedRecordId;
    private String projectState;
    private String projectNote;
    private String syncedAt;
    private String createTime;
    private String updateTime;
}

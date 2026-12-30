package com.att.mapper;

import com.att.entity.AttZkAttendance;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 外部考勤镜像表 Mapper。
 * <p>
 * 全量更新与投影状态更新都用显式 SQL：MyBatis-Plus 默认 NOT_NULL 更新策略会跳过 null 字段，
 * 外部字段被清空（如 remark 清除、projected_record_id 置空）时用 updateById 会残留旧值。
 */
public interface AttZkAttendanceMapper extends BaseMapper<AttZkAttendance> {

    @Select("SELECT * FROM att_zk_attendance WHERE attendance_id = #{attendanceId} LIMIT 1")
    AttZkAttendance selectByAttendanceId(@Param("attendanceId") String attendanceId);

    @Update("UPDATE att_zk_attendance SET user_id=#{r.userId}, user_code=#{r.userCode}, " +
        "user_name=#{r.userName}, department_id=#{r.departmentId}, department_name=#{r.departmentName}, " +
        "attendance_year_month=#{r.attendanceYearMonth}, attendance_week=#{r.attendanceWeek}, " +
        "attendance_date=#{r.attendanceDate}, work_attendance_date=#{r.workAttendanceDate}, " +
        "check_type=#{r.checkType}, check_type_name=#{r.checkTypeName}, " +
        "attendance_status=#{r.attendanceStatus}, attendance_status_name=#{r.attendanceStatusName}, " +
        "handle_status=#{r.handleStatus}, update_mode=#{r.updateMode}, " +
        "attendance_times=#{r.attendanceTimes}, punch_times=#{r.punchTimes}, remark=#{r.remark}, " +
        "org_id=#{r.orgId}, role_name=#{r.roleName}, raw_json=#{r.rawJson}, synced_at=#{r.syncedAt}, " +
        "update_time=#{r.updateTime} WHERE attendance_id=#{r.attendanceId}")
    int updateFull(@Param("r") AttZkAttendance r);

    @Update("UPDATE att_zk_attendance SET projected_record_id=#{projectedRecordId}, " +
        "project_state=#{state}, project_note=#{note}, synced_at=#{syncedAt} " +
        "WHERE attendance_id=#{attendanceId}")
    int updateProjection(@Param("attendanceId") String attendanceId,
                         @Param("projectedRecordId") Long projectedRecordId,
                         @Param("state") String state,
                         @Param("note") String note,
                         @Param("syncedAt") String syncedAt);

    /** 按最近同步时间清理过期镜像（只删镜像表，不动 att_record 投影） */
    @org.apache.ibatis.annotations.Delete("DELETE FROM att_zk_attendance WHERE synced_at IS NOT NULL AND synced_at < #{cutoff}")
    int deleteOlderThan(@Param("cutoff") String cutoff);

    /**
     * 恢复被人工删除的外部投影：仅清除 MANUAL_DELETED 标记，让下一次同步重新投影。
     * <p>只用于“删除后重新同步”的显式恢复操作（例如测试数据准确性），不会在普通同步中自动执行。
     */
    @Update("UPDATE att_zk_attendance SET project_state=NULL, project_note=NULL, projected_record_id=NULL " +
        "WHERE project_state='MANUAL_DELETED'")
    int resetManualDeleted();

    /** 当前处于“人工删除后保留”状态的镜像行数（用于恢复前确认提示） */
    @Select("SELECT COUNT(*) FROM att_zk_attendance WHERE project_state='MANUAL_DELETED'")
    int countManualDeleted();

    /** 外部工号显式映射到本系统人员：未匹配 att_number 时优先使用映射 */
    @Select("SELECT person_id FROM att_zk_user_map WHERE external_code=#{code} LIMIT 1")
    Long selectMappedPersonId(@Param("code") String code);

    @Insert("INSERT OR REPLACE INTO att_zk_user_map(external_code, person_id, create_time, update_time) " +
        "VALUES(#{code}, #{personId}, #{now}, #{now})")
    int upsertUserMap(@Param("code") String code, @Param("personId") Long personId, @Param("now") String now);

    @Delete("DELETE FROM att_zk_user_map WHERE external_code=#{code}")
    int deleteUserMap(@Param("code") String code);
}

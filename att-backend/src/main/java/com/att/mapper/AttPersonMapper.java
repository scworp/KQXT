package com.att.mapper;

import com.att.entity.AttPerson;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

public interface AttPersonMapper extends BaseMapper<AttPerson> {

    /**
     * 人员统计（一次聚合查询）：总人员、在职、离职、停用、已删除，以及在职且有打卡记录的人数。
     * <p>
     * 口径与页面状态筛选一致：在职=deleted=0 且 status=1；离职=deleted=0、status=0 且有 leave_date；
     * 停用=deleted=0、status=0 且无 leave_date。
     * 免考勤（exempt）=在职人员中 attendance_exempt=1 且今天落入 [exempt_start, exempt_end]
     * （任一端为空表示不限），口径与 AttStatusService.isExemptOn 完全一致。
     * 实际参与打卡考勤 = 在职人员中至少有一条打卡记录（att_record 任意来源，含白名单自动生成的
     * EXEMPT 视同出勤卡——白名单人员每天正常上班，同样计入）；按考勤号关联（考勤号是
     * 记录/白名单/修正/账号四处联动关联键，且兼容 person_id 为空的历史记录）。
     */
    @Select("<script>" +
        "SELECT COUNT(*) AS total, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 1 THEN 1 ELSE 0 END), 0) AS deleted, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 0 AND p.status = 1 THEN 1 ELSE 0 END), 0) AS active, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 0 AND p.status = 0 AND p.leave_date IS NOT NULL " +
        "AND p.leave_date != '' THEN 1 ELSE 0 END), 0) AS leaved, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 0 AND p.status = 0 " +
        "AND (p.leave_date IS NULL OR p.leave_date = '') THEN 1 ELSE 0 END), 0) AS suspended, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 0 AND p.status = 1 AND p.attendance_exempt = 1 " +
        "AND (p.exempt_start IS NULL OR p.exempt_start = '' OR p.exempt_start &lt;= date('now','localtime')) " +
        "AND (p.exempt_end IS NULL OR p.exempt_end = '' OR p.exempt_end >= date('now','localtime')) " +
        "THEN 1 ELSE 0 END), 0) AS exempt, " +
        "COALESCE(SUM(CASE WHEN p.deleted = 0 AND p.status = 1 AND p.att_number IS NOT NULL " +
        "AND p.att_number != '' AND EXISTS (SELECT 1 FROM att_record r " +
        "WHERE r.att_number = p.att_number) " +
        "THEN 1 ELSE 0 END), 0) AS attended " +
        "FROM att_person p " +
        "<where>" +
        "<choose>" +
        "<when test='unassigned'>AND (p.department IS NULL OR p.department = '')</when>" +
        "<when test='deptNames != null and deptNames.size() > 0'>AND p.department IN " +
        "<foreach collection='deptNames' item='d' open='(' separator=',' close=')'>#{d}</foreach></when>" +
        "</choose>" +
        "</where>" +
        "</script>")
    Map<String, Object> stats(@Param("deptNames") List<String> deptNames, @Param("unassigned") boolean unassigned);

    /**
     * 人员调部门后回写历史打卡记录上的部门快照（2026-12-24 方案 A：记录展示/筛选/导出以档案当前部门为准）。
     * 只改 department 一列，保留打卡事实（时间/类型/来源）不动；按考勤号关联，兼容 person_id 为空的历史记录。
     */
    @Update("UPDATE att_record SET department = #{newDept} " +
        "WHERE att_number = #{attNumber} AND COALESCE(department, '') <> #{newDept}")
    int syncRecordDepartment(@Param("attNumber") String attNumber, @Param("newDept") String newDept);

    /** 人员调部门后回写日汇总（异常处置标记载体）上的部门快照 */
    @Update("UPDATE att_daily SET department = #{newDept} " +
        "WHERE att_number = #{attNumber} AND COALESCE(department, '') <> #{newDept}")
    int syncDailyDepartment(@Param("attNumber") String attNumber, @Param("newDept") String newDept);
}

package com.att.mapper;

import com.att.entity.AttDepartment;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Map;

public interface AttDepartmentMapper extends BaseMapper<AttDepartment> {

    /** 全量部门（按 sort、name 排序），附带直属/含下级在职人数与下级数量（软删除人员不计） */
    @Select("SELECT d.*, " +
            "(SELECT COUNT(*) FROM att_person p WHERE p.department = d.name AND p.deleted = 0) AS memberCount, " +
            "(SELECT COUNT(*) FROM att_department c WHERE c.parent_id = d.id) AS childCount, " +
            "(SELECT COUNT(*) FROM att_person p WHERE p.deleted = 0 AND (p.department = d.name " +
            "OR p.department IN (SELECT c.name FROM att_department c WHERE c.parent_id = d.id))) AS totalMemberCount " +
            "FROM att_department d ORDER BY d.sort, d.name")
    List<AttDepartment> listWithCount();

    /** 指定一级部门下的二级部门（按 sort、name 排序） */
    @Select("SELECT * FROM att_department WHERE parent_id = #{parentId} ORDER BY sort, name")
    List<AttDepartment> listChildren(Long parentId);

    /** 同父级当前最大排序号（新增部门默认排末尾） */
    @Select("SELECT COALESCE(MAX(sort), 0) FROM att_department " +
            "WHERE ((#{parentId} IS NULL AND parent_id IS NULL) OR parent_id = #{parentId})")
    int maxSortOfParent(@Param("parentId") Long parentId);

    /** 同父级部门按当前排序号列出（用于调整排序后连续重编号） */
    @Select("SELECT id, name, sort, parent_id FROM att_department " +
            "WHERE ((#{parentId} IS NULL AND parent_id IS NULL) OR parent_id = #{parentId}) " +
            "ORDER BY sort, id")
    List<AttDepartment> listSiblings(@Param("parentId") Long parentId);

    /** 单独更新部门排序号 */
    @Update("UPDATE att_department SET sort = #{sort} WHERE id = #{id}")
    int updateSort(@Param("id") Long id, @Param("sort") int sort);

    /** 停用一级部门时级联停用其下启用中的二级部门 */
    @Update("UPDATE att_department SET enabled = 0 WHERE parent_id = #{parentId} AND enabled = 1")
    int cascadeDisableChildren(Long parentId);

    /** 部门改名时同步人员档案部门（改名一律同步，2026-12-24 方案 A） */
    @Update("UPDATE att_person SET department = #{newName} WHERE department = #{oldName}")
    int renamePersonDepartment(@Param("oldName") String oldName, @Param("newName") String newName);

    /** 部门改名时同步历史打卡记录的部门快照（否则记录页仍显示旧名，且下拉新名筛不到旧记录） */
    @Update("UPDATE att_record SET department = #{newName} WHERE department = #{oldName}")
    int renameRecordDepartment(@Param("oldName") String oldName, @Param("newName") String newName);

    /** 部门改名时同步日汇总（异常处置标记载体）的部门快照 */
    @Update("UPDATE att_daily SET department = #{newName} WHERE department = #{oldName}")
    int renameDailyDepartment(@Param("oldName") String oldName, @Param("newName") String newName);

    /**
     * 历史记录部门校正预览：记录部门快照与人员档案当前部门的差异分组。
     * 排除档案仍在「数据保留人员」归档部门的人员：归档只是移出考勤统计，不等于调岗，其历史记录应保留原部门。
     */
    @Select("SELECT r.department AS recordDept, p.department AS personDept, COUNT(*) AS cnt " +
            "FROM att_record r JOIN att_person p ON p.id = r.person_id " +
            "WHERE p.deleted = 0 AND r.department IS NOT NULL AND r.department != p.department " +
            "AND COALESCE(TRIM(p.department), '') <> #{archiveDept} " +
            "GROUP BY r.department, p.department ORDER BY cnt DESC")
    List<Map<String, Object>> listFixPreview(@Param("archiveDept") String archiveDept);

    /** 历史记录部门校正执行：记录部门快照对齐到人员档案当前部门（排除归档人员），返回修正条数 */
    @Update("UPDATE att_record SET department = (SELECT department FROM att_person p WHERE p.id = att_record.person_id) " +
            "WHERE person_id IS NOT NULL " +
            "AND COALESCE(department, '') != (SELECT COALESCE(department, '') FROM att_person p WHERE p.id = att_record.person_id) " +
            "AND EXISTS (SELECT 1 FROM att_person p2 WHERE p2.id = att_record.person_id AND p2.deleted = 0 " +
            "AND COALESCE(TRIM(p2.department), '') <> #{archiveDept})")
    int fixRecordDepartments(@Param("archiveDept") String archiveDept);

    /** 历史记录部门校正联动：att_daily 上的部门快照同样对齐（排除归档人员） */
    @Update("UPDATE att_daily SET department = (SELECT department FROM att_person p WHERE p.id = att_daily.person_id) " +
            "WHERE person_id IS NOT NULL " +
            "AND COALESCE(department, '') != (SELECT COALESCE(department, '') FROM att_person p WHERE p.id = att_daily.person_id) " +
            "AND EXISTS (SELECT 1 FROM att_person p2 WHERE p2.id = att_daily.person_id AND p2.deleted = 0 " +
            "AND COALESCE(TRIM(p2.department), '') <> #{archiveDept})")
    int fixDailyDepartments(@Param("archiveDept") String archiveDept);
}

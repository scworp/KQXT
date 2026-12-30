package com.att.mapper;

import com.att.entity.AttRecord;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface AttRecordMapper extends BaseMapper<AttRecord> {

    /**
     * 真实打卡记录（非白名单 EXEMPT）的最大 id。
     * 白名单视同出勤的"同步数据变化"水位：该值大于上次生成时的水位，说明有新的同步/推送/导入数据到达。
     */
    @Select("SELECT COALESCE(MAX(id), 0) FROM att_record WHERE COALESCE(source, '') <> 'EXEMPT'")
    long maxNonExemptId();

    /** 指定日期是否有真实同步打卡（非 EXEMPT）：日终兜底据此判断，避免同步失效时白名单单独冒头 */
    @Select("SELECT COUNT(*) FROM att_record WHERE substr(punch_time, 1, 10) = #{date} AND COALESCE(source, '') <> 'EXEMPT'")
    long countRealByDate(@Param("date") String date);
    // 按姓名+考勤号码+时间去重查询（用于手动导入去重）
    AttRecord findByPersonTime(@Param("attNumber") String attNumber, @Param("punchTime") LocalDateTime punchTime);

    /** 按考勤号批量查询最后一次真实打卡（排除 EXEMPT 白名单补卡），用于非白名单人员列表/花名册 */
    List<Map<String, Object>> selectLastRealPunchByAttNumbers(@Param("attNumbers") java.util.Collection<String> attNumbers);

    /** 按考勤号批量查询最后一次打卡（含 EXEMPT 白名单自动生成卡），用于白名单人员的「最后一次打卡」 */
    List<Map<String, Object>> selectLastPunchByAttNumbers(@Param("attNumbers") java.util.Collection<String> attNumbers);

    /** 按外部记录主键查询投影记录（source=ZK_API 幂等更新入口） */
    AttRecord selectByExternalId(@Param("externalId") String externalId);

    /** 全字段更新外部投影记录（允许把可空字段写回 NULL，与 MyBatis-Plus 默认非空更新区分） */
    int updateExternalProjection(AttRecord record);

    // 按日期范围查询记录
    List<AttRecord> selectByDateRange(@Param("startTime") LocalDateTime startTime, @Param("endTime") LocalDateTime endTime);

    /**
     * 按"人员集合 + 日期范围"批量查询。
     * 用于记录页状态判定：一次取回本页涉及人员在其日期跨度内的全部打卡，
     * 替代原先"每个不同日期查一次全表"的 N+1 模式。
     */
    List<AttRecord> selectByPersonsAndRange(@Param("attNumbers") java.util.Collection<String> attNumbers,
                                            @Param("startTime") LocalDateTime startTime,
                                            @Param("endTime") LocalDateTime endTime);

    // 统计当日出勤人数
    int countTodayPersons(@Param("date") String date);

    // 按部门统计
    List<Map<String, Object>> countByDepartment(@Param("startTime") LocalDateTime startTime, @Param("endTime") LocalDateTime endTime);

    // 查询有数据的日期列表
    List<String> selectDistinctDates();

    /** 按「人员 + 日期」聚合分页——记录页“按天合并”视图（含全天无打卡补行，absent=1） */
    List<Map<String, Object>> selectPersonDayGroups(
            @Param("attNumber") String attNumber,
            @Param("personName") String personName,
            @Param("department") String department,
            @Param("deptNames") List<String> deptNames,
            @Param("punchType") String punchType,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("offset") int offset,
            @Param("size") int size,
            @Param("startDate") String startDate,
            @Param("endDate") String endDate,
            @Param("showDeparted") boolean showDeparted,
            @Param("showExempt") boolean showExempt);

    /**
     * 区间内"没有任何现存人员档案"的打卡人天（考勤号 + 日期去重）。
     * <p>
     * 记录页对已删除人员的历史打卡是保留可见的（历史存档），但他们已不在
     * {@code att_person.deleted=0} 的统计口径里，部门汇总因此不含这些人 —— 两处口径就对不上。
     * 这个查询把差额算出来，让汇总能单列"已删除人员"一组，把矛盾变成可解释的说明。
     * <p>
     * 只算 deleted=1 或完全没有档案的考勤号；已离职但档案仍在的人员（deleted=0）不算，
     * 因为他们离职日之前的日期照常计入汇总，离职日之后的记录页也已隐藏，两边本来就一致。
     */
    List<Map<String, Object>> selectUnarchivedPersonDays(@Param("startTime") LocalDateTime startTime,
                                                         @Param("endTime") LocalDateTime endTime);

    /**
     * 手动导入批次列表（按导入时间倒序）。
     * <p>
     * 批次号只在 {@code manualImport} 写入，故这里列出的都是「可整批撤销」的导入，
     * 不含设备推送/自动补录数据。
     */
    List<Map<String, Object>> selectImportBatches(@Param("limit") int limit,
                                                   @Param("importUser") String importUser);

    /**
     * 某批次的上传人账号（非超管只能查看/撤销/纠正自己上传的批次）。
     * 升级前导入的老批次没有记录上传人 → 返回 null，仅超管可见可撤销。
     */
    String selectImportBatchOwner(@Param("batch") String batch);

    /** 某批次的记录条数（撤销前校验批次是否存在，也用于给用户看影响面） */
    int countByImportBatch(@Param("batch") String batch);

    /** 某批次涉及的考勤号去重数 */
    int countPersonsByImportBatch(@Param("batch") String batch);

    /**
     * 某批次涉及的人天里、还留有手工修正的条数。
     * <p>
     * 撤销**不删**这些修正：请假/外出等登记同样是真实业务，且可能是处置时生成的；
     * 删掉会让「撤销一次误导入」变成「顺手毁掉人工登记」。改为回传给操作者去复核。
     */
    int countFixesForBatch(@Param("batch") String batch);

    /**
     * 撤销导入前清理「只剩本批数据」的日汇总标记。
     * <p>
     * 判定必须放在删除记录之前：先按批次圈定人天，再排除掉仍有其他来源记录的人天。
     * 若该人天还有别的打卡（设备推送、其他批次），处置标记保留——异常可能依然存在。
     */
    int deleteOrphanDailyByBatch(@Param("batch") String batch);

    /** 按批次删除打卡记录（撤销导入的唯一删除入口） */
    int deleteByImportBatch(@Param("batch") String batch);

    /**
     * 导入后自动对账用：窗口内设备推送的原始记录（source=DEVICE）。
     * 时间列已统一为 19 位 "yyyy-MM-dd HH:mm:ss"，按字符串区间比较即可。
     */
    List<AttRecord> selectDeviceRecords(@Param("start") String start, @Param("end") String end);

    /**
     * 异常模式（设备漏采）用：按「日期×机器」聚合出上午时段打卡条数与当日总条数。
     * <p>
     * 只在这里做聚合，不把 30 天全部原始记录读进内存；上午时段固定 06:00–11:00，
     * 与 {@code AttPatternAnalyzer} 的说明一致。machine_no 为空（如免责补录）不参与。
     */
    List<Map<String, Object>> selectMachineDayStats(@Param("start") String start,
                                                    @Param("end") String end);

    /** 聚合后的总行数（用于分页 total，与 selectPersonDayGroups 同口径） */
    long countPersonDayGroups(
            @Param("attNumber") String attNumber,
            @Param("personName") String personName,
            @Param("department") String department,
            @Param("deptNames") List<String> deptNames,
            @Param("punchType") String punchType,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("startDate") String startDate,
            @Param("endDate") String endDate,
            @Param("showDeparted") boolean showDeparted,
            @Param("showExempt") boolean showExempt);
}

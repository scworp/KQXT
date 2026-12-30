package com.att.mapper;

import com.att.entity.AttDaily;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public interface AttDailyMapper extends BaseMapper<AttDaily> {
    List<AttDaily> selectByDate(@Param("date") LocalDate date);
    List<AttDaily> selectByDateRange(@Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);
    List<AttDaily> selectByPersonAndRange(@Param("attNumber") String attNumber, @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);
    int countByStatus(@Param("date") LocalDate date, @Param("status") String status);
    List<Map<String, Object>> summaryByDepartment(@Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);
}

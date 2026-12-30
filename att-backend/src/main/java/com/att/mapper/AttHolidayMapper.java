package com.att.mapper;

import com.att.entity.AttHoliday;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import java.time.LocalDate;

public interface AttHolidayMapper extends BaseMapper<AttHoliday> {
    AttHoliday findByDate(@Param("date") LocalDate date);
}

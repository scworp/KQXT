package com.att.mapper;

import com.att.entity.AttStatusFix;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import java.util.List;

public interface AttStatusFixMapper extends BaseMapper<AttStatusFix> {
    List<AttStatusFix> selectByDates(@Param("dates") List<String> dates);
}

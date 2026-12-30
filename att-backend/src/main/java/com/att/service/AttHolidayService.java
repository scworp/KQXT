package com.att.service;

import com.att.entity.AttHoliday;
import com.att.mapper.AttHolidayMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.util.List;

@Service
public class AttHolidayService {

    private final AttHolidayMapper holidayMapper;

    public AttHolidayService(AttHolidayMapper holidayMapper) {
        this.holidayMapper = holidayMapper;
    }

    public List<AttHoliday> listByMonth(int year, int month) {
        LocalDate start = LocalDate.of(year, month, 1);
        LocalDate end = start.plusMonths(1).minusDays(1);
        return holidayMapper.selectList(
            new LambdaQueryWrapper<AttHoliday>()
                .between(AttHoliday::getDate, start, end)
                .orderByAsc(AttHoliday::getDate)
        );
    }

    public List<AttHoliday> listAll() {
        return holidayMapper.selectList(
            new LambdaQueryWrapper<AttHoliday>().orderByAsc(AttHoliday::getDate)
        );
    }

    public boolean save(AttHoliday h) {
        return holidayMapper.insert(h) > 0;
    }

    public AttHoliday getById(Long id) {
        return holidayMapper.selectById(id);
    }

    public boolean delete(Long id) {
        return holidayMapper.deleteById(id) > 0;
    }
}

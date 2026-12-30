package com.att.service;

import com.att.entity.AttDaily;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.mapper.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 启动补偿日汇总：只补「有打卡、非节假日、无快照」的日期，且幂等 */
class AttDailyServiceCatchUpTest {

    @BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
            new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> entity : List.of(AttDaily.class, AttPerson.class)) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), entity);
        }
    }

    private AttDailyMapper dailyMapper;
    private AttRecordMapper recordMapper;
    private AttPersonMapper personMapper;
    private AttRuleEngine ruleEngine;
    private AttHolidayMapper holidayMapper;
    private AttStatusService statusService;
    private AttDailyService service;

    private void setup() {
        dailyMapper = mock(AttDailyMapper.class);
        recordMapper = mock(AttRecordMapper.class);
        personMapper = mock(AttPersonMapper.class);
        ruleEngine = mock(AttRuleEngine.class);
        holidayMapper = mock(AttHolidayMapper.class);
        statusService = mock(AttStatusService.class);
        service = new AttDailyService(dailyMapper, recordMapper, personMapper, ruleEngine,
            mock(AttRuleMapper.class), mock(AttRulePeriodMapper.class), holidayMapper,
            mock(AttStatusFixMapper.class), statusService);
    }

    @Test
    @DisplayName("有打卡且无快照的非节假日被补算；无打卡日期跳过")
    void catchUpOnlyMissingDates() {
        setup();
        LocalDate today = LocalDate.now();
        LocalDate d1 = today.minusDays(2); // 有打卡、无快照 → 应补算
        LocalDate d2 = today.minusDays(1); // 无打卡 → 跳过

        AttRecord rec = new AttRecord();
        rec.setAttNumber("1001");
        rec.setPersonName("张三");
        rec.setPunchTime(d1.atTime(8, 30));

        when(ruleEngine.isHoliday(any(LocalDate.class), eq(holidayMapper))).thenReturn(false);
        when(recordMapper.selectByDateRange(any(), any())).thenAnswer(inv -> {
            LocalDateTime st = inv.getArgument(0);
            return st.toLocalDate().equals(d1) ? List.of(rec) : List.of();
        });
        when(dailyMapper.selectCount(any())).thenReturn(0L);

        AttPerson p = new AttPerson();
        p.setId(7L);
        p.setName("张三");
        p.setAttNumber("1001");
        p.setDepartment("综合部");
        when(personMapper.selectOne(any())).thenReturn(p);
        when(dailyMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> row = new HashMap<>();
        row.put("morningStatus", "正常");
        row.put("afternoonStatus", "正常");
        row.put("lateCount", 0);
        row.put("earlyCount", 0);
        row.put("missingCount", 0);
        when(statusService.computePersonDay(eq("1001"), any(), any(), eq(d1), any())).thenReturn(row);

        List<LocalDate> fixed = service.catchUpMissingDaily(7);

        assertEquals(List.of(d1), fixed);
        ArgumentCaptor<AttDaily> cap = ArgumentCaptor.forClass(AttDaily.class);
        verify(dailyMapper, times(1)).insert(cap.capture());
        assertEquals(d1, cap.getValue().getDate());
        assertEquals("1001", cap.getValue().getAttNumber());
        // d2 无打卡：不应查询快照或补算
        verify(statusService, never()).computePersonDay(any(), any(), any(), eq(d2), any());
    }

    @Test
    @DisplayName("已有快照或节假日不重复补算；days<=0 直接返回空")
    void skipExistingAndHoliday() {
        setup();
        LocalDate today = LocalDate.now();
        LocalDate d1 = today.minusDays(2); // 节假日
        LocalDate d2 = today.minusDays(1); // 有打卡但已有快照

        when(ruleEngine.isHoliday(any(LocalDate.class), eq(holidayMapper))).thenAnswer(inv -> {
            LocalDate d = inv.getArgument(0);
            return d.equals(d1);
        });
        AttRecord rec = new AttRecord();
        rec.setAttNumber("1001");
        rec.setPunchTime(d2.atTime(9, 0));
        when(recordMapper.selectByDateRange(any(), any())).thenAnswer(inv -> {
            LocalDateTime st = inv.getArgument(0);
            return st.toLocalDate().equals(d2) ? List.of(rec) : List.of();
        });
        when(dailyMapper.selectCount(any())).thenReturn(1L);

        assertTrue(service.catchUpMissingDaily(7).isEmpty());
        verify(dailyMapper, never()).insert(any(AttDaily.class));
        verify(recordMapper, never()).selectByDateRange(
            d1.atStartOfDay(), d1.atTime(23, 59, 59));

        assertTrue(service.catchUpMissingDaily(0).isEmpty());
        assertTrue(service.catchUpMissingDaily(-3).isEmpty());
        verifyNoInteractions(personMapper);
    }
}

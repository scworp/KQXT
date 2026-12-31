package com.att.service;

import com.att.entity.AttHoliday;
import com.att.entity.AttPerson;
import com.att.entity.AttStatusFix;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 外出统计服务装载层口径验证：确定性排序（id 升序）+ 与分母同口径的工作日过滤。
 */
class OutingStatsServiceTest {

    static {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), AttStatusFix.class);
    }

    private static final LocalDate START = LocalDate.of(2026, 12, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 30);
    private static final LocalDate HOLIDAY = LocalDate.of(2026, 12, 7); // 周一，模拟法定节假日

    private static AttStatusFix fix(long id, String date, int periodNo, String kind,
                                    String fixType, String origin) {
        AttStatusFix f = new AttStatusFix();
        f.setId(id);
        f.setAttNumber("A1");
        f.setDate(date);
        f.setPeriod(periodNo + "_" + kind);
        f.setPeriodNo(periodNo);
        f.setKind(kind);
        f.setFixType(fixType);
        f.setRemark("事由" + id);
        f.setFixUser("manager");
        f.setOrigin(origin);
        return f;
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("selectList 按 id 升序：同槽多条不同 fixType 时最早写入者稳定生效，且节假日修正不入分子")
    void deterministicOrderAndWorkdayNumerator() {
        AttStatusFixMapper fixMapper = mock(AttStatusFixMapper.class);
        AttPersonMapper personMapper = mock(AttPersonMapper.class);
        AttHolidayMapper holidayMapper = mock(AttHolidayMapper.class);
        AttStatusService statusService = mock(AttStatusService.class);
        FixMarkVisibilityService visibility = mock(FixMarkVisibilityService.class);
        AttDepartmentService departmentService = mock(AttDepartmentService.class);
        AttRuleEngine ruleEngine = new AttRuleEngine(mock(AttRuleMapper.class),
            mock(AttRulePeriodMapper.class), personMapper);

        AttPerson person = new AttPerson();
        person.setAttNumber("A1");
        person.setName("张三");
        person.setDepartment("税务局");
        person.setStatus(1);
        person.setDeleted(0);
        when(personMapper.selectList(any())).thenReturn(List.of(person));
        when(holidayMapper.findByDate(any())).thenAnswer(inv -> {
            LocalDate d = inv.getArgument(0);
            if (!HOLIDAY.equals(d)) return null;
            AttHoliday h = new AttHoliday();
            h.setDate(d);
            h.setType("HOLIDAY");
            return h;
        });
        Map<String, Object> p1 = new HashMap<>(); p1.put("periodNo", 1);
        Map<String, Object> p2 = new HashMap<>(); p2.put("periodNo", 2);
        when(statusService.pointColumns()).thenReturn(List.of(p1, p2));
        when(visibility.shouldHide(any(), anyBoolean(), any())).thenReturn(false);
        when(visibility.canSeeHidden()).thenReturn(true);

        List<AttStatusFix> dbRows = new ArrayList<>(List.of(
            fix(10L, "2026-12-05", 1, "IN", "外出", AttStatusFix.ORIGIN_BATCH_IMPORT), // 周六
            fix(11L, "2026-12-07", 1, "IN", "出差", AttStatusFix.ORIGIN_BATCH_IMPORT), // 法定节假日
            fix(12L, "2026-12-08", 1, "IN", "外出", AttStatusFix.ORIGIN_RECORD_FIX),   // 工作日，最早
            fix(13L, "2026-12-08", 1, "OUT", "开会", AttStatusFix.ORIGIN_RECORD_FIX)   // 同槽后写入
        ));
        List<String> sqlSegments = new ArrayList<>();
        List<String> sqlParams = new ArrayList<>();
        when(fixMapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttStatusFix> wrapper =
                inv.getArgument(0);
            sqlSegments.add(String.valueOf(wrapper.getSqlSegment()));
            wrapper.getParamNameValuePairs().values().forEach(v -> sqlParams.add(String.valueOf(v)));
            return dbRows;
        });

        OutingStatsService service = new OutingStatsService(fixMapper, personMapper, holidayMapper,
            ruleEngine, statusService, visibility, departmentService);
        Map<String, Object> result = service.compute(START, END, null, false, null, 3, true);

        assertEquals(1, sqlSegments.size());
        String sql = sqlSegments.get(0).toUpperCase();
        assertTrue(sql.contains("ORDER BY ID ASC"), "查询必须按 id 升序保证 putIfAbsent 语义稳定：" + sql);
        assertTrue(sql.contains("ORIGIN <>") && sqlParams.contains(AttStatusFix.ORIGIN_EXCEPTION_HANDLE),
            "异常考勤处置仍须排除：" + sql + " " + sqlParams);
        assertFalse(sql.contains("ORDER BY ID DESC"));

        // 12-05/12-07 非工作日剔除；12-08 同槽两条按 id 升序保留 id=12 的「外出」
        Map<String, Object> ov = (Map<String, Object>) result.get("overview");
        assertEquals(21, ov.get("workdays")); // 22 个工作日 - 12-07 节假日
        assertEquals(1, ov.get("outingSlots"));
        Map<String, Object> typeCounts = (Map<String, Object>) ov.get("typeCounts");
        assertEquals(1, typeCounts.get("外出"));
        assertFalse(typeCounts.containsKey("开会"));
        assertFalse(typeCounts.containsKey("出差"));
        assertEquals(0.0238, ((Number) ov.get("rate")).doubleValue(), 1e-6);
    }
}

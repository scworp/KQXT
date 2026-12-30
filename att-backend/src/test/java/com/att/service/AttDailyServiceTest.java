package com.att.service;

import com.att.dto.HandleDTO;
import com.att.entity.AttDaily;
import com.att.entity.AttPerson;
import com.att.entity.AttStatusFix;
import com.att.mapper.AttDailyMapper;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 异常处置 / 撤销处置的单元测试。
 * <p>
 * 撤销是本批新增能力，核心语义有两条，必须被测试钉住：
 * <ol>
 *   <li>修正记录只能按 handle_ref 精确回滚——请假/外出的手工修正也在同一张表，整片删除会毁真实数据；</li>
 *   <li>清标记必须显式 set null（updateById 会跳过 null，留下上一次的处置方式与备注）。</li>
 * </ol>
 */
class AttDailyServiceTest {

    private static final String ATT = "1001";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 7);

    private AttDailyMapper dailyMapper;
    private AttStatusFixMapper fixMapper;
    private AttPersonMapper personMapper;
    private AttStatusService statusService;
    private AttDailyService service;

    @BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
            new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> entity : List.of(AttDaily.class, AttStatusFix.class, AttPerson.class)) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), entity);
        }
    }

    @BeforeEach
    void setUp() {
        dailyMapper = mock(AttDailyMapper.class);
        fixMapper = mock(AttStatusFixMapper.class);
        personMapper = mock(AttPersonMapper.class);
        statusService = mock(AttStatusService.class);
        service = new AttDailyService(dailyMapper, mock(AttRecordMapper.class), personMapper,
            mock(AttRuleEngine.class), mock(AttRuleMapper.class), mock(AttRulePeriodMapper.class),
            mock(AttHolidayMapper.class), fixMapper, statusService);
    }

    private static AttDaily daily(Integer handled, String type, String ref, String remark) {
        AttDaily d = new AttDaily();
        d.setId(9L);
        d.setAttNumber(ATT);
        d.setPersonName("张三");
        d.setDate(DAY);
        d.setHandled(handled);
        d.setHandleType(type);
        d.setHandleRef(ref);
        d.setHandleRemark(remark);
        d.setHandleTime(java.time.LocalDateTime.of(2026, 12, 7, 10, 0));
        return d;
    }

    @Test
    @DisplayName("撤销补卡：按 handle_ref 精确删除修正，并显式把处置字段全部置空")
    void unhandleRevertsFixesByRefAndClearsFields() {
        when(dailyMapper.selectById(9L)).thenReturn(daily(1, "CORRECT", "H123-abc", "设备故障"));
        when(fixMapper.delete(any())).thenReturn(2);

        Map<String, Object> r = service.unhandleDaily(9L, null, null, "处置错了");

        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(Integer.valueOf(2), r.get("revertedFixes"));
        assertEquals(Boolean.FALSE, r.get("legacy"));
        assertEquals("CORRECT", r.get("previousType"));
        assertEquals("设备故障", r.get("previousRemark"));

        ArgumentCaptor<Wrapper<AttDaily>> cap = ArgumentCaptor.forClass(Wrapper.class);
        verify(dailyMapper).update(isNull(), cap.capture());
        String set = ((LambdaUpdateWrapper<AttDaily>) cap.getValue()).getSqlSet();
        assertTrue(set.contains("handled"), set);
        assertTrue(set.contains("handle_type"), set);
        assertTrue(set.contains("handle_time"), set);
        assertTrue(set.contains("handle_ref"), set);
        // 不是走 updateById（会跳过 null，留下旧方式/备注）
        verify(dailyMapper, never()).updateById(any(AttDaily.class));
    }

    @Test
    @DisplayName("撤销确认异常：只清标记，不碰任何修正记录")
    void unhandleConfirmOnlyClearsFlag() {
        when(dailyMapper.selectById(9L)).thenReturn(daily(1, "CONFIRM", null, null));

        Map<String, Object> r = service.unhandleDaily(9L, null, null, "");

        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(Integer.valueOf(0), r.get("revertedFixes"));
        verify(fixMapper, never()).delete(any());
    }

    @Test
    @DisplayName("升级前的旧处置无引用号：只清标记并标记 legacy，不做模糊删除")
    void unhandleLegacyWithoutRefKeepsFixes() {
        when(dailyMapper.selectById(9L)).thenReturn(daily(1, "CORRECT", null, "旧处置"));

        Map<String, Object> r = service.unhandleDaily(9L, null, null, "");

        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(Boolean.TRUE, r.get("legacy"));
        assertEquals(Integer.valueOf(0), r.get("revertedFixes"));
        // 关键：宁可让用户手工撤销，也不能把同一天的请假/外出修正一起删掉
        verify(fixMapper, never()).delete(any());
    }

    @Test
    @DisplayName("未处置或不存在的记录不允许撤销")
    void unhandleRejectsNotHandledOrMissing() {
        when(dailyMapper.selectById(1L)).thenReturn(null);
        assertEquals(Boolean.FALSE, service.unhandleDaily(1L, null, null, "").get("ok"));

        when(dailyMapper.selectById(9L)).thenReturn(daily(0, null, null, null));
        Map<String, Object> r = service.unhandleDaily(9L, null, null, "");
        assertEquals(Boolean.FALSE, r.get("ok"));
        assertTrue(String.valueOf(r.get("message")).contains("不是已处置"));
        verify(fixMapper, never()).delete(any());
    }

    @Test
    @DisplayName("按 考勤号+日期 撤销（无行ID）同样定位到处置记录")
    void unhandleByAttNumberAndDate() {
        when(dailyMapper.selectOne(any())).thenReturn(daily(1, "CORRECT", "H9-x", null));
        when(fixMapper.delete(any())).thenReturn(1);

        Map<String, Object> r = service.unhandleDaily(null, ATT, DAY.toString(), "重处置");

        assertEquals(Boolean.TRUE, r.get("ok"));
        assertEquals(Integer.valueOf(1), r.get("revertedFixes"));
    }

    @Test
    @DisplayName("处置时写入引用号：修正记录与处置标记使用同一个 ref")
    void handleTagsFixesAndDailyWithSameRef() {
        AttPerson person = new AttPerson();
        person.setId(1L);
        person.setAttNumber(ATT);
        person.setName("张三");
        person.setDepartment("办公室");
        when(personMapper.selectOne(any())).thenReturn(person);
        when(dailyMapper.selectOne(any())).thenReturn(null);
        when(dailyMapper.insert(any(AttDaily.class))).thenReturn(1);
        when(fixMapper.selectOne(any())).thenReturn(null);
        when(fixMapper.insert(any(AttStatusFix.class))).thenReturn(1);
        when(statusService.pointColumns()).thenReturn(List.of(
            Map.of("periodNo", 1), Map.of("periodNo", 2)));

        HandleDTO dto = new HandleDTO();
        dto.setAttNumber(ATT);
        dto.setDate(DAY.toString());
        dto.setType("CORRECT");
        dto.setRemark("设备故障");
        HandleDTO.Point p1 = new HandleDTO.Point();
        p1.setPeriodNo(1);
        p1.setKind("IN");
        HandleDTO.Point p2 = new HandleDTO.Point();
        p2.setPeriodNo(2);
        p2.setKind("OUT");
        dto.setPoints(List.of(p1, p2));

        assertTrue(service.handleDaily(dto, "admin"));

        ArgumentCaptor<AttStatusFix> fixCap = ArgumentCaptor.forClass(AttStatusFix.class);
        verify(fixMapper, times(2)).insert(fixCap.capture());
        ArgumentCaptor<AttDaily> dailyCap = ArgumentCaptor.forClass(AttDaily.class);
        verify(dailyMapper).insert(dailyCap.capture());

        String ref = dailyCap.getValue().getHandleRef();
        assertNotNull(ref);
        assertEquals(1, dailyCap.getValue().getHandled());
        for (AttStatusFix f : fixCap.getAllValues()) {
            assertEquals(ref, f.getHandleRef());
            assertEquals("admin", f.getFixUser());
            assertEquals("设备故障", f.getRemark());
        }
        assertNotNull(dailyCap.getValue().getHandleTime());
    }
}

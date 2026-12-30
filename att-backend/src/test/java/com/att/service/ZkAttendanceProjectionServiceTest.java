package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttZkAttendance;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttZkAttendanceMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 外部考勤镜像/投影服务单测：新记录投影、未打卡删除旧投影、改时间原地更新、冲突不覆盖其他来源、重复跳过。
 */
class ZkAttendanceProjectionServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AttRule stubRule(AttRuleEngine engine, String dept, String attNumber, LocalDate day, String type) {
        AttRule rule = new AttRule();
        rule.setId(1L);
        when(engine.resolveRule(dept, attNumber, day)).thenReturn(rule);
        when(engine.getRulePeriods(1L)).thenReturn(List.of(new AttRulePeriod()));
        when(engine.judgePunchType(any(LocalDateTime.class), eq(rule), anyList())).thenReturn(type);
        return rule;
    }

    private static AttPerson person() {
        AttPerson p = new AttPerson();
        p.setId(7L);
        p.setName("张三");
        p.setAttNumber("U1");
        p.setDepartment("测试部");
        return p;
    }

    private static JsonNode row(String json) throws Exception {
        return JSON.readTree(json);
    }

    @Test
    @DisplayName("新行：镜像入库 + 按本系统规则投影为 source=ZK_API 记录")
    void newValidRowProjectsRecord() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("a1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("U1")).thenReturn(person());
        when(personService.autoCreateOrUpdate("张三", "U1", "测试部", false)).thenReturn(person());
        stubRule(ruleEngine, "测试部", "U1", LocalDate.of(2026, 12, 15), "MORNING_IN");
        when(recordMapper.selectByExternalId("a1")).thenReturn(null);
        when(recordMapper.findByPersonTime("U1", LocalDateTime.of(2026, 12, 15, 8, 30))).thenReturn(null);
        when(recordMapper.insert(any(AttRecord.class))).thenAnswer(inv -> {
            AttRecord r = inv.getArgument(0);
            r.setId(99L);
            return 1;
        });

        JsonNode r = row("{\"attendanceId\":\"a1\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"departmentName\":\"测试部\",\"attendanceYearMonth\":\"2026-12-15 00:00:00\","
            + "\"attendanceDate\":\"2026-12-15 08:00:00\",\"workAttendanceDate\":\"2026-12-15 08:30:00\","
            + "\"checkType\":\"AM_OnDuty\",\"checkTypeName\":\"上午上班\",\"attendanceStatus\":\"Normal\","
            + "\"attendanceStatusName\":\"正常\",\"handleStatus\":1,\"remark\":\"补卡\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getFetched());
        assertEquals(1, stats.getMirrorNew());
        assertEquals(1, stats.getProjectedNew());
        assertEquals(0, stats.getError());

        ArgumentCaptor<AttZkAttendance> mCap = ArgumentCaptor.forClass(AttZkAttendance.class);
        verify(mirrorMapper).insert(mCap.capture());
        AttZkAttendance m = mCap.getValue();
        assertEquals("AM_OnDuty", m.getCheckType());
        assertEquals("正常", m.getAttendanceStatusName());
        assertEquals("1", m.getHandleStatus());
        assertTrue(m.getRawJson().contains("补卡"), "原始 JSON 应完整留档");

        ArgumentCaptor<AttRecord> rCap = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).insert(rCap.capture());
        AttRecord rec = rCap.getValue();
        assertEquals(7L, rec.getPersonId());
        assertEquals("张三", rec.getPersonName());
        assertEquals("U1", rec.getAttNumber());
        assertEquals("测试部", rec.getDepartment());
        assertEquals(LocalDateTime.of(2026, 12, 15, 8, 30), rec.getPunchTime());
        assertEquals("MORNING_IN", rec.getPunchType());
        assertEquals("ZK_API", rec.getSource());
        assertEquals("a1", rec.getExternalId());
        assertEquals("a1", rec.getSerialNo());
        assertTrue(rec.getRawStatus().contains("正常") && rec.getRawStatus().contains("上午上班"));
        assertNull(rec.getMachineNo());
        verify(mirrorMapper).updateProjection(eq("a1"), eq(99L), eq("PROJECTED"), isNull(), anyString());
    }

    @Test
    @DisplayName("未打卡（0001-01-01）：按 external_id 删除原投影，不建人员")
    void noPunchRemovesOldProjection() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        AttZkAttendance existing = new AttZkAttendance();
        existing.setId(5L);
        existing.setAttendanceId("a2");
        existing.setCreateTime("2026-12-14 08:00:00");
        when(mirrorMapper.selectByAttendanceId("a2")).thenReturn(existing);
        when(mirrorMapper.updateFull(any(AttZkAttendance.class))).thenReturn(1);
        AttRecord old = new AttRecord();
        old.setId(77L);
        when(recordMapper.selectByExternalId("a2")).thenReturn(old);

        JsonNode r = row("{\"attendanceId\":\"a2\",\"userCode\":\"U2\",\"userName\":\"李四\","
            + "\"workAttendanceDate\":\"0001-01-01 00:00:00\",\"attendanceStatus\":\"NotSigned\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getMirrorUpdated());
        assertEquals(1, stats.getRemoved());
        assertEquals(1, stats.getNoPunch());
        assertEquals(0, stats.getProjectedNew());
        verify(recordMapper).deleteById(77L);
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verifyNoInteractions(personService);
        verify(mirrorMapper).updateProjection(eq("a2"), isNull(), eq("NO_PUNCH"), isNull(), anyString());
    }

    @Test
    @DisplayName("外部改时间：原地更新同一 projection 记录（ID 不变），不新增记录")
    void changedTimeUpdatesInPlace() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        AttZkAttendance existingMirror = new AttZkAttendance();
        existingMirror.setId(6L);
        existingMirror.setAttendanceId("a3");
        existingMirror.setCreateTime("2026-12-14 08:00:00");
        when(mirrorMapper.selectByAttendanceId("a3")).thenReturn(existingMirror);
        when(mirrorMapper.updateFull(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("U1")).thenReturn(person());
        when(personService.autoCreateOrUpdate("张三", "U1", "测试部", false)).thenReturn(person());
        stubRule(ruleEngine, "测试部", "U1", LocalDate.of(2026, 12, 15), "MORNING_IN");
        AttRecord existingRec = new AttRecord();
        existingRec.setId(55L);
        existingRec.setExternalId("a3");
        when(recordMapper.selectByExternalId("a3")).thenReturn(existingRec);
        when(recordMapper.findByPersonTime("U1", LocalDateTime.of(2026, 12, 15, 9, 0))).thenReturn(null);
        when(recordMapper.updateExternalProjection(any(AttRecord.class))).thenReturn(1);

        JsonNode r = row("{\"attendanceId\":\"a3\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"departmentName\":\"测试部\",\"workAttendanceDate\":\"2026-12-15 09:00:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getProjectedUpdated());
        assertEquals(0, stats.getProjectedNew());
        assertEquals(0, stats.getRemoved());
        ArgumentCaptor<AttRecord> cap = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).updateExternalProjection(cap.capture());
        assertEquals(55L, cap.getValue().getId());
        assertEquals("a3", cap.getValue().getExternalId());
        assertEquals(LocalDateTime.of(2026, 12, 15, 9, 0), cap.getValue().getPunchTime());
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verify(recordMapper, never()).deleteById(anyLong());
        verify(mirrorMapper).updateProjection(eq("a3"), eq(55L), eq("PROJECTED"), isNull(), anyString());
    }

    @Test
    @DisplayName("改时间后与他人记录冲突：删本行旧投影并标 CONFLICT，不覆盖其他来源")
    void conflictOnUpdateRemovesOwnRecordOnly() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("a4")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("U1")).thenReturn(person());
        when(personService.autoCreateOrUpdate("张三", "U1", "测试部", false)).thenReturn(person());
        stubRule(ruleEngine, "测试部", "U1", LocalDate.of(2026, 12, 15), "MORNING_IN");
        AttRecord existingRec = new AttRecord();
        existingRec.setId(55L);
        existingRec.setExternalId("a4");
        when(recordMapper.selectByExternalId("a4")).thenReturn(existingRec);
        AttRecord clash = new AttRecord();
        clash.setId(66L);
        clash.setSource("DEVICE");
        when(recordMapper.findByPersonTime("U1", LocalDateTime.of(2026, 12, 15, 8, 30))).thenReturn(clash);

        JsonNode r = row("{\"attendanceId\":\"a4\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"departmentName\":\"测试部\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getRemoved());
        assertEquals(1, stats.getConflict());
        verify(recordMapper).deleteById(55L);
        verify(recordMapper, never()).updateExternalProjection(any(AttRecord.class));
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verify(mirrorMapper).updateProjection(eq("a4"), isNull(), eq("CONFLICT"), contains("id=66"), anyString());
    }

    @Test
    @DisplayName("新行与已有设备记录同人同时间：按重复跳过，不插入也不删除其他记录")
    void duplicateNewRowSkipsInsert() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("a5")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("U1")).thenReturn(person());
        when(personService.autoCreateOrUpdate("张三", "U1", "测试部", false)).thenReturn(person());
        stubRule(ruleEngine, "测试部", "U1", LocalDate.of(2026, 12, 15), "MORNING_IN");
        when(recordMapper.selectByExternalId("a5")).thenReturn(null);
        AttRecord clash = new AttRecord();
        clash.setId(88L);
        clash.setSource("DEVICE");
        when(recordMapper.findByPersonTime("U1", LocalDateTime.of(2026, 12, 15, 8, 30))).thenReturn(clash);

        JsonNode r = row("{\"attendanceId\":\"a5\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"departmentName\":\"测试部\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getDuplicate());
        assertEquals(0, stats.getProjectedNew());
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verify(recordMapper, never()).deleteById(anyLong());
        verify(mirrorMapper).updateProjection(eq("a5"), isNull(), eq("DUPLICATE"), contains("id=88"), anyString());
    }

    @Test
    @DisplayName("脏数据：缺 attendanceId 计 invalid；未来时间/缺工号标 ERROR 不建投影")
    void invalidAndErrorRows() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId(anyString())).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        String future = LocalDateTime.now().plusDays(1).format(TS);
        JsonNode noId = row("{\"userCode\":\"U1\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        JsonNode futureRow = row("{\"attendanceId\":\"a6\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"workAttendanceDate\":\"" + future + "\"}");
        JsonNode noUser = row("{\"attendanceId\":\"a7\",\"userName\":\"张三\","
            + "\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(noId, futureRow, noUser));

        assertEquals(3, stats.getFetched());
        assertEquals(1, stats.getInvalid());
        assertEquals(2, stats.getError());
        assertEquals(0, stats.getProjectedNew());
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verifyNoInteractions(personService);
        verify(mirrorMapper).updateProjection(eq("a6"), isNull(), eq("ERROR"), contains("晚于当前时间"), anyString());
        verify(mirrorMapper).updateProjection(eq("a7"), isNull(), eq("ERROR"), contains("userCode"), anyString());
    }

    @Test
    @DisplayName("人工删除/改时间后外部数据未变化：同步保留人工结果，不复活/不改回")
    void manualStatesKeptWhenExternalUnchanged() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        AttZkAttendance deletedMirror = new AttZkAttendance();
        deletedMirror.setId(31L);
        deletedMirror.setAttendanceId("m1");
        deletedMirror.setWorkAttendanceDate("2026-12-15 08:30:00");
        deletedMirror.setProjectState("MANUAL_DELETED");
        when(mirrorMapper.selectByAttendanceId("m1")).thenReturn(deletedMirror);
        when(mirrorMapper.updateFull(any(AttZkAttendance.class))).thenReturn(1);

        AttZkAttendance editedMirror = new AttZkAttendance();
        editedMirror.setId(32L);
        editedMirror.setAttendanceId("m2");
        editedMirror.setWorkAttendanceDate("2026-12-15 09:00:00");
        editedMirror.setProjectState("MANUAL_EDITED");
        editedMirror.setProjectedRecordId(120L);
        when(mirrorMapper.selectByAttendanceId("m2")).thenReturn(editedMirror);

        JsonNode r1 = row("{\"attendanceId\":\"m1\",\"userCode\":\"U1\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        JsonNode r2 = row("{\"attendanceId\":\"m2\",\"userCode\":\"U1\",\"workAttendanceDate\":\"2026-12-15T09:00:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r1, r2));

        assertEquals(2, stats.getManualKept());
        assertEquals(0, stats.getProjectedNew());
        assertEquals(0, stats.getProjectedUpdated());
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verify(recordMapper, never()).updateExternalProjection(any(AttRecord.class));
        verify(recordMapper, never()).deleteById(anyLong());
        verifyNoInteractions(personService);
        verify(mirrorMapper, never()).updateProjection(anyString(), any(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("人员软删除不自动恢复：标记 ERROR 且不调用自动建档")
    void softDeletedPersonNotRestored() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("d1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        AttPerson deleted = person();
        deleted.setDeleted(1);
        when(personService.getByAttNumberAny("U1")).thenReturn(deleted);

        JsonNode r = row("{\"attendanceId\":\"d1\",\"userCode\":\"U1\",\"userName\":\"张三\","
            + "\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getError());
        verify(personService, never()).autoCreateOrUpdate(any(), any(), any(), anyBoolean());
        verify(personService, never()).createZkPlaceholder(any(), any(), any());
        verify(mirrorMapper).updateProjection(eq("d1"), isNull(), eq("ERROR"), contains("不自动恢复"), anyString());
    }

    @Test
    @DisplayName("自动建档预算耗尽：标记 ERROR 并统计 autoCreateBlocked")
    void autoCreateBudgetBlocksNewPlaceholders() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("b1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("NEW1")).thenReturn(null);

        JsonNode r = row("{\"attendanceId\":\"b1\",\"userCode\":\"NEW1\",\"userName\":\"新人\","
            + "\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r), 0);

        assertEquals(1, stats.getAutoCreateBlocked());
        assertEquals(0, stats.getAutoCreated());
        verify(personService, never()).createZkPlaceholder(any(), any(), any());
        verify(mirrorMapper).updateProjection(eq("b1"), isNull(), eq("ERROR"), contains("上限"), anyString());
    }

    @Test
    @DisplayName("自动建档：新工号调用 createZkPlaceholder 并统计 autoCreated")
    void autoCreatePlaceholderNewPerson() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("p1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(personService.getByAttNumberAny("NEW2")).thenReturn(null);
        AttPerson p = person();
        p.setId(77L);
        p.setAttNumber("NEW2");
        p.setName("新人");
        p.setSource("ZK_SYNC");
        when(personService.createZkPlaceholder("新人", "NEW2", "测试部")).thenReturn(p);
        stubRule(ruleEngine, "测试部", "NEW2", LocalDate.of(2026, 12, 15), "MORNING_IN");
        when(recordMapper.selectByExternalId("p1")).thenReturn(null);
        when(recordMapper.findByPersonTime("NEW2", LocalDateTime.of(2026, 12, 15, 8, 30))).thenReturn(null);
        when(recordMapper.insert(any(AttRecord.class))).thenAnswer(inv -> {
            ((AttRecord) inv.getArgument(0)).setId(88L);
            return 1;
        });

        JsonNode r = row("{\"attendanceId\":\"p1\",\"userCode\":\"NEW2\",\"userName\":\"新人\","
            + "\"departmentName\":\"测试部\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r), 10);

        assertEquals(1, stats.getAutoCreated());
        assertEquals(1, stats.getProjectedNew());
        verify(personService).createZkPlaceholder("新人", "NEW2", "测试部");
        verify(mirrorMapper).updateProjection(eq("p1"), eq(88L), eq("PROJECTED"), isNull(), anyString());
    }

    @Test
    @DisplayName("恢复已删除：显式调用 resetManualDeleted 清除人工删除标记")
    void resetManualDeletedDelegatesToMapper() {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);
        when(mirrorMapper.resetManualDeleted()).thenReturn(3);
        when(mirrorMapper.countManualDeleted()).thenReturn(5);

        assertEquals(3, svc.resetManualDeleted());
        assertEquals(5, svc.countManualDeleted());
        verify(mirrorMapper).resetManualDeleted();
        verify(mirrorMapper).countManualDeleted();
    }

    @Test
    @DisplayName("显式人员映射优先：外部工号 EXT9 绑定到 U1 后按 U1 投影，不自动建档")
    void explicitUserMappingOverridesAttNumber() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("map1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(mirrorMapper.selectMappedPersonId("EXT9")).thenReturn(7L);
        when(personService.getById(7L)).thenReturn(person());
        stubRule(ruleEngine, "测试部", "U1", LocalDate.of(2026, 12, 15), "MORNING_IN");
        when(recordMapper.selectByExternalId("map1")).thenReturn(null);
        when(recordMapper.findByPersonTime("U1", LocalDateTime.of(2026, 12, 15, 8, 30))).thenReturn(null);
        when(recordMapper.insert(any(AttRecord.class))).thenAnswer(inv -> {
            ((AttRecord) inv.getArgument(0)).setId(91L);
            return 1;
        });

        JsonNode r = row("{\"attendanceId\":\"map1\",\"userCode\":\"EXT9\",\"userName\":\"外部姓名\","
            + "\"departmentName\":\"外单位\",\"workAttendanceDate\":\"2026-12-15 08:30:00\"}");
        ZkAttendanceProjectionService.PageStats stats = svc.ingestPage(List.of(r));

        assertEquals(1, stats.getProjectedNew());
        assertEquals(0, stats.getAutoCreated());
        verify(personService, never()).createZkPlaceholder(any(), any(), any());
        verify(personService, never()).getByAttNumberAny("EXT9");
        ArgumentCaptor<AttRecord> cap = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).insert(cap.capture());
        assertEquals("U1", cap.getValue().getAttNumber());
        assertEquals("张三", cap.getValue().getPersonName());
        verify(mirrorMapper).updateProjection(eq("map1"), eq(91L), eq("PROJECTED"), isNull(), anyString());
    }

    @Test
    @DisplayName("raw_json 超长截断为合法 JSON 摘要（含长度与预览，不切坏代理对）")
    void longRawJsonTruncatedAsValidJson() throws Exception {
        AttZkAttendanceMapper mirrorMapper = mock(AttZkAttendanceMapper.class);
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonService personService = mock(AttPersonService.class);
        AttRuleEngine ruleEngine = mock(AttRuleEngine.class);
        ZkAttendanceProjectionService svc = new ZkAttendanceProjectionService(
            mirrorMapper, recordMapper, personService, ruleEngine);

        when(mirrorMapper.selectByAttendanceId("big1")).thenReturn(null);
        when(mirrorMapper.insert(any(AttZkAttendance.class))).thenReturn(1);
        when(mirrorMapper.selectByAttendanceId(anyString())).thenReturn(null);
        String big = "X".repeat(70000);
        JsonNode r = row("{\"attendanceId\":\"big1\",\"userCode\":\"U1\",\"workAttendanceDate\":\"0001-01-01 00:00:00\",\"remark\":\"" + big + "\"}");
        svc.ingestPage(List.of(r));

        ArgumentCaptor<AttZkAttendance> cap = ArgumentCaptor.forClass(AttZkAttendance.class);
        verify(mirrorMapper).insert(cap.capture());
        String raw = cap.getValue().getRawJson();
        com.fasterxml.jackson.databind.JsonNode parsed = JSON.readTree(raw);
        assertTrue(parsed.get("_truncated").asBoolean());
        assertTrue(parsed.get("length").asInt() > 70000);
        assertTrue(parsed.get("preview").asText().contains("big1"));
        assertTrue(raw.length() < 10000);
    }
}

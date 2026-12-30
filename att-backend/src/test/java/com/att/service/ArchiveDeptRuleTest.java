package com.att.service;

import com.att.entity.AttPerson;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttUserMapper;
import com.att.mapper.AttWhitelistMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 「数据保留人员」固定部门规则测试（路线 B：转入即自动登记离职，复用既有离职登记口径）。
 * <p>
 * 口径：归入该部门的人员一律 status=0 + 离职日期（用户已填则保留原日期，否则默认当天）；
 * 不随请求把状态改回在职；从该部门移出不自动恢复在职。
 */
class ArchiveDeptRuleTest {

    private static final String ARCHIVE = AttStatusService.ARCHIVE_DEPT;

    private AttPersonMapper personMapper;
    private AttPersonService service;

    @BeforeEach
    void setUp() {
        personMapper = mock(AttPersonMapper.class);
        when(personMapper.insert(any(AttPerson.class))).thenReturn(1);
        when(personMapper.updateById(any(AttPerson.class))).thenReturn(1);
        service = new AttPersonService(personMapper, mock(AttRecordMapper.class),
            mock(AttWhitelistMapper.class), mock(AttStatusFixMapper.class), mock(AttUserMapper.class));
    }

    private AttPerson person(String dept, Integer status, LocalDate leave) {
        AttPerson p = new AttPerson();
        p.setName("张三");
        p.setAttNumber("1001");
        p.setDepartment(dept);
        p.setStatus(status);
        p.setLeaveDate(leave);
        return p;
    }

    @Test
    void 新建归入固定部门自动登记离职且默认当天() {
        AttPerson p = person(ARCHIVE, 1, null);
        AttPersonService.applyArchiveDeptRule(p, null);
        assertEquals(0, p.getStatus());
        assertEquals(LocalDate.now(), p.getLeaveDate());
    }

    @Test
    void 用户已填离职日期时保留原日期() {
        LocalDate given = LocalDate.of(2026, 11, 30);
        AttPerson p = person(ARCHIVE, 1, given);
        AttPersonService.applyArchiveDeptRule(p, null);
        assertEquals(0, p.getStatus());
        assertEquals(given, p.getLeaveDate());
    }

    @Test
    void 非固定部门不改状态也不填离职日期() {
        AttPerson p = person("办公室", 1, null);
        AttPersonService.applyArchiveDeptRule(p, null);
        assertEquals(1, p.getStatus());
        assertNull(p.getLeaveDate());
    }

    @Test
    void 编辑转入固定部门时即使请求在职也强制离职() {
        AttPerson old = person("办公室", 1, null);
        old.setId(5L);
        AttPerson req = person(ARCHIVE, 1, null);
        req.setId(5L);
        AttPersonService.applyArchiveDeptRule(req, old);
        assertEquals(0, req.getStatus());
        assertEquals(LocalDate.now(), req.getLeaveDate());
    }

    @Test
    void 已在固定部门且已登记离职日期时不被请求改回在职() {
        LocalDate oldLeave = LocalDate.of(2026, 10, 1);
        AttPerson old = person(ARCHIVE, 0, oldLeave);
        old.setId(6L);
        AttPerson req = person(ARCHIVE, 1, null);
        req.setId(6L);
        AttPersonService.applyArchiveDeptRule(req, old);
        assertEquals(0, req.getStatus());
        // 不传离职日期时 updateById 跳过 null，库中旧日期保留
        assertNull(req.getLeaveDate());
    }

    @Test
    void 编辑时未传部门但原记录在固定部门仍强制离职() {
        AttPerson old = person(ARCHIVE, 0, null);
        old.setId(7L);
        AttPerson req = person(null, 1, null);
        req.setId(7L);
        AttPersonService.applyArchiveDeptRule(req, old);
        assertEquals(0, req.getStatus());
        assertEquals(LocalDate.now(), req.getLeaveDate());
    }

    @Test
    void 从固定部门移出到普通部门不改动请求状态() {
        AttPerson old = person(ARCHIVE, 0, LocalDate.of(2026, 10, 1));
        old.setId(8L);
        AttPerson req = person("办公室", 0, null);
        req.setId(8L);
        AttPersonService.applyArchiveDeptRule(req, old);
        assertEquals(0, req.getStatus());
        assertNull(req.getLeaveDate());
    }

    @Test
    void save与update写入前套用规则() {
        AttPerson create = person(ARCHIVE, 1, null);
        service.save(create);
        ArgumentCaptor<AttPerson> c1 = ArgumentCaptor.forClass(AttPerson.class);
        verify(personMapper).insert(c1.capture());
        assertEquals(0, c1.getValue().getStatus());
        assertEquals(LocalDate.now(), c1.getValue().getLeaveDate());

        AttPerson old = person("办公室", 1, null);
        old.setId(9L);
        when(personMapper.selectById(9L)).thenReturn(old);
        AttPerson upd = person(ARCHIVE, 1, null);
        upd.setId(9L);
        service.update(upd);
        ArgumentCaptor<AttPerson> c2 = ArgumentCaptor.forClass(AttPerson.class);
        verify(personMapper).updateById(c2.capture());
        assertEquals(0, c2.getValue().getStatus());
        assertEquals(LocalDate.now(), c2.getValue().getLeaveDate());
    }

    @Test
    void 审批状态接口拒绝把固定部门人员改回在职() {
        AttPerson archived = person(ARCHIVE, 0, LocalDate.of(2026, 10, 1));
        archived.setId(10L);
        when(personMapper.selectById(10L)).thenReturn(archived);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> service.toggleStatus(10L, 1, null));
        assertTrue(ex.getMessage().contains(ARCHIVE));
        verify(personMapper, never()).updateById(any(AttPerson.class));
        verify(personMapper, never()).update(any(), any());
    }

    @Test
    void isInArchiveDept识别去空格() {
        assertTrue(AttPersonService.isInArchiveDept(person(" " + ARCHIVE + " ", 0, null)));
        assertFalse(AttPersonService.isInArchiveDept(person("办公室", 1, null)));
        assertFalse(AttPersonService.isInArchiveDept(person(null, 1, null)));
    }
}

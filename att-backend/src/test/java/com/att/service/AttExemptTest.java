package com.att.service;

import com.att.entity.AttPerson;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 免考勤静态判定：区间含首尾、长期、到期自动恢复、不影响在职状态判定 */
class AttExemptTest {

    private static AttPerson p(Integer exempt, String s, String e) {
        AttPerson x = new AttPerson();
        x.setStatus(1);
        x.setAttendanceExempt(exempt);
        if (s != null) x.setExemptStart(LocalDate.parse(s));
        if (e != null) x.setExemptEnd(LocalDate.parse(e));
        return x;
    }

    @Test
    void 未启用免考勤不受区间字段影响() {
        AttPerson a = p(0, "2026-12-01", "2026-12-31");
        assertFalse(AttStatusService.isExemptOn(a, LocalDate.parse("2026-12-15")));
        assertTrue(AttStatusService.activeOnDay(a, LocalDate.parse("2026-12-15")));
        // null 参数安全
        assertFalse(AttStatusService.isExemptOn(null, LocalDate.parse("2026-12-15")));
        assertFalse(AttStatusService.isExemptOn(a, null));
        assertFalse(AttStatusService.activeOnDay(null, LocalDate.parse("2026-12-15")));
    }

    @Test
    void 免考勤区间含首尾_无结束日为长期() {
        AttPerson a = p(1, "2026-12-01", "2026-12-31");
        assertFalse(AttStatusService.isExemptOn(a, LocalDate.parse("2026-11-30")), "开始前不免考勤");
        assertTrue(AttStatusService.isExemptOn(a, LocalDate.parse("2026-12-01")), "开始当日生效");
        assertTrue(AttStatusService.isExemptOn(a, LocalDate.parse("2026-12-31")), "结束当日仍生效");
        assertFalse(AttStatusService.isExemptOn(a, LocalDate.parse("2027-01-01")), "结束次日恢复考核");

        AttPerson longTerm = p(1, "2026-12-01", null);
        assertTrue(AttStatusService.isExemptOn(longTerm, LocalDate.parse("2027-06-30")), "空结束日=长期");
        assertFalse(AttStatusService.isExemptOn(longTerm, LocalDate.parse("2026-11-30")));
    }

    @Test
    void 免考勤期间不计入应出勤且不改变在职状态() {
        AttPerson a = p(1, "2026-12-01", "2026-12-31");
        assertTrue(AttStatusService.activeOnDay(a, LocalDate.parse("2026-11-30")));
        assertFalse(AttStatusService.activeOnDay(a, LocalDate.parse("2026-12-01")), "免考勤期间不计入应出勤");
        assertFalse(AttStatusService.activeOnDay(a, LocalDate.parse("2026-12-31")));
        assertTrue(AttStatusService.activeOnDay(a, LocalDate.parse("2027-01-01")), "到期自动恢复");
        // 在职身份本身不变
        assertEquals(1, a.getStatus());

        // 停用/离职人员原口径不被破坏
        AttPerson off = p(0, null, null);
        off.setStatus(0);
        assertFalse(AttStatusService.activeOnDay(off, LocalDate.parse("2026-12-15")));
        AttPerson left = p(0, null, null);
        left.setStatus(0);
        left.setLeaveDate(LocalDate.parse("2026-12-10"));
        assertTrue(AttStatusService.activeOnDay(left, LocalDate.parse("2026-12-10")));
        assertFalse(AttStatusService.activeOnDay(left, LocalDate.parse("2026-12-11")));
    }
}

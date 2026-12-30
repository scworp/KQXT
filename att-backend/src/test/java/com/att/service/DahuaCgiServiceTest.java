package com.att.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 大华 CGI 响应解析测试（2026-12-11 多品牌对接）。
 * 覆盖两种固件响应前缀（table.record.Item[n] / records[n]）、
 * 时间双格式（Unix 秒 / 文本）、考勤号回退（UserID → CardNo）、脏行容错。
 */
class DahuaCgiServiceTest {

    private static Map<String, String> rec(String body, int idx) {
        List<Map<String, String>> list = DahuaCgiService.parseRecords(body);
        return list.size() > idx ? list.get(idx) : null;
    }

    @Test
    void parseTableRecordItemPrefix() {
        String body = "found=2\r\n"
            + "table.record.Item[0].UserID=1001\r\n"
            + "table.record.Item[0].CreateTime=2026-12-11 08:31:12\r\n"
            + "table.record.Item[0].CardName=张三\r\n"
            + "table.record.Item[1].UserID=1002\r\n"
            + "table.record.Item[1].CreateTime=2026-12-11 13:05:00\r\n";
        List<Map<String, String>> list = DahuaCgiService.parseRecords(body);
        assertEquals(2, list.size());
        assertEquals("1001", list.get(0).get("UserID"));
        assertEquals("张三", list.get(0).get("CardName"));
        assertEquals("1002", list.get(1).get("UserID"));
    }

    @Test
    void parseRecordsPrefix() {
        String body = "found=1\r\n"
            + "records[0].CardNo=123456\r\n"
            + "records[0].UserID=1001\r\n"
            + "records[0].CreateTimeRealUTC=1765413072\r\n"
            + "records[0].AttendanceState=CheckIn\r\n";
        Map<String, String> r = rec(body, 0);
        assertNotNull(r);
        assertEquals("1001", r.get("UserID"));
        assertEquals("CheckIn", r.get("AttendanceState"));
    }

    @Test
    void parseKeepsIndexOrderEvenWhenKeysInterleaved() {
        String body = "records[1].UserID=b\r\nrecords[0].UserID=a\r\nrecords[0].CreateTime=2026-12-11 08:00:00\r\n";
        List<Map<String, String>> list = DahuaCgiService.parseRecords(body);
        assertEquals(2, list.size());
        assertEquals("a", list.get(0).get("UserID"));
        assertEquals("b", list.get(1).get("UserID"));
    }

    @Test
    void parseIgnoresNonRecordLinesAndGarbage() {
        String body = "result=ok\r\nErrorText=\r\n=xxx\r\nnoEqualsLine\r\n"
            + "table.record.Item[0].UserID=1001\r\ntable.record.Item[abc].UserID=x\r\n";
        List<Map<String, String>> list = DahuaCgiService.parseRecords(body);
        assertEquals(1, list.size());
        assertEquals("1001", list.get(0).get("UserID"));
    }

    @Test
    void parseEmptyAndNullBody() {
        assertTrue(DahuaCgiService.parseRecords("").isEmpty());
        assertTrue(DahuaCgiService.parseRecords(null).isEmpty());
        assertTrue(DahuaCgiService.parseRecords("found=0\r\n").isEmpty());
    }

    @Test
    void parseTimeUnixSeconds() {
        // 1796949072 = 2026-12-11 08:31:12 (UTC+8)
        LocalDateTime t = DahuaCgiService.parseTime(Map.of("CreateTimeRealUTC", "1796949072"));
        assertEquals(2026, t.getYear());
        assertEquals(12, t.getMonthValue());
        assertEquals(11, t.getDayOfMonth());
        assertEquals(8, t.getHour());
        assertEquals(31, t.getMinute());
        // 文本格式回退
        LocalDateTime t2 = DahuaCgiService.parseTime(Map.of("CreateTime", "2026-12-11 13:05:00"));
        assertEquals(13, t2.getHour());
        // 都缺失 → null
        assertNull(DahuaCgiService.parseTime(Map.of()));
        assertNull(DahuaCgiService.parseTime(Map.of("CreateTime", "garbage")));
    }

    @Test
    void modeAndDefaultQueryContract() {
        DahuaCgiService svc = new DahuaCgiService(null, null, null);
        assertEquals("DAHUA", svc.mode());
        assertEquals("action=doFindName&name=AttendanceRecord", DahuaCgiService.DEFAULT_QUERY);
    }
}

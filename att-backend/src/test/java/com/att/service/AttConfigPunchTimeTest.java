package com.att.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 打卡时刻按需查看开关（att_config 键 record.punch.time.visible）的读写口径。
 * <p>
 * 关键约定：**默认关闭**（键缺失 / 值为 0 / 为 false 都视为关闭），且每次调用实时读库——
 * 超管在系统设置里一关，下一次点击立刻被拒，不做进程内缓存。
 */
class AttConfigPunchTimeTest {

    private SingleConnectionDataSource dataSource;
    private AttConfigService service;

    @BeforeEach
    void setUp() {
        // 内存库（单一连接复用，表结构不随连接丢失），与生产同一套 SQLite 语法
        dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE att_config (k TEXT PRIMARY KEY, v TEXT, update_time TEXT)");
        jdbc.execute("INSERT INTO att_config (k, v) VALUES ('record.punch.time.visible', '0')");
        service = new AttConfigService(dataSource);
    }

    @AfterEach
    void tearDown() {
        dataSource.destroy();
    }

    @Test
    @DisplayName("配置键名固定为 record.punch.time.visible")
    void keyNameIsStable() {
        assertEquals("record.punch.time.visible", AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE);
    }

    @Test
    @DisplayName("开关默认关闭：种子值 '0' 视为关闭")
    void defaultIsOff() {
        assertFalse(service.punchTimeVisible());
    }

    @Test
    @DisplayName("键缺失时按默认关闭处理（老库未补种子也不会误开放）")
    void missingKeyMeansOff() {
        service.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "");
        assertFalse(service.punchTimeVisible());
    }

    @Test
    @DisplayName("写入 '1'/'true' 生效，写回 '0' 立即失效（实时读库、无缓存）")
    void togglesTakeEffectImmediately() {
        service.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "1");
        assertTrue(service.punchTimeVisible());

        service.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "0");
        assertFalse(service.punchTimeVisible());

        service.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "true");
        assertTrue(service.punchTimeVisible());
    }

    @Test
    @DisplayName("批量写入不影响其它配置键（只动开关这一行）")
    void putAllKeepsOtherKeys() {
        service.put("device.pull.enabled", "0");
        Map<String, String> one = new LinkedHashMap<>();
        one.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, "1");
        assertEquals(1, service.putAll(one));
        assertTrue(service.punchTimeVisible());
        assertEquals("0", service.get("device.pull.enabled", ""));
    }
}

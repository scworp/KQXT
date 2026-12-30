package com.att.service;

import com.att.entity.AttRecord;
import com.att.mapper.AttRecordMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 白名单卡快照/恢复：原样还原、幂等、快照清除、不覆盖已有快照 */
class WhitelistCardRestoreServiceTest {

    @BeforeAll
    static void initTableInfo() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), AttRecord.class);
    }

    /** 用内存 Map 模拟 att_config 键值表：传占位 DataSource 满足构造器，覆盖 get/put 绕过真实 DB */
    static class FakeConfig extends AttConfigService {
        final Map<String, String> store = new HashMap<>();
        FakeConfig() { super(new org.springframework.jdbc.datasource.DriverManagerDataSource()); }
        @Override public String get(String key, String def) {
            String v = store.get(key);
            return v == null || v.isBlank() ? def : v;
        }
        @Override public void put(String key, String value) { store.put(key, value); }
    }

    private AttRecord card(String attNumber, String time, String punchType) {
        AttRecord r = new AttRecord();
        r.setAttNumber(attNumber);
        r.setPunchTime(LocalDateTime.parse(time));
        r.setPunchType(punchType);
        r.setRawStatus("视同出勤（白名单免打卡）");
        r.setSource("EXEMPT");
        r.setPersonName("张三");
        r.setDepartment("办公室");
        r.setMachineNo(null);
        r.setCompareMethod(null);
        r.setHasMask(0);
        r.setTemperature(36);
        r.setPersonId(7L);
        return r;
    }

    @Test
    @DisplayName("删前快照 + 撤销后原样恢复，且清除快照")
    void snapshotAndRestore() {
        FakeConfig cfg = new FakeConfig();
        AttRecordMapper mapper = mock(AttRecordMapper.class);
        List<AttRecord> cards = List.of(card("368", "2026-12-18T08:30:00", "MORNING_IN"),
                                        card("368", "2026-12-18T17:45:00", "AFTERNOON_OUT"));
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(new ArrayList<>(cards));
        when(mapper.findByPersonTime(anyString(), any(LocalDateTime.class))).thenReturn(null);
        when(mapper.insert(any(AttRecord.class))).thenReturn(1);

        WhitelistCardRestoreService svc = new WhitelistCardRestoreService(cfg, mapper);
        String key = WhitelistCardRestoreService.key("368", "2026-12-18");

        assertEquals(2, svc.snapshot("368", "2026-12-18"));
        assertTrue(svc.hasSnapshot("368", "2026-12-18"));
        assertNotNull(cfg.store.get(key));

        int restored = svc.restore("368", "2026-12-18");
        assertEquals(2, restored);
        // 恢复出的卡字段与快照一致（时间/类型/来源/原始状态）
        org.mockito.ArgumentCaptor<AttRecord> cap = org.mockito.ArgumentCaptor.forClass(AttRecord.class);
        verify(mapper, times(2)).insert(cap.capture());
        List<AttRecord> inserted = cap.getAllValues();
        assertEquals("MORNING_IN", inserted.get(0).getPunchType());
        assertEquals(LocalDateTime.parse("2026-12-18T08:30:00"), inserted.get(0).getPunchTime());
        assertEquals("EXEMPT", inserted.get(0).getSource());
        assertEquals("视同出勤（白名单免打卡）", inserted.get(0).getRawStatus());
        assertEquals("办公室", inserted.get(0).getDepartment());
        // 快照已清除（恢复后不留痕）
        assertFalse(svc.hasSnapshot("368", "2026-12-18"));
        // 快照行被置空（get 返回默认值说明已清除）
        assertNull(cfg.get(key, null));
    }

    @Test
    @DisplayName("幂等：已有同时间卡则跳过插入")
    void idempotentRestore() {
        FakeConfig cfg = new FakeConfig();
        AttRecordMapper mapper = mock(AttRecordMapper.class);
        when(mapper.selectList(any(LambdaQueryWrapper.class)))
            .thenReturn(new ArrayList<>(List.of(card("999", "2026-12-17T09:00:00", "MORNING_IN"))));
        // 恢复时该时间已有卡 → 应跳过
        when(mapper.findByPersonTime(anyString(), any(LocalDateTime.class))).thenReturn(card("999", "2026-12-17T09:00:00", "MORNING_IN"));

        WhitelistCardRestoreService svc = new WhitelistCardRestoreService(cfg, mapper);
        svc.snapshot("999", "2026-12-17");
        assertEquals(0, svc.restore("999", "2026-12-17"));
        verify(mapper, never()).insert(any(AttRecord.class));
    }

    @Test
    @DisplayName("二次登记不覆盖已有快照")
    void noOverwrite() {
        FakeConfig cfg = new FakeConfig();
        AttRecordMapper mapper = mock(AttRecordMapper.class);
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(new ArrayList<>(List.of(
            card("111", "2026-12-16T08:00:00", "MORNING_IN"))));
        WhitelistCardRestoreService svc = new WhitelistCardRestoreService(cfg, mapper);
        String key = WhitelistCardRestoreService.key("111", "2026-12-16");
        cfg.put(key, "FIRST_SNAPSHOT");
        svc.snapshot("111", "2026-12-16");
        assertEquals("FIRST_SNAPSHOT", cfg.get(key, null));
    }
}

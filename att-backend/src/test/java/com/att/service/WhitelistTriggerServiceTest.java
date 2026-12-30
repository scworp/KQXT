package com.att.service;

import com.att.mapper.AttRecordMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 白名单同步触发：水位按批次推进，周期兜底不再空转抢跑，批次完成时刻作为窗口闸门。
 */
class WhitelistTriggerServiceTest {

    private AttWhitelistService whitelistService;
    private AttRecordMapper recordMapper;
    private AttConfigService configService;
    private TaskRunService taskRunService;
    private WhitelistTriggerService svc;

    @BeforeEach
    void setUp() {
        whitelistService = mock(AttWhitelistService.class);
        recordMapper = mock(AttRecordMapper.class);
        configService = mock(AttConfigService.class);
        taskRunService = mock(TaskRunService.class);
        svc = new WhitelistTriggerService(whitelistService, recordMapper, configService, taskRunService);
    }

    @AfterEach
    void tearDown() {
        svc.shutdown();
    }

    private Map<String, Object> result(int created, int skipped, int pending) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("holiday", false);
        m.put("created", created);
        m.put("skipped", skipped);
        m.put("pending", pending);
        return m;
    }

    @Test
    @DisplayName("同步数据无变化（水位未前移）：不生成白名单卡")
    void noChangeSkips() {
        when(recordMapper.maxNonExemptId()).thenReturn(100L);
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("100");

        svc.runIfChanged();

        verify(whitelistService, never()).autoPunchForDate(any(), any(), anyBoolean(), any());
        verify(configService, never()).putAll(any());
    }

    @Test
    @DisplayName("有新的真实打卡且窗口全部结束：生成并推进水位")
    void changedAndAllClosedGenerates() {
        when(recordMapper.maxNonExemptId()).thenReturn(120L);
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("100");
        when(whitelistService.autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), any()))
            .thenReturn(result(2, 1, 0));

        svc.runIfChanged();

        verify(whitelistService).autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), any(LocalDateTime.class));
        verify(configService).putAll(argThat(m -> "120".equals(m.get(AttConfigService.KEY_WHITELIST_WATERMARK))));
        verify(taskRunService).success(eq(TaskRunService.T_WHITELIST_PUNCH), anyLong(), contains("同步数据触发"));
    }

    @Test
    @DisplayName("批次完成时刻作为窗口时间闸门传给白名单服务")
    void batchEndPassedThrough() {
        LocalDateTime batchEnd = LocalDateTime.now().minusSeconds(5);
        when(recordMapper.maxNonExemptId()).thenReturn(120L);
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("100");
        when(whitelistService.autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), eq(batchEnd)))
            .thenReturn(result(0, 0, 1));

        svc.runIfChanged(batchEnd);

        verify(whitelistService).autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), eq(batchEnd));
    }

    @Test
    @DisplayName("窗口未结束（pending>0）：仍按批次推进水位，避免周期兜底空转抢跑")
    void pendingStillAdvancesWatermark() {
        when(recordMapper.maxNonExemptId()).thenReturn(120L);
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("100");
        when(whitelistService.autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), any()))
            .thenReturn(result(0, 0, 3));

        svc.runIfChanged();

        verify(whitelistService).autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), any(LocalDateTime.class));
        verify(configService).putAll(argThat(m -> "120".equals(m.get(AttConfigService.KEY_WHITELIST_WATERMARK))));
        // 下一轮周期检查：水位已推进到 120 与 maxId 持平 → 不再重复生成
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("120");
        reset(whitelistService);
        svc.runIfChanged();
        verify(whitelistService, never()).autoPunchForDate(any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("休息日：不生成但推进水位，避免周期空转")
    void holidayAdvancesWatermark() {
        Map<String, Object> holiday = new LinkedHashMap<>();
        holiday.put("holiday", true);
        holiday.put("created", 0);
        holiday.put("skipped", 0);
        holiday.put("pending", 0);
        when(recordMapper.maxNonExemptId()).thenReturn(130L);
        when(configService.get(AttConfigService.KEY_WHITELIST_WATERMARK, "0")).thenReturn("100");
        when(whitelistService.autoPunchForDate(eq(LocalDate.now()), isNull(), eq(true), any())).thenReturn(holiday);

        svc.runIfChanged();

        verify(configService).putAll(argThat(m -> "130".equals(m.get(AttConfigService.KEY_WHITELIST_WATERMARK))));
    }
}

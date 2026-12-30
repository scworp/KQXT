package com.att.task;

import com.att.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 定时拉取闸门：总开关与自动同步开关任一关闭都不连设备 */
class AttScheduleTaskPullGateTest {

    private AttConfigService cfg;
    private DevicePullDispatcher dispatcher;
    private TaskRunService taskRun;
    private AttScheduleTask task;

    @BeforeEach
    void setUp() {
        cfg = mock(AttConfigService.class);
        dispatcher = mock(DevicePullDispatcher.class);
        taskRun = mock(TaskRunService.class);
        task = new AttScheduleTask(
            mock(AttDailyService.class), mock(AttWhitelistService.class),
            mock(AttDeviceService.class), dispatcher, cfg,
            mock(HolidaySyncService.class), mock(OpLogService.class),
            mock(BackupService.class), taskRun, mock(OpLogRetentionService.class));
    }

    private Map<String, String> config(String main, String auto) {
        Map<String, String> m = new LinkedHashMap<>();
        if (main != null) m.put(AttConfigService.KEY_PULL_ENABLED, main);
        if (auto != null) m.put(AttConfigService.KEY_PULL_AUTO_ENABLED, auto);
        m.put(AttConfigService.KEY_PULL_MODE, "INTERVAL");
        return m;
    }

    @Test
    @DisplayName("总开关关闭：不拉取设备")
    void mainOff() {
        when(cfg.snapshot()).thenReturn(config("0", "1"));
        task.pull4370Devices();
        verify(dispatcher, never()).pullAllDue();
    }

    @Test
    @DisplayName("自动同步开关关闭：不拉取设备（静默跳过）")
    void autoOff() {
        when(cfg.snapshot()).thenReturn(config("1", "0"));
        task.pull4370Devices();
        verify(dispatcher, never()).pullAllDue();
    }

    @Test
    @DisplayName("自动同步开关缺省：按开启处理，正常拉取设备")
    void autoDefaultOn() {
        when(cfg.snapshot()).thenReturn(config("1", null));
        when(dispatcher.pullAllDue()).thenReturn(java.util.Collections.emptyList());
        task.pull4370Devices();
        verify(dispatcher, times(1)).pullAllDue();
    }

    @Test
    @DisplayName("总开关与自动同步均开启：正常拉取设备")
    void bothOn() {
        when(cfg.snapshot()).thenReturn(config("1", "1"));
        when(dispatcher.pullAllDue()).thenReturn(java.util.Collections.emptyList());
        task.pull4370Devices();
        verify(dispatcher, times(1)).pullAllDue();
    }
}

package com.att.task;

import com.att.service.AttConfigService;
import com.att.service.ZkAttendanceSyncService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/** 外部考勤调度器触发规则单测：关闭不发请求、启动已启用立即跑首轮、按间隔等待、关闭后重开需等完整间隔 */
class ZkAttendanceSyncSchedulerTest {

    private static Map<String, String> cfg(boolean enabled, int intervalMin) {
        Map<String, String> m = new HashMap<>();
        m.put(AttConfigService.KEY_ZK_ENABLED, enabled ? "1" : "0");
        m.put(AttConfigService.KEY_ZK_INTERVAL_MIN, String.valueOf(intervalMin));
        return m;
    }

    private ZkAttendanceSyncScheduler scheduler(Map<String, String> store) {
        AttConfigService cfg = mock(AttConfigService.class);
        when(cfg.snapshot()).thenAnswer(inv -> new HashMap<>(store));
        ZkAttendanceSyncService sync = mock(ZkAttendanceSyncService.class);
        ZkAttendanceSyncScheduler s = new ZkAttendanceSyncScheduler(cfg, sync);
        // 反射拿不到私有字段也没关系：通过独立 mock 验证调用次数时直接返回新对象
        // 这里返回一个包装：测试方法里用反射替换 sync 字段更直接
        try {
            java.lang.reflect.Field f = ZkAttendanceSyncScheduler.class.getDeclaredField("syncService");
            f.setAccessible(true);
            f.set(s, sync);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return s;
    }

    private static ZkAttendanceSyncService spyOf(ZkAttendanceSyncScheduler s) {
        try {
            java.lang.reflect.Field f = ZkAttendanceSyncScheduler.class.getDeclaredField("syncService");
            f.setAccessible(true);
            return (ZkAttendanceSyncService) f.get(s);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @DisplayName("关闭状态：任何 tick 都不触发同步")
    void disabledNeverRuns() {
        Map<String, String> store = cfg(false, 10);
        ZkAttendanceSyncScheduler s = scheduler(store);
        s.tick(1_000L);
        s.tick(100_000_000L);
        verifyNoInteractions(spyOf(s));
    }

    @Test
    @DisplayName("启动时已启用：首次检查立即执行首轮，之后按 intervalMin 间隔触发")
    void startupEnabledRunsThenWaitsInterval() {
        Map<String, String> store = cfg(true, 10);
        ZkAttendanceSyncScheduler s = scheduler(store);
        long t0 = 1_700_000_000_000L;
        s.tick(t0);                      // 首次（lastTrigger=0）立即跑
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(t0 + 60_000L);            // 1 分钟后：不足 10 分钟
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(t0 + 599_999L);           // 仍差 1ms
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(t0 + 600_000L);           // 满 10 分钟：触发
        verify(spyOf(s), times(2)).syncScheduled();
    }

    @Test
    @DisplayName("运行中由关闭切换为开启：需等待完整间隔后才自动同步，避免刚开启与手动同步并发")
    void enableAtRuntimeWaitsFullInterval() {
        Map<String, String> store = cfg(false, 10);
        ZkAttendanceSyncScheduler s = scheduler(store);
        long t0 = 1_700_000_000_000L;
        s.tick(t0);                      // 关闭：记录基准时间
        verifyNoInteractions(spyOf(s));
        store.put(AttConfigService.KEY_ZK_ENABLED, "1");
        s.tick(t0 + 30_000L);            // 刚开启：不足间隔
        verify(spyOf(s), never()).syncScheduled();
        s.tick(t0 + 600_000L);           // 满一个间隔
        verify(spyOf(s), times(1)).syncScheduled();
    }

    @Test
    @DisplayName("间隔字段异常时按默认 10 分钟兜底，不因脏配置高频触发")
    void badIntervalFallsBackToDefault() {
        Map<String, String> store = cfg(true, 10);
        store.put(AttConfigService.KEY_ZK_INTERVAL_MIN, "abc");
        ZkAttendanceSyncScheduler s = scheduler(store);
        long t0 = 1_700_000_000_000L;
        s.tick(t0);
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(t0 + 60_000L);
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(t0 + 600_000L);
        verify(spyOf(s), times(2)).syncScheduled();
        assertFalse(false);
    }

    private static long millis(LocalDateTime t) {
        return t.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    @Test
    @DisplayName("FIXED 模式：只在配置的时刻触发一次，间隔拉取不生效")
    void fixedModeFiresOnlyAtConfiguredTimes() {
        Map<String, String> store = cfg(true, 1); // 间隔设为 1 分钟，验证 FIXED 下不生效
        store.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        store.put(AttConfigService.KEY_ZK_TIMES, "10:10,14:40");
        ZkAttendanceSyncScheduler s = scheduler(store);

        LocalDateTime day = LocalDateTime.of(2026, 12, 21, 10, 9, 30);
        s.tick(millis(day));                                  // 10:09:30 未到点
        verify(spyOf(s), never()).syncScheduled();

        s.tick(millis(day.withHour(10).withMinute(10).withSecond(0)));  // 10:10:00 命中
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(millis(day.withHour(10).withMinute(10).withSecond(30))); // 10:10:30 同一分钟不重复
        verify(spyOf(s), times(1)).syncScheduled();

        // 过了 1 分钟（间隔已满）也不应触发：FIXED 模式下间隔无效
        s.tick(millis(day.withHour(10).withMinute(11).withSecond(0)));
        verify(spyOf(s), times(1)).syncScheduled();

        s.tick(millis(day.withHour(14).withMinute(40).withSecond(0)));  // 14:40 命中
        verify(spyOf(s), times(2)).syncScheduled();
    }

    @Test
    @DisplayName("FIXED 模式：启动已启用不立即跑首轮，等待配置的时刻；未配置时刻不触发")
    void fixedModeStartupDoesNotRunImmediately() {
        Map<String, String> store = cfg(true, 10);
        store.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        store.put(AttConfigService.KEY_ZK_TIMES, "10:10");
        ZkAttendanceSyncScheduler s = scheduler(store);
        s.tick(millis(LocalDateTime.of(2026, 12, 21, 9, 0, 0)));
        verify(spyOf(s), never()).syncScheduled();

        Map<String, String> emptyTimes = cfg(true, 10);
        emptyTimes.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        ZkAttendanceSyncScheduler s2 = scheduler(emptyTimes);
        s2.tick(millis(LocalDateTime.of(2026, 12, 21, 10, 10, 0)));
        verify(spyOf(s2), never()).syncScheduled();
    }

    @Test
    @DisplayName("FIXED 模式：nextRunAt 返回下一个定时时点（今天剩余，否则明天第一个）")
    void fixedNextRunAt() {
        Map<String, String> store = cfg(true, 10);
        store.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        store.put(AttConfigService.KEY_ZK_TIMES, "10:10,14:40");
        ZkAttendanceSyncScheduler s = scheduler(store);
        String next = s.nextRunAt();
        assertTrue(next.endsWith("10:10:00") || next.endsWith("14:40:00"), next);
        assertFalse(next.isBlank());
    }

    private static Map<String, String> fixedStore(String times) {
        Map<String, String> store = cfg(true, 120);
        store.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        store.put(AttConfigService.KEY_ZK_TIMES, times);
        return store;
    }

    @Test
    @DisplayName("FIXED 启动补跑：重启跨过 10:05 后在 10:10 补跑一次，后续时点仍正常触发且不重复")
    void fixedStartupCatchesUpMissedTime() {
        ZkAttendanceSyncScheduler s = scheduler(fixedStore("10:05,14:30,22:30"));
        LocalDateTime day = LocalDateTime.of(2026, 12, 23, 10, 10, 20);
        s.tick(millis(day));                                       // 启动补跑 10:05
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(millis(day.withMinute(10).withSecond(50)));         // 同分钟不重复
        s.tick(millis(day.withHour(14).withMinute(29)));
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(millis(day.withHour(14).withMinute(30).withSecond(0))); // 正常触发 14:30
        verify(spyOf(s), times(2)).syncScheduled();
    }

    @Test
    @DisplayName("FIXED 启动补跑：当天错过多个时点只补跑最近一个（按天窗口幂等，不重复拉取）")
    void fixedStartupCatchesUpOnlyLatestMissed() {
        ZkAttendanceSyncScheduler s = scheduler(fixedStore("10:05,14:30,22:30"));
        s.tick(millis(LocalDateTime.of(2026, 12, 23, 22, 35, 10)));
        verify(spyOf(s), times(1)).syncScheduled();
        s.tick(millis(LocalDateTime.of(2026, 12, 23, 22, 36, 0)));
        verify(spyOf(s), times(1)).syncScheduled();
    }

    @Test
    @DisplayName("FIXED 启动补跑：首次检查正落在配置时刻时只正常触发一次，不额外补跑")
    void fixedStartupAtExactTimeNoDuplicateCatchup() {
        ZkAttendanceSyncScheduler s = scheduler(fixedStore("10:05,14:30"));
        s.tick(millis(LocalDateTime.of(2026, 12, 23, 10, 5, 30)));
        verify(spyOf(s), times(1)).syncScheduled();
    }

    @Test
    @DisplayName("FIXED 启动补跑：INTERVAL 已跑首轮后切 FIXED，不补跑当天过去时刻")
    void intervalStartupThenSwitchToFixedNoCatchup() {
        Map<String, String> store = cfg(true, 120);
        ZkAttendanceSyncScheduler s = scheduler(store);
        s.tick(millis(LocalDateTime.of(2026, 12, 23, 10, 10, 0))); // INTERVAL 首轮
        verify(spyOf(s), times(1)).syncScheduled();
        store.put(AttConfigService.KEY_ZK_MODE, "FIXED");
        store.put(AttConfigService.KEY_ZK_TIMES, "10:05,14:30");
        s.tick(millis(LocalDateTime.of(2026, 12, 23, 10, 10, 30)));
        verify(spyOf(s), times(1)).syncScheduled();
    }
}

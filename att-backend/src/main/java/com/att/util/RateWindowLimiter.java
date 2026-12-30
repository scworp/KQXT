package com.att.util;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 固定时间窗限流（D-8）：给 /iclock 自动注册与上报提供内存态频控。
 *
 * <p>按 key（SN / 来源 IP / 全局）独立计数，超过阈值直接拒绝。进程重启即重置——这对设备推送是
 * 可接受语义：固件重连后仍会重新握手，但扫描者无法在同一进程生命周期内无限刷表。
 */
public final class RateWindowLimiter {

    private final long windowMs;
    private final ConcurrentHashMap<String, Deque<Long>> windows = new ConcurrentHashMap<>();

    public RateWindowLimiter(long windowMs) {
        this.windowMs = windowMs;
    }

    /** 返回 true=允许并消耗一个配额；false=窗口内已超限。limit<=0 一律拒绝 */
    public boolean allow(String key, int limit) {
        if (key == null || key.isBlank() || limit <= 0) return false;
        //  Scan/畸形 SN 可能塞满 map：超过上限整体清空，避免内存无界增长
        if (windows.size() > 4096) windows.clear();
        long now = System.currentTimeMillis();
        Deque<Long> q = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() >= windowMs) q.pollFirst();
            if (q.size() >= limit) return false;
            q.addLast(now);
            return true;
        }
    }

    /** 单测/诊断用：当前仍有记录的 key 数量 */
    public int activeKeys() {
        return windows.size();
    }
}

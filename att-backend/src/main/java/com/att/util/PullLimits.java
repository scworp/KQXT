package com.att.util;

import java.time.Duration;

/**
 * 设备拉取的硬上限（D-9）。
 *
 * <p>此前海康 while(true) 只有 position>100000 才退出，单页 15s，异常固件返回满页即可让调度线程
 * 长时间被占；大华 200 页 × 15s、HTTP 响应整体读入 String、ZK 批量读无字节上限也有同类风险。
 * 这里把"整次拉取总时限 / 响应体字节 / 页数 / 记录数"集中为常量，三个适配器共用，便于单测。
 */
public final class PullLimits {

    private PullLimits() { }

    /** 单次拉取的总截止时间：超过即停止分页并把设备标离线 */
    public static final long TOTAL_TIMEOUT_MS = 60_000L;
    /** 单个 HTTP 响应体最大字节数（流式读取，超限立即中止，不再整体缓存） */
    public static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    /** 海康最多页数（30 条/页，约 3000 条） */
    public static final int MAX_HIK_PAGES = 100;
    /** 大华最多页数（原 200 页 × 15s 理论 50 分钟） */
    public static final int MAX_DAHUA_PAGES = 100;
    /** 单次拉取最多处理的记录条数（含跳过） */
    public static final int MAX_RECORDS_PER_PULL = 5000;
    /** ZK 4370 单次批量读累计字节上限（16MB，约 40 万条 40 字节记录） */
    public static final int MAX_BULK_READ_BYTES = 16 * 1024 * 1024;

    public static long deadlineFrom(long nowMs) {
        return nowMs + TOTAL_TIMEOUT_MS;
    }

    /**
     * 把"单请求超时"压缩到剩余总时限内，避免最后一页仍等满 15s。
     * 截止时返回 1ms（HttpRequest.timeout 必须为正数），调用方随后会走超限分支。
     */
    public static Duration requestTimeout(long deadlineMs, Duration max) {
        long left = deadlineMs - System.currentTimeMillis();
        if (left <= 0) return Duration.ofMillis(1);
        long maxMs = max.toMillis();
        return left < maxMs ? Duration.ofMillis(left) : max;
    }

    public static boolean expired(long deadlineMs) {
        return System.currentTimeMillis() >= deadlineMs;
    }
}

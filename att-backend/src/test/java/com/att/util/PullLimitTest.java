package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-9 硬上限单测：HTTP 响应流式字节封顶、总时限裁剪、/iclock 频控。
 */
class PullLimitTest {

    private static void feed(HttpResponse.BodySubscriber<String> sub, String text) {
        sub.onSubscribe(new Flow.Subscription() {
            @Override public void request(long n) { }
            @Override public void cancel() { }
        });
        sub.onNext(List.of(ByteBuffer.wrap(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        sub.onComplete();
    }

    @Test
    @DisplayName("D-9 响应体未超限可正常读取")
    void bodyWithinLimit() throws Exception {
        HttpResponse.BodySubscriber<String> sub = new LimitedBodyHandler(16).apply(null);
        feed(sub, "hello");
        assertEquals("hello", sub.getBody().toCompletableFuture().get());
    }

    @Test
    @DisplayName("D-9 响应体超限时立即失败，不整体缓存")
    void bodyOverLimitFails() {
        HttpResponse.BodySubscriber<String> sub = new LimitedBodyHandler(4).apply(null);
        feed(sub, "hello");
        CompletableFuture<String> f = sub.getBody().toCompletableFuture();
        assertTrue(f.isCompletedExceptionally());
        ExecutionException ex = assertThrows(ExecutionException.class, f::get);
        assertTrue(ex.getCause().getMessage().contains("字节上限"), String.valueOf(ex.getCause()));
    }

    @Test
    @DisplayName("D-9 总截止时间常量与透明裁剪")
    void deadlineClamp() {
        assertTrue(PullLimits.TOTAL_TIMEOUT_MS <= 60_000);
        assertTrue(PullLimits.MAX_RESPONSE_BYTES <= 16 * 1024 * 1024);
        assertEquals(Duration.ofSeconds(15),
            PullLimits.requestTimeout(System.currentTimeMillis() + 120_000, Duration.ofSeconds(15)));
        assertTrue(PullLimits.expired(System.currentTimeMillis() - 1));
        assertFalse(PullLimits.expired(System.currentTimeMillis() + 5000));
    }

    @Test
    @DisplayName("D-8 固定窗口限流：窗口内超限、不同 key 独立")
    void rateWindowLimiter() {
        RateWindowLimiter limiter = new RateWindowLimiter(80L);
        assertTrue(limiter.allow("ip:1.2.3.4", 2));
        assertTrue(limiter.allow("ip:1.2.3.4", 2));
        assertFalse(limiter.allow("ip:1.2.3.4", 2));
        assertTrue(limiter.allow("ip:9.9.9.9", 2), "不同 key 独立计数");
        assertFalse(limiter.allow(null, 2));
        assertFalse(limiter.allow("ip:x", 0));
    }
}

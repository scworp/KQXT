package com.att.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * 带字节上限的 HTTP 响应体处理器（D-9）。
 *
 * <p>{@code BodyHandlers.ofString()} 会把设备响应整体读入内存，恶意/故障设备返回无限增长的响应
 * 即可打爆堆。这里在 onNext 阶段就累计字节数，超限立即取消订阅并让请求失败。
 */
public final class LimitedBodyHandler implements HttpResponse.BodyHandler<String> {

    private final int maxBytes;

    public LimitedBodyHandler(int maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    public HttpResponse.BodySubscriber<String> apply(HttpResponse.ResponseInfo responseInfo) {
        return new LimitingSubscriber(maxBytes);
    }

    static final class LimitingSubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxBytes;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<String> future = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int received;
        private boolean done;

        LimitingSubscriber(int maxBytes) { this.maxBytes = maxBytes; }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
            if (done) return;
            try {
                for (ByteBuffer bb : item) {
                    int n = bb.remaining();
                    if (received > maxBytes - n) {
                        fail(new IOException("HTTP 响应体超过 " + maxBytes + " 字节上限，已中止拉取"));
                        return;
                    }
                    byte[] bytes = new byte[n];
                    bb.get(bytes);
                    buffer.write(bytes);
                    received += n;
                }
            } catch (Throwable t) {
                fail(t);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            fail(throwable);
        }

        @Override
        public void onComplete() {
            if (done) return;
            done = true;
            future.complete(buffer.toString(StandardCharsets.UTF_8));
        }

        @Override
        public CompletableFuture<String> getBody() {
            return future;
        }

        private void fail(Throwable t) {
            if (done) return;
            done = true;
            future.completeExceptionally(t);
            if (subscription != null) subscription.cancel();
        }
    }
}

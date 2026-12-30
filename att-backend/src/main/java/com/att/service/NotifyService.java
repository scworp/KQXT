package com.att.service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 消息提醒（Webhook）：定时任务失败、外部考勤同步失败等事件异步推送。
 * <p>
 * 支持两种格式：GENERIC（通用 JSON，供 n8n/自建网关/钉钉中转等消费）与 WECOM（企业微信群机器人 text 消息）。
 * 发送失败只写日志，绝不阻断主业务；同一事件+标题 60 秒内去重，避免故障风暴刷屏。
 */
@Service
public class NotifyService {

    private static final Logger log = LoggerFactory.getLogger(NotifyService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long DEDUPE_MS = 60_000L;
    private static final int TIMEOUT_SECONDS = 5;

    private final AttConfigService configService;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "att-notify");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, Long> lastSent = new ConcurrentHashMap<>();

    public NotifyService(AttConfigService configService) {
        this.configService = configService;
    }

    public Map<String, Object> viewConfig() {
        Map<String, String> cfg = configService.snapshot();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", truthy(cfg.get(AttConfigService.KEY_NOTIFY_ENABLED)));
        String type = cfg.getOrDefault(AttConfigService.KEY_NOTIFY_TYPE, "GENERIC");
        out.put("type", "WECOM".equalsIgnoreCase(type) ? "WECOM" : "GENERIC");
        out.put("url", cfg.getOrDefault(AttConfigService.KEY_NOTIFY_URL, ""));
        out.put("urlSet", !cfg.getOrDefault(AttConfigService.KEY_NOTIFY_URL, "").isBlank());
        return out;
    }

    public Map<String, Object> saveConfig(Boolean enabled, String type, String url) {
        String t = "WECOM".equalsIgnoreCase(type == null ? "" : type.trim()) ? "WECOM" : "GENERIC";
        String u = normalizeUrl(url, enabled);
        Map<String, String> vals = new LinkedHashMap<>();
        vals.put(AttConfigService.KEY_NOTIFY_ENABLED, Boolean.TRUE.equals(enabled) ? "1" : "0");
        vals.put(AttConfigService.KEY_NOTIFY_TYPE, t);
        if (u != null) vals.put(AttConfigService.KEY_NOTIFY_URL, u);
        configService.putAll(vals);
        return viewConfig();
    }

    /** 测试发送（管理员在页面上点「发送测试消息」）：同步返回结果，便于立即看到成败 */
    public Map<String, Object> testSend(String type, String url) {
        String t = "WECOM".equalsIgnoreCase(type == null ? "" : type.trim()) ? "WECOM" : "GENERIC";
        String u = normalizeUrl(url, true);
        if (u == null || u.isBlank()) throw new IllegalArgumentException("请先填写 Webhook 地址");
        String now = LocalDateTime.now().format(TS);
        String title = "测试消息";
        String content = "这是一条来自考勤系统的测试消息，收到说明 Webhook 配置可用。发送时间：" + now;
        return sendNow(t, u, "TEST", title, content, now);
    }

    /** 异步发送提醒；未启用/地址为空/60 秒内重复事件会自动跳过 */
    public void sendAsync(String event, String title, String content) {
        try {
            Map<String, String> cfg = configService.snapshot();
            if (!truthy(cfg.get(AttConfigService.KEY_NOTIFY_ENABLED))) return;
            String url = cfg.getOrDefault(AttConfigService.KEY_NOTIFY_URL, "").trim();
            if (url.isEmpty()) return;
            String type = "WECOM".equalsIgnoreCase(cfg.getOrDefault(AttConfigService.KEY_NOTIFY_TYPE, "")) ? "WECOM" : "GENERIC";
            String key = event + "|" + title;
            long now = System.currentTimeMillis();
            Long prev = lastSent.get(key);
            if (prev != null && now - prev < DEDUPE_MS) return;
            lastSent.put(key, now);
            String time = LocalDateTime.now().format(TS);
            executor.submit(() -> sendNow(type, url, event, title, content, time));
        } catch (Exception e) {
            log.warn("消息提醒提交失败（已忽略）: {}", e.getMessage());
        }
    }

    private Map<String, Object> sendNow(String type, String url, String event, String title, String content, String time) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            String payload = buildPayload(type, event, title, content, time);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
            out.put("ok", ok);
            out.put("status", resp.statusCode());
            out.put("durationMs", System.currentTimeMillis() - t0);
            out.put("message", ok ? "发送成功（HTTP " + resp.statusCode() + "）" : "Webhook 返回 HTTP " + resp.statusCode());
            if (!ok) log.warn("Webhook 发送失败 event={} status={} body={}", event, resp.statusCode(),
                resp.body() == null ? "" : resp.body().substring(0, Math.min(200, resp.body().length())));
        } catch (Exception e) {
            out.put("ok", false);
            out.put("status", 0);
            out.put("durationMs", System.currentTimeMillis() - t0);
            out.put("message", "发送失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            log.warn("Webhook 发送异常 event={}: {}", event, e.getMessage());
        }
        return out;
    }

    /** 构造 Webhook 请求体（包内可见便于单测） */
    static String buildPayload(String type, String event, String title, String content, String time) {
        if ("WECOM".equalsIgnoreCase(type)) {
            String text = "【考勤系统】" + title + "\n" + content + "\n时间：" + time;
            if (text.length() > 1500) text = text.substring(0, 1500) + "…";
            return "{\"msgtype\":\"text\",\"text\":{\"content\":\"" + esc(text) + "\"}}";
        }
        return "{\"source\":\"attendance\",\"event\":\"" + esc(event) + "\",\"title\":\"" + esc(title)
            + "\",\"content\":\"" + esc(content) + "\",\"time\":\"" + esc(time) + "\"}";
    }

    private static String normalizeUrl(String url, Boolean enabled) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) {
            if (Boolean.TRUE.equals(enabled)) throw new IllegalArgumentException("启用消息提醒前请填写 Webhook 地址");
            return "";
        }
        if (u.length() > 500) throw new IllegalArgumentException("Webhook 地址过长");
        try {
            URI uri = URI.create(u);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
                throw new IllegalArgumentException("Webhook 地址必须是 http:// 或 https:// 开头的有效地址");
            }
            // 与 ZkSyncValidator 统一 SSRF 目标限制：拒绝环回、链路本地、未指定与组播地址；
            // 显式传 false，不受外部考勤同步联调开关 att.zk.allow-loopback 影响
            if (com.att.util.ZkSyncValidator.isForbiddenTarget(uri.getHost(), false)) {
                throw new IllegalArgumentException("Webhook 地址指向禁止访问的目标地址");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Webhook 地址格式不正确或目标不受信");
        }
        return u;
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static boolean truthy(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try { executor.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}

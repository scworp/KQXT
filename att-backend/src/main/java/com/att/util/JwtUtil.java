package com.att.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * 轻量签名Token工具 —— base64url(payload).base64url(HMAC-SHA256(payload))
 * 全部使用JDK自带能力实现，不引入第三方JWT依赖；无签名的旧Token一律失效。
 * <p>
 * 密钥来源优先级：环境变量 ATT_TOKEN_SECRET > 持久化密钥文件（首次启动自动生成随机密钥并落盘）。
 * 不再使用代码内硬编码默认密钥。
 */
@Component
public class JwtUtil {

    private static final Logger log = LoggerFactory.getLogger(JwtUtil.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final long EXPIRE_MS = 24 * 3600 * 1000; // 24小时
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final byte[] secret;

    public JwtUtil(@Value("${att.token.secret:}") String secret,
                   @Value("${att.token.secret-file:./.att-token-secret}") String secretFile) {
        this.secret = resolveSecret(secret, secretFile).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 密钥解析：配置值优先；否则读取/生成持久化随机密钥文件
     */
    private String resolveSecret(String configured, String secretFile) {
        if (configured != null && !configured.isBlank()) return configured;
        try {
            File f = new File(secretFile);
            if (f.exists()) {
                String saved = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (!saved.isBlank()) return saved;
            }
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : random) hex.append(String.format("%02x", b));
            String generated = hex.toString();
            File dir = f.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            Files.write(f.toPath(), generated.getBytes(StandardCharsets.UTF_8));
            log.warn("未配置 ATT_TOKEN_SECRET，已生成随机签名密钥并持久化到 {}（生产建议改用环境变量）", f.getAbsolutePath());
            return generated;
        } catch (Exception e) {
            throw new IllegalStateException("Token签名密钥初始化失败，请配置环境变量 ATT_TOKEN_SECRET", e);
        }
    }

    public String generateToken(Long userId, String username, String role, Integer tokenVersion) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("userId", userId);
            payload.put("username", username);
            payload.put("role", role);
            payload.put("tv", tokenVersion != null ? tokenVersion : 0);
            payload.put("expire", System.currentTimeMillis() + EXPIRE_MS);
            String payloadPart = B64.encodeToString(
                mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
            return payloadPart + "." + sign(payloadPart);
        } catch (Exception e) {
            throw new RuntimeException("Token生成失败", e);
        }
    }

    public Map<String, Object> parseToken(String token) {
        if (token == null) return null;
        int dot = token.lastIndexOf('.');
        if (dot <= 0 || dot == token.length() - 1) return null;
        String payloadPart = token.substring(0, dot);
        try {
            byte[] actualSig = B64D.decode(token.substring(dot + 1));
            byte[] expectedSig = B64D.decode(sign(payloadPart));
            // 常量时间比较，防止时序侧信道
            if (!MessageDigest.isEqual(expectedSig, actualSig)) return null;

            String json = new String(B64D.decode(payloadPart), StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            Map<String, Object> map = mapper.readValue(json, Map.class);
            Object expire = map.get("expire");
            if (!(expire instanceof Number)) return null;
            if (System.currentTimeMillis() > ((Number) expire).longValue()) return null;
            return map;
        } catch (Exception e) {
            return null;
        }
    }

    public Long getUserId(String token) {
        Map<String, Object> map = parseToken(token);
        return map != null && map.get("userId") instanceof Number
            ? ((Number) map.get("userId")).longValue() : null;
    }

    public String getUsername(String token) {
        Map<String, Object> map = parseToken(token);
        return map != null ? (String) map.get("username") : null;
    }

    public String getRole(String token) {
        Map<String, Object> map = parseToken(token);
        return map != null ? (String) map.get("role") : null;
    }

    private String sign(String payloadPart) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return B64.encodeToString(mac.doFinal(payloadPart.getBytes(StandardCharsets.UTF_8)));
    }
}
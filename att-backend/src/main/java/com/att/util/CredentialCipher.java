package com.att.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 设备凭据应用层加密（D-15）：comm_key / http_pass 落库前用 AES-256-GCM 加密，避免数据库/每日备份被拷走后直接读出设备密码。
 * <p>
 * 存储格式：{@code enc:v1:<base64(iv(12B) || ciphertext+tag)>}；历史明文值读取时原样返回，启动迁移会一次性加密。
 * <p>
 * 密钥来源优先级：环境变量 ATT_CRED_KEY > 持久化密钥文件（首次启动自动生成随机密钥并落盘）。
 * 生产强烈建议通过环境变量注入，并确保备份目录与密钥文件仅服务账号可读。
 */
@Component
public class CredentialCipher {

    private static final Logger log = LoggerFactory.getLogger(CredentialCipher.class);
    public static final String PREFIX = "enc:v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public CredentialCipher(@Value("${att.security.cred-key:}") String configured,
                            @Value("${att.security.cred-key-file:./.att-cred-key}") String keyFile) {
        this.key = deriveKey(resolveSecret(configured, keyFile));
    }

    /** 单测用：直接指定密钥文本，不读写磁盘 */
    public static CredentialCipher forSecret(String secret) {
        CredentialCipher c = new CredentialCipher(secret == null || secret.isBlank() ? "test-secret" : secret, null);
        return c;
    }

    public boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    /** 加密：空白/已加密（幂等）原样返回，失败抛出运行时异常让写入明确失败而不是悄悄存明文 */
    public String encrypt(String plain) {
        if (plain == null || plain.isBlank() || isEncrypted(plain)) return plain;
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("设备凭据加密失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解密：非密文（历史明文）原样返回；密文解密失败记录告警并返回空串，
     * 避免把密文当明文发给设备、也避免因单个坏值让整个列表接口 500。
     */
    public String decrypt(String stored) {
        if (stored == null || stored.isBlank() || !isEncrypted(stored)) return stored;
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (all.length <= IV_BYTES) return "";
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(all, 0, iv, 0, IV_BYTES);
            byte[] ct = new byte[all.length - IV_BYTES];
            System.arraycopy(all, IV_BYTES, ct, 0, ct.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("设备凭据解密失败（密钥是否变更？）: {}", e.getMessage());
            return "";
        }
    }

    private static SecretKeySpec deriveKey(String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(digest, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("设备凭据密钥派生失败", e);
        }
    }

    private static String resolveSecret(String configured, String keyFile) {
        if (configured != null && !configured.isBlank()) return configured.trim();
        if (keyFile == null || keyFile.isBlank()) return "test-secret";
        try {
            File f = new File(keyFile);
            if (f.exists()) {
                String saved = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (!saved.isBlank()) return saved;
            }
            byte[] random = new byte[32];
            RANDOM.nextBytes(random);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : random) hex.append(String.format("%02x", b));
            String generated = hex.toString();
            File dir = f.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            Files.write(f.toPath(), generated.getBytes(StandardCharsets.UTF_8));
            try {
                Files.setPosixFilePermissions(f.toPath(), PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignore) { /* Windows 或不支持 POSIX 时忽略 */ }
            log.warn("未配置 ATT_CRED_KEY，已生成设备凭据加密密钥并持久化到 {}（生产建议改用环境变量）", f.getAbsolutePath());
            return generated;
        } catch (Exception e) {
            throw new IllegalStateException("设备凭据加密密钥初始化失败，请配置环境变量 ATT_CRED_KEY", e);
        }
    }
}

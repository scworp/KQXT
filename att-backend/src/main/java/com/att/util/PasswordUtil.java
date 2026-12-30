package com.att.util;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 密码工具 —— PBKDF2-HmacSHA256（10 万次迭代）+ 随机盐，全部使用JDK自带能力，不引入新依赖
 * <p>
 * 存储格式：
 * - 新：pbkdf2$<迭代次数>$<盐Base64>$<哈希Base64>
 * - 旧：sha256$<盐hex>$<哈希hex>（保留校验兼容，登录成功后自动升级）
 * - 更旧：明文（保留校验兼容，登录成功后自动升级）
 */
public class PasswordUtil {

    private static final String PBKDF2_PREFIX = "pbkdf2$";
    private static final String SHA256_PREFIX = "sha256$";
    private static final int ITERATIONS = 100_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 生成强哈希（PBKDF2） */
    public static String hash(String raw) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] dk = pbkdf2(raw, salt, ITERATIONS);
        return PBKDF2_PREFIX + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
            + "$" + Base64.getEncoder().encodeToString(dk);
    }

    /** 是否已是（任一）哈希存储格式 */
    public static boolean isHashed(String stored) {
        return stored != null && (stored.startsWith(PBKDF2_PREFIX) || stored.startsWith(SHA256_PREFIX));
    }

    /** 是否为需要升级的旧格式（旧SHA256或明文） */
    public static boolean needsRehash(String stored) {
        return stored != null && !stored.startsWith(PBKDF2_PREFIX);
    }

    /**
     * 校验密码；兼容旧 SHA-256 与历史明文存储（匹配时应由调用方升级为 PBKDF2）
     */
    public static boolean verify(String raw, String stored) {
        if (raw == null || stored == null) return false;
        if (stored.startsWith(PBKDF2_PREFIX)) {
            String[] parts = stored.split("\\$");
            if (parts.length != 4) return false;
            int iterations;
            try { iterations = Integer.parseInt(parts[1]); } catch (Exception e) { return false; }
            byte[] salt, expected;
            try {
                salt = Base64.getDecoder().decode(parts[2]);
                expected = Base64.getDecoder().decode(parts[3]);
            } catch (Exception e) { return false; }
            return MessageDigest.isEqual(pbkdf2(raw, salt, iterations), expected);
        }
        if (stored.startsWith(SHA256_PREFIX)) {
            String[] parts = stored.split("\\$");
            if (parts.length != 3) return false;
            byte[] salt = fromHex(parts[1]);
            byte[] expected = fromHex(parts[2]);
            return salt != null && expected != null && MessageDigest.isEqual(sha256(salt, raw), expected);
        }
        // 历史明文
        return MessageDigest.isEqual(
            raw.getBytes(StandardCharsets.UTF_8), stored.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] pbkdf2(String raw, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(raw.toCharArray(), salt, iterations, KEY_BITS);
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return f.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new RuntimeException("密码哈希失败", e);
        }
    }

    private static byte[] sha256(byte[] salt, String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt);
            md.update(raw.getBytes(StandardCharsets.UTF_8));
            return md.digest();
        } catch (Exception e) {
            throw new RuntimeException("密码哈希失败", e);
        }
    }

    private static byte[] fromHex(String hex) {
        if (hex == null || hex.length() % 2 != 0) return null;
        try {
            byte[] out = new byte[hex.length() / 2];
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
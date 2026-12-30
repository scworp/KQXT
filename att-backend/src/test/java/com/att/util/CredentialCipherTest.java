package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-15 设备凭据应用层加密单测。
 */
class CredentialCipherTest {

    @Test
    @DisplayName("D-15 加密后可解密还原，密文带版本前缀且不含明文")
    void encryptDecryptRoundTrip() {
        CredentialCipher c = CredentialCipher.forSecret("unit-test-secret");
        String plain = "P@ssw0rd-设备密码";
        String enc = c.encrypt(plain);
        assertNotNull(enc);
        assertTrue(enc.startsWith(CredentialCipher.PREFIX), enc);
        assertNotEquals(plain, enc);
        assertFalse(enc.contains(plain));
        assertTrue(c.isEncrypted(enc));
        assertEquals(plain, c.decrypt(enc));
    }

    @Test
    @DisplayName("D-15 同一明文两次加密密文不同（随机 IV），已加密值重复加密幂等")
    void randomIvAndIdempotent() {
        CredentialCipher c = CredentialCipher.forSecret("s2");
        String a = c.encrypt("123456");
        String b = c.encrypt("123456");
        assertNotEquals(a, b, "随机 IV 应使密文不同");
        assertEquals(a, c.encrypt(a), "已加密值不得二次加密");
        assertEquals("123456", c.decrypt(a));
    }

    @Test
    @DisplayName("D-15 历史明文原样读取，空值不下手，密钥不匹配时返回空串不抛异常")
    void legacyAndWrongKey() {
        CredentialCipher c = CredentialCipher.forSecret("k1");
        assertEquals("plain-old", c.decrypt("plain-old"));
        assertNull(c.encrypt(null));
        assertEquals("  ", c.encrypt("  "), "空白值原样返回（由上层归一为 null）");
        String enc = c.encrypt("secret");
        CredentialCipher wrong = CredentialCipher.forSecret("k2");
        assertEquals("", wrong.decrypt(enc), "错误密钥不能把密文当明文返回");
    }
}

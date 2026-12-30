package com.att.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D-14 Digest 认证工具单测：qop 列表选择、随机 cnonce、RFC 2069 兼容。
 */
class HttpDigestTest {

    @Test
    @DisplayName("D-14 qop 列表取首个支持项（auth 优先），无 qop 返回 null")
    void pickQopFromList() {
        Map<String, String> ch = HttpDigest.parseChallenge(
            "Digest realm=\"IP Camera\", qop=\"auth,auth-int\", nonce=\"abc\", algorithm=MD5");
        assertEquals("auth", HttpDigest.pickQop(ch));
        assertEquals("IP Camera", ch.get("realm"));
        assertEquals("abc", ch.get("nonce"));

        Map<String, String> ch2 = HttpDigest.parseChallenge("Digest realm=\"r\", qop=\"auth-int\", nonce=\"n\"");
        assertEquals("auth-int", HttpDigest.pickQop(ch2));

        Map<String, String> ch3 = HttpDigest.parseChallenge("Digest realm=\"r\", nonce=\"n\"");
        assertNull(HttpDigest.pickQop(ch3));

        Map<String, String> ch4 = HttpDigest.parseChallenge("Digest qop=\"unknown\"");
        assertNull(HttpDigest.pickQop(ch4));
    }

    @Test
    @DisplayName("D-14 每次请求随机 cnonce，不再复用挑战值或硬编码 0a1b2c3d")
    void randomCnoncePerRequest() {
        Map<String, String> ch = HttpDigest.parseChallenge(
            "Digest realm=\"r\", nonce=\"n\", qop=\"auth,auth-int\"");
        String h1 = HttpDigest.buildAuthorization("admin", "pwd", "GET", "/x", null, ch);
        String h2 = HttpDigest.buildAuthorization("admin", "pwd", "GET", "/x", null, ch);
        assertTrue(h1.contains("qop=auth,"), h1);
        assertFalse(h1.contains("qop=auth,auth-int"), "必须只选支持项 auth: " + h1);
        assertFalse(h1.contains("0a1b2c3d"), h1);
        String c1 = extract(h1, "cnonce");
        String c2 = extract(h2, "cnonce");
        assertNotNull(c1);
        assertNotNull(c2);
        assertNotEquals(c1, c2, "cnonce 必须每次随机");
        assertEquals(16, c1.length());
        assertTrue(h1.contains("nc=00000001"), h1);
        assertNotEquals(extract(h1, "response"), extract(h2, "response"));
    }

    @Test
    @DisplayName("D-14 无 qop 的旧设备按 RFC 2069 生成摘要（不带 qop/nc/cnonce）")
    void legacyNoQop() {
        Map<String, String> ch = HttpDigest.parseChallenge("Digest realm=\"r\", nonce=\"n\"");
        String h = HttpDigest.buildAuthorization("admin", "pwd", "GET", "/x", null, ch);
        assertFalse(h.contains("qop="), h);
        assertFalse(h.contains("nc="), h);
        assertFalse(h.contains("cnonce="), h);
        String ha1 = HttpDigest.md5("admin:r:pwd");
        String ha2 = HttpDigest.md5("GET:/x");
        String expected = HttpDigest.md5(ha1 + ":n:" + ha2);
        assertEquals(expected, extract(h, "response"));
    }

    @Test
    @DisplayName("D-14 auth-int 摘要把请求体纳入 HA2")
    void authIntIncludesBody() {
        Map<String, String> ch = HttpDigest.parseChallenge("Digest realm=\"r\", nonce=\"n\", qop=\"auth-int\"");
        String body = "{\"a\":1}";
        String h = HttpDigest.buildAuthorization("admin", "pwd", "POST", "/x", body, ch);
        assertTrue(h.contains("qop=auth-int"), h);
        String cnonce = extract(h, "cnonce");
        String ha1 = HttpDigest.md5("admin:r:pwd");
        String ha2 = HttpDigest.md5("POST:/x:" + HttpDigest.md5(body));
        String expected = HttpDigest.md5(ha1 + ":n:00000001:" + cnonce + ":auth-int:" + ha2);
        assertEquals(expected, extract(h, "response"));
    }

    private static String extract(String header, String key) {
        String needle = key + "=";
        int i = header.indexOf(needle);
        if (i < 0) return null;
        String v = header.substring(i + needle.length());
        if (v.startsWith("\"")) {
            int end = v.indexOf('"', 1);
            return end > 0 ? v.substring(1, end) : null;
        }
        int comma = v.indexOf(',');
        return (comma >= 0 ? v.substring(0, comma) : v).trim();
    }
}

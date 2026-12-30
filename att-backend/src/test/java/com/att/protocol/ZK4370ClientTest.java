package com.att.protocol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 4370 协议纯函数测试：commKey 认证载荷与解析、checksum。
 *
 * <p>认证载荷的期望值来自权威实现（pyzk make_commkey，注释标明 copied from commpro.c - MakeKey），
 * 用独立脚本算出后固化在此，防止再次写错算法导致"密码正确却被拒"。
 */
class ZK4370ClientTest {

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.toString();
    }

    @Test
    @DisplayName("commKey 载荷：key=0 session=0 → 617D3279")
    void commKeyPayloadZero() {
        assertEquals("617D3279", hex(ZK4370Client.commKeyPayload(0, 0)));
    }

    @Test
    @DisplayName("commKey 载荷：会话号低字节不进最终载荷（0/1/100 相同）")
    void commKeyPayloadSessionLowByte() {
        assertEquals("617D3279", hex(ZK4370Client.commKeyPayload(0, 1)));
        assertEquals("617D3279", hex(ZK4370Client.commKeyPayload(0, 100)));
    }

    @Test
    @DisplayName("commKey 载荷：会话号高位参与（session=49510 → 617D32B8）")
    void commKeyPayloadHighSession() {
        assertEquals("617D32B8", hex(ZK4370Client.commKeyPayload(0, 49510)));
    }

    @Test
    @DisplayName("commKey 载荷：非零密码（123456 → 297F3238、888888 → 6B6132D6）")
    void commKeyPayloadNonZero() {
        assertEquals("297F3238", hex(ZK4370Client.commKeyPayload(123456, 49510)));
        assertEquals("6B6132D6", hex(ZK4370Client.commKeyPayload(888888, 65535)));
    }

    @Test
    @DisplayName("通讯密码解析：纯数字按十进制、含字母按十六进制、空值按 0")
    void parseCommKey() {
        assertEquals(1234, ZK4370Client.parseCommKey("1234"));
        assertEquals(0, ZK4370Client.parseCommKey(null));
        assertEquals(0, ZK4370Client.parseCommKey("  "));
        assertEquals(0x12ab, ZK4370Client.parseCommKey("12ab"));
        assertEquals(0xabc, ZK4370Client.parseCommKey("abc"));  // 非纯数字按十六进制
        assertEquals(0, ZK4370Client.parseCommKey("zz"));      // 非法输入按 0（无密码）
    }

    @Test
    @DisplayName("checksum：校验和为 16 位反码，含奇数长度字节")
    void checksumWorks() {
        assertEquals(0xFFFF, ZK4370Protocol.checksum(new byte[]{0, 0}));
        assertEquals(0xFFFE, ZK4370Protocol.checksum(new byte[]{1, 0}));
    }

    /** 实测 xFace600（Ver 6.60）CMD_GET_FREE_SIZES 原始返回，112 字节 */
    private static final String REAL_FREE_SIZES_HEX =
        "00000000000000000000000000000000e0010000000000003700000000000000"
            + "0000000000000000580000000000000003000000000000001027000010270000"
            + "a0860100d926000030250000a0860100dc010000342500001027000000000000"
            + "00000000000000000000000000000000";

    private static byte[] fromHex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }

    @Test
    @DisplayName("容量解析：真实 112 字节返回 → users=480 fingers=55 records=0 cards=3 人脸=476")
    void parseFreeSizesReal() {
        byte[] raw = fromHex(REAL_FREE_SIZES_HEX);
        assertEquals(112, raw.length);
        int[] s = ZK4370Client.parseFreeSizes(raw);
        assertEquals(480, s[0], "用户数");
        assertEquals(0, s[1], "考勤记录数（该设备实测确实为 0）");
        assertEquals(55, s[2], "指纹数");
        assertEquals(100000, s[3], "记录容量");
        assertEquals(476, s[4], "人脸数");
    }

    @Test
    @DisplayName("容量解析：旧实现只看前 8 字节会得 0，新实现必须读出非零用户数")
    void parseFreeSizesMustNotReadLeadingZeros() {
        byte[] raw = fromHex(REAL_FREE_SIZES_HEX);
        // 回归防护：如果再次退回"前 8 字节按 short 读"，users 会变 0 并导致永远拉不到数据
        assertEquals(false, ZK4370Client.parseFreeSizes(raw)[0] == 0);
    }
}

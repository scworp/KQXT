package com.att.protocol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 协议解码回归：D-1 TCP 帧解码、D-2 AttLog 记录解析。
 *
 * <p>这两个缺陷在原有 147 单测下全部漏网——旧测试只覆盖 commKey/checksum/容量解析，
 * 没有真正解析过一帧 TCP 或一条 40 字节记录。这里用与生产完全一致的数据布局固化。
 */
class ZK4370ProtocolDecodeTest {

    // ========== D-1: TCP 帧解码 ==========

    @Test
    @DisplayName("D-1 wrap 方式（生产调用）：合法 TCP 帧能解析出命令与载荷")
    void decodeTcpWrapMode() {
        byte[] frame = ZK4370Protocol.encodeTcp(
            new ZK4370Protocol.Packet(ZK4370Protocol.CMD_ACK_OK, 123, 1, new byte[]{1, 2, 3}));
        // 生产 ZK4370Client#recvResponse 的真实调用方式
        ByteBuffer wrapped = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        ZK4370Protocol.Packet p = ZK4370Protocol.decodeTcp(wrapped);
        assertNotNull(p, "wrap 方式下合法帧必须解析成功（旧实现 position=0 恒返回 null）");
        assertEquals(ZK4370Protocol.CMD_ACK_OK, p.command);
        assertEquals(123, p.sessionId);
        assertArrayEquals(new byte[]{1, 2, 3}, p.data);
    }

    @Test
    @DisplayName("D-1 allocate+put 方式：合法 TCP 帧同样可解析")
    void decodeTcpWriteMode() {
        byte[] frame = ZK4370Protocol.encodeTcp(
            new ZK4370Protocol.Packet(ZK4370Protocol.CMD_ACK_DATA, 7, 2, "hello".getBytes(StandardCharsets.US_ASCII)));
        ByteBuffer buf = ByteBuffer.allocate(frame.length + 10).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(frame); // 不 flip，position = 有效数据长度
        ZK4370Protocol.Packet p = ZK4370Protocol.decodeTcp(buf);
        assertNotNull(p);
        assertEquals(ZK4370Protocol.CMD_ACK_DATA, p.command);
        assertEquals("hello", new String(p.data, StandardCharsets.US_ASCII));
    }

    @Test
    @DisplayName("D-1 未收齐的半帧返回 null；解码不改动入参 buffer")
    void decodeTcpPartialAndNoMutation() {
        byte[] frame = ZK4370Protocol.encodeTcp(
            new ZK4370Protocol.Packet(ZK4370Protocol.CMD_ACK_OK, 9, 1, new byte[]{1, 2, 3, 4}));
        byte[] partial = java.util.Arrays.copyOf(frame, 12); // 帧头 10 字节 + 2 字节载荷，尚不足
        ByteBuffer buf = ByteBuffer.wrap(partial).order(ByteOrder.LITTLE_ENDIAN);
        assertNull(ZK4370Protocol.decodeTcp(buf), "半帧必须返回 null 让调用方继续读");
        assertEquals(0, buf.position(), "解码不得推进调用方的 buffer");

        ByteBuffer full = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        assertNotNull(ZK4370Protocol.decodeTcp(full));
        assertEquals(0, full.position(), "解码成功也不得改动入参 position");
    }

    @Test
    @DisplayName("D-1 magic 错误的脏字节返回 null，不会误解析")
    void decodeTcpBadMagic() {
        byte[] junk = new byte[32];
        java.util.Arrays.fill(junk, (byte) 0x55);
        assertNull(ZK4370Protocol.decodeTcp(ByteBuffer.wrap(junk).order(ByteOrder.LITTLE_ENDIAN)));
    }

    // ========== D-2: AttLog 记录解析 ==========

    /** 构造一条标准 40 字节记录：userId(32 ASCII) + timestamp(4) + status(1) + verify(1) + reserved(2) */
    private static void putRec40(ByteBuffer buf, String userId, LocalDateTime t, int status, int verify) {
        byte[] u = new byte[32];
        byte[] ub = userId.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ub, 0, u, 0, Math.min(ub.length, 32));
        buf.put(u);
        buf.putInt(ZK4370Protocol.packTime(t));
        buf.put((byte) status);
        buf.put((byte) verify);
        buf.put(new byte[]{0, 0});
    }

    @Test
    @DisplayName("D-2 标准 40 字节记录（4B totalSize + 2 条）全部解析正确")
    void parseAttLogs40Standard() {
        ByteBuffer buf = ByteBuffer.allocate(4 + 80).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(80);
        putRec40(buf, "1001", LocalDateTime.of(2026, 12, 16, 9, 8, 0), 0, 2);
        putRec40(buf, "2002", LocalDateTime.of(2026, 12, 16, 18, 1, 0), 1, 1);

        List<ZK4370Protocol.AttLogRecord> recs = ZK4370Protocol.parseAttLogs(buf.array(), 2, 40);
        assertEquals(2, recs.size(), "两条标准记录必须都解析出来（旧实现只剩 1 条且内容错乱）");
        assertEquals("1001", recs.get(0).userId);
        assertEquals(LocalDateTime.of(2026, 12, 16, 9, 8, 0), recs.get(0).punchTime);
        assertEquals(0, recs.get(0).status);
        assertEquals(2, recs.get(0).verifyMode);
        assertEquals("2002", recs.get(1).userId);
        assertEquals(LocalDateTime.of(2026, 12, 16, 18, 1, 0), recs.get(1).punchTime);
    }

    @Test
    @DisplayName("D-2 带 4 字节 junk 前缀的 40 字节记录也能正确对齐")
    void parseAttLogs40WithJunk() {
        ByteBuffer buf = ByteBuffer.allocate(4 + 4 + 40).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(40);
        buf.put(new byte[]{9, 9, 9, 9}); // 4 字节 junk
        putRec40(buf, "3003", LocalDateTime.of(2026, 12, 16, 8, 30, 0), 0, 3);

        List<ZK4370Protocol.AttLogRecord> recs = ZK4370Protocol.parseAttLogs(buf.array(), 1, 40);
        assertEquals(1, recs.size());
        assertEquals("3003", recs.get(0).userId);
        assertEquals(LocalDateTime.of(2026, 12, 16, 8, 30, 0), recs.get(0).punchTime);
    }

    @Test
    @DisplayName("D-2 8 字节记录解析保持正确（uid + 时间 + 状态）")
    void parseAttLogs8() {
        ByteBuffer buf = ByteBuffer.allocate(4 + 8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(8);
        buf.putShort((short) 88);
        buf.putInt(ZK4370Protocol.packTime(LocalDateTime.of(2026, 12, 16, 7, 55, 0)));
        buf.put((byte) 0);
        buf.put((byte) 1);

        List<ZK4370Protocol.AttLogRecord> recs = ZK4370Protocol.parseAttLogs(buf.array(), 1, 8);
        assertEquals(1, recs.size());
        assertEquals("88", recs.get(0).userId);
        assertEquals(LocalDateTime.of(2026, 12, 16, 7, 55, 0), recs.get(0).punchTime);
    }

    @Test
    @DisplayName("D-2 时间压缩 pack/unpack 往返一致")
    void packUnpackTimeRoundTrip() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 16, 9, 8, 0);
        assertEquals(t, ZK4370Protocol.unpackTime(ZK4370Protocol.packTime(t)));
    }
}

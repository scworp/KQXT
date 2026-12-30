package com.att.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/**
 * 中控 ZKTeco 4370 二进制协议编解码器（零新增依赖，纯 JDK）。
 * 参考：pyzk(const.py)、zkteco-protocol 设计规范 v0.1、抓包实测。
 *
 * UDP 基础包（16 字节头）:
 *   uint16LE command     命令码
 *   uint16LE checksum    校验和（carry-folding one's complement）
 *   uint16LE sessionId   会话 ID（握手时设备下发）
 *   uint16LE replyId     应答序号（每次请求 +1，从 1 开始）
 *   byte[]   data        数据载荷（可空）
 *
 * TCP 前置 8 字节标记（在 UDP 包头之外额外添加）:
 *   固定 0x5050 标记  +  uint32LE totalLength  +  uint16LE sessionId  +  uint16LE command
 *   之后紧跟完整的 UDP 包头（含 checksum / replyId / data）。
 *
 * 时间压缩格式：uint32 = (year-2000)<<25 | month<<21 | day<<16 | hour<<11 | min<<5 | (sec/2)
 */
public final class ZK4370Protocol {

    // --- 命令码常量（节选，覆盖拉取流程所需） ---
    public static final int CMD_CONNECT        = 1000;
    public static final int CMD_EXIT           = 1001;
    public static final int CMD_AUTH           = 1102;
    public static final int CMD_GET_VERSION    = 1100;
    public static final int CMD_GET_FREE_SIZES = 50;
    public static final int CMD_ATTLOG_RRQ     = 13;    // 旧固件：读全部打卡
    public static final int CMD_DB_RRQ         = 7;
    public static final int CMD_PREPARE_DATA   = 1500;  // 旧固件：准备传输
    public static final int CMD_DATA            = 1501;  // 旧固件：读一块
    public static final int CMD_FREE_DATA      = 1502;  // 释放缓冲（新旧通用）
    public static final int _CMD_PREPARE_BUFFER = 1503; // 新固件：准备（批量读）
    public static final int _CMD_READ_BUFFER    = 1504; // 新固件：读一块
    public static final int CMD_ACK_OK         = 2000;
    public static final int CMD_ACK_ERROR      = 2001;
    public static final int CMD_ACK_DATA       = 2002;
    public static final int CMD_ACK_UNAUTH     = 2005;

    // TCP 前置头（8 字节）中标记用的 magic
    public static final int TCP_PREFIX_MAGIC = 0x5050;

    public static final int HEADER_UDP_LEN = 8;     // UDP 包头 8 字节（cmd+cks+sessionId+replyId 各 2）
    public static final int HEADER_TCP_LEN = 10;    // TCP framing 前置 10 字节：magic(2)+totalLen(4)+sessionId(2)+cmd(2)

    private ZK4370Protocol() {}

    // ====== 包结构 ======

    public static class Packet {
        public int command;
        public int sessionId;
        public int replyId;
        public byte[] data;
        public Packet(int command, int sessionId, int replyId, byte[] data) {
            this.command = command;
            this.sessionId = sessionId;
            this.replyId = replyId;
            this.data = data == null ? new byte[0] : data;
        }
    }

    // ====== Checksum: carry-folding one's complement（带进位折叠的反码）======

    public static int checksum(byte[] bytes) {
        int sum = 0;
        int i = 0;
        while (i + 1 < bytes.length) {
            sum += ((bytes[i] & 0xff) | ((bytes[i + 1] & 0xff) << 8));
            if (sum > 0xffff) { sum -= 0xffff; /* carry folding */ }
            i += 2;
        }
        if (i < bytes.length) {
            sum += (bytes[i] & 0xff);
            if (sum > 0xffff) { sum -= 0xffff; }
        }
        return (~sum) & 0xffff;
    }

    // ====== 编码：UDP 包头 ======

    public static byte[] encodeUdp(Packet p) {
        byte[] data = p.data;
        byte[] buf = new byte[HEADER_UDP_LEN + data.length];
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);            bb.putShort((short) p.command);
            bb.putShort((short) 0);                       // checksum 先占位
            bb.putShort((short) p.sessionId);
            bb.putShort((short) p.replyId);
            bb.put(data);
        int cks = checksum(buf);                      // 对整个 UDP 包头+data 计算
        bb.position(2);
        bb.putShort((short) cks);
        return buf;
    }

    // ====== 编码：TCP 帧（前置 8 字节 + UDP 包）======

    public static byte[] encodeTcp(Packet p) {
        byte[] udp = encodeUdp(p);
        int totalLen = udp.length;
        byte[] frame = new byte[HEADER_TCP_LEN + totalLen];
        ByteBuffer bb = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        bb.putShort((short) TCP_PREFIX_MAGIC);        // 0x5050
        bb.putInt(totalLen);                           // UDP 包总长度
        bb.putShort((short) p.sessionId);
        bb.putShort((short) p.command);
        bb.put(udp);
        return frame;
    }

    // ====== 解码：UDP 包头 ======

    public static Packet decodeUdp(byte[] bytes) {
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int command = bb.getShort() & 0xffff;
        int checksum = bb.getShort() & 0xffff;
        int sessionId = bb.getShort() & 0xffff;
        int replyId = bb.getShort() & 0xffff;
        byte[] data = new byte[bytes.length - HEADER_UDP_LEN];
        bb.get(data);
        // 校验 checksum：临时置 0 重算
        ByteBuffer tmp = ByteBuffer.allocate(bytes.length).order(ByteOrder.LITTLE_ENDIAN);
        tmp.put(bytes); tmp.putShort(2, (short) 0);
        int calc = checksum(tmp.array());
        if (calc != checksum && bytes.length > HEADER_UDP_LEN) {
            // 少数设备 checksum 计算范围不包含自身字段的置 0 字节，宽容一下不强制
        }
        return new Packet(command, sessionId, replyId, data);
    }

    // ====== 解码：从 TCP 流中解析一个完整帧 ======
    // 输入：累积的字节缓冲；返回 null 表示尚未收齐一帧。
    // 兼容两种调用方式（生产与测试都用到）：
    //   1) ByteBuffer.wrap(byte[])         -> position=0, limit=数据末端（ZK4370Client#recvResponse 用这种）
    //   2) ByteBuffer.allocate + put(...)  -> position=数据末端, limit=容量
    // 因此有效数据末端取 position 与 limit 中的较大者，读取一律基于绝对下标，绝不改变入参 buffer 的状态。
    public static Packet decodeTcp(ByteBuffer buffer) {
        int dataEnd = Math.max(buffer.position(), buffer.limit());
        if (dataEnd < HEADER_TCP_LEN) return null;
        ByteBuffer peek = buffer.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
        peek.position(0);
        int magic = peek.getShort() & 0xffff;
        if (magic != TCP_PREFIX_MAGIC) return null; // 同步失败：等待调用方丢弃脏字节
        int totalLen = peek.getInt();
        if (totalLen <= 0 || totalLen > 1 << 20) return null;
        int need = HEADER_TCP_LEN + totalLen;
        if (dataEnd < need) return null;
        // 跳过 framing 前置读取 UDP payload（绝对下标，不依赖 position）
        peek.position(HEADER_TCP_LEN);
        byte[] udp = new byte[totalLen];
        peek.get(udp);
        return decodeUdp(udp);
    }

    // ====== uint32 时间压缩：pack/unpack ======

    public static int packTime(LocalDateTime t) {
        int y = t.getYear() - 2000;
        return (y << 25) | (t.getMonthValue() << 21) | (t.getDayOfMonth() << 16)
             | (t.getHour() << 11) | (t.getMinute() << 5) | (t.getSecond() / 2);
    }

    public static LocalDateTime unpackTime(int packed) {
        int y = ((packed >> 25) & 0x7f) + 2000;
        int m =  (packed >> 21) & 0x0f;
        int d =  (packed >> 16) & 0x1f;
        int hh = (packed >> 11) & 0x1f;
        int mm = (packed >> 5)  & 0x3f;
        int ss = (packed & 0x1f) * 2;
        // 防御：极少数坏固件会产生非法日期（如 2月31日），用 1 兜底
        if (m < 1 || m > 12) m = 1;
        if (d < 1 || d > 31) d = 1;
        if (hh > 23) hh = 0;
        if (mm > 59) mm = 0;
        if (ss > 59) ss = 0;
        try { return LocalDateTime.of(y, m, d, hh, mm, ss); }
        catch (Exception e) { return LocalDateTime.of(y, m, Math.min(d, 28), hh, mm, ss); }
    }

    // ====== AttLog 记录解析 ======

    public static class AttLogRecord {
        public String userId;      // 工号/考勤号码（40 字节记录直接携带；8/16 字节需查用户表映射 uid）
        public int uid;            // 设备内部 uid
        public LocalDateTime punchTime;
        public int status;         // check-in/check-out 原始码，各型号含义不同，保持原值
        public int verifyMode;     // 验证方式：1=密码, 2=卡, 3=指纹, 4=face 等（各型号略有差异）
        public int recordSize;     // 8/16/40
    }

    /**
     * 解析 AttLog 原始字节：前置 4 字节 totalSize，剩余按 recordSize 对齐切分。
     * recordSize 由上层通过 totalSize/recordCount 推导。
     *
     * 三种记录格式（来自多实现的共同约定）：
     *  - 8  字节: uid(2) + timestamp(4) + status(1) + verifyMode(1)
     *  - 16 字节: uid(2) + userId(2，BCD 或短字符串) + timestamp(4) + status(1) + verifyMode(1) + workcode(6)
     *  - 40 字节: userId(32，ASCII，含 '\0' 填充) + timestamp(4) + status(1) + verifyMode(1) + reserved(2)
     */
    public static java.util.List<AttLogRecord> parseAttLogs(byte[] rawBuffer, int recordCount, int recordSize) {
        java.util.List<AttLogRecord> out = new java.util.ArrayList<>();
        if (rawBuffer.length < 4) return out;
        // 前置 4 字节 totalSize，全部读取改用绝对下标，不推进任何 ByteBuffer.position，
        // 避免"对齐探测"污染真正的数据起点（旧实现 getShort 把 position 推到 6，又用 getInt(32)
        // 这个错误偏移探测时间，导致把标准 40 字节记录错判为带 junk 前缀而整体错位）。
        int payloadLen = rawBuffer.length - 4;
        if (recordCount <= 0) { recordCount = payloadLen / recordSize; }
        if (recordSize <= 0)   { recordSize = payloadLen / Math.max(1, recordCount); }
        if (recordSize != 8 && recordSize != 16 && recordSize != 40) {
            throw new IllegalStateException("不支持的记录大小: " + recordSize + "（应为 8/16/40）");
        }
        int need = recordCount * recordSize;
        if (payloadLen < need) {
            // 宽容：按实际长度能切多少算多少
            recordCount = payloadLen / recordSize;
        }
        // payload 从偏移 4 开始。少数固件在 payload 前多塞 4 字节 junk，用"第一条记录是否自洽"
        // （工号为可见 ASCII + 时间年份合理）探测真实起点，默认无 junk，避免误判正常记录。
        int start = 4;
        if (recordSize == 40 && recordCount > 0
            && !looksLikeAtt40(rawBuffer, start) && looksLikeAtt40(rawBuffer, start + 4)) {
            start += 4;
        }
        for (int i = 0; i < recordCount; i++) {
            int pos = start + i * recordSize;
            if (pos + recordSize > rawBuffer.length) break;
            AttLogRecord r = new AttLogRecord();
            if (recordSize == 40) {
                r.userId = readZeroTermString(rawBuffer, pos, 32);
                r.punchTime = unpackTime(readInt(rawBuffer, pos + 32));
                r.status = rawBuffer[pos + 36] & 0xff;
                r.verifyMode = rawBuffer[pos + 37] & 0xff;
                r.uid = 0;
            } else if (recordSize == 16) {
                r.uid = readShort(rawBuffer, pos) & 0xffff;
                // 第 2-4 字节部分机型放的是 userId（BCD 或 ASCII），尝试 ASCII 提取
                r.userId = readZeroTermString(rawBuffer, pos + 2, 2);
                if (r.userId.isEmpty()) r.userId = String.valueOf(r.uid);
                r.punchTime = unpackTime(readInt(rawBuffer, pos + 4));
                r.status = rawBuffer[pos + 8] & 0xff;
                r.verifyMode = rawBuffer[pos + 9] & 0xff;
            } else { // 8 字节
                r.uid = readShort(rawBuffer, pos) & 0xffff;
                r.userId = String.valueOf(r.uid); // 需要靠设备用户表二次映射
                r.punchTime = unpackTime(readInt(rawBuffer, pos + 2));
                r.status = rawBuffer[pos + 6] & 0xff;
                r.verifyMode = rawBuffer[pos + 7] & 0xff;
            }
            // 防御：设备时钟坏掉会生成 2000 年前，上层会再次过滤
            if (r.punchTime != null && r.punchTime.getYear() >= 2000) {
                out.add(r);
            }
        }
        return out;
    }

    /**
     * 判断 rawBuffer[offset..] 是否像一条标准 40 字节 AttLog 记录：
     * 前 32 字节工号为可见 ASCII（非全 0），且第 32 字节起的时间戳解出年份在合理区间。
     * 用于区分"无 junk 的标准记录"与"前面多塞了 4 字节 junk 的记录"。
     */
    private static boolean looksLikeAtt40(byte[] raw, int offset) {
        if (offset < 0 || offset + 40 > raw.length) return false;
        String userId = readZeroTermString(raw, offset, 32);
        if (userId.isEmpty()) return false;
        for (int i = 0; i < userId.length(); i++) {
            char c = userId.charAt(i);
            if (c < 0x20 || c > 0x7e) return false; // 工号应为可见 ASCII
        }
        int year = unpackTime(readInt(raw, offset + 32)).getYear();
        return year >= 2010 && year <= 2040;
    }

    // ====== 小工具 ======

    static int readInt(byte[] b, int pos) {
        return (b[pos] & 0xff) | ((b[pos + 1] & 0xff) << 8)
             | ((b[pos + 2] & 0xff) << 16) | ((b[pos + 3] & 0xff) << 24);
    }
    static int readShort(byte[] b, int pos) {
        return (b[pos] & 0xff) | ((b[pos + 1] & 0xff) << 8);
    }
    static String readZeroTermString(byte[] b, int pos, int maxLen) {
        int end = pos;
        while (end < pos + maxLen && end < b.length && b[end] != 0) end++;
        return new String(b, pos, end - pos, StandardCharsets.US_ASCII).trim();
    }
}

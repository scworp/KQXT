package com.att.protocol;

import com.att.protocol.ZK4370Protocol.*;
import static com.att.protocol.ZK4370Protocol.*;
import com.att.util.PullLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ZKTeco 4370 协议客户端（零新增依赖）。
 *
 * 传输层说明（2026-12-09 实测修正）：
 *  - 中控设备对 4370 端口的支持分两种：老固件/多数 xFace 系列走 <b>UDP</b>，部分机型支持 TCP。
 *    实测 xFace600 上 TCP 握手无响应甚至被 RST，而 UDP 立即返回 2005/2000 —— 因此默认 AUTO：先 UDP 再 TCP。
 *  - 设备若设置了「通讯密码(commKey)」，握手返回 CMD_ACK_UNAUTH(2005)，必须再发 CMD_AUTH。
 *    认证载荷不是简单的 高16位/低16位 拼接，而是：
 *      k = Σ(key 的四个字节，高位在前)；k = (k + sessionId) ^ ticks(默认 50)
 *      这与其官方 SDK/pyzk 的 make_commkey 一致；原实现用 hi/lo 拼接，设备必然拒绝。
 */
public class ZK4370Client implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(ZK4370Client.class);

    /** 传输方式：AUTO=先 UDP 后 TCP（推荐），UDP/TCP 为强制 */
    public enum Transport { AUTO, UDP, TCP }

    public static class Options {
        public String host;
        public int port = 4370;
        public int commKey = 0;     // 0 = 无密码
        public int timeoutMs = 5000;
        public int maxReadMs = 30000;
        /** 单次批量读累计字节上限（D-9）；超出立即中止，避免恶意设备撑爆堆 */
        public int maxBulkBytes = PullLimits.MAX_BULK_READ_BYTES;
        public Transport transport = Transport.AUTO;
        public int udpRetries = 3;  // UDP 丢包重发次数（设备单连接/限流时首包常丢）
    }

    /** 设备要求通信密码但认证未通过 */
    public static class NeedCommKeyException extends IOException {
        public NeedCommKeyException(String msg) { super(msg); }
    }

    private final Options opt;
    private Link link;
    private String transportName = "";
    private int sessionId = 0;
    private int replyId = 1;

    public ZK4370Client(Options opt) {
        this.opt = opt;
    }

    /** 实际使用的传输方式（UDP/TCP），未连接时为空 */
    public String getTransportName() { return transportName; }

    /**
     * 建立连接 + 握手（CMD_CONNECT），必要时完成 commKey 认证，返回设备下发的 sessionId
     */
    public int connect() throws IOException {
        List<Transport> order = opt.transport == Transport.AUTO
            ? List.of(Transport.UDP, Transport.TCP)
            : List.of(opt.transport);
        IOException last = null;
        for (Transport t : order) {
            Link candidate = null;
            try {
                candidate = (t == Transport.UDP) ? new UdpLink() : new TcpLink();
                Packet p = candidate.exchange(new Packet(CMD_CONNECT, 0, replyId++, new byte[0]));
                if (p.command == CMD_ACK_UNAUTH) {
                    // 设备要求认证：用当前配置的 key 尝试（含 key=0 场景，部分设备设了空密码仍返回 2005）
                    sessionId = p.sessionId;
                    Packet ap = candidate.exchange(new Packet(CMD_AUTH, sessionId, replyId++,
                        commKeyPayload(opt.commKey, sessionId)));
                    if (ap.command != CMD_ACK_OK) {
                        throw new NeedCommKeyException(
                            "设备已启用通讯密码（commKey），当前密码不正确或未填写。"
                                + "请在设备管理里填写该设备的通讯密码（设备菜单：通讯设置 → 安全 → 通讯密码）");
                    }
                    if (ap.sessionId != 0) sessionId = ap.sessionId;
                } else if (p.command != CMD_ACK_OK) {
                    throw new IOException("设备握手失败: ack=" + p.command + "（" + ackText(p.command) + "）");
                } else {
                    sessionId = p.sessionId;
                }
                this.link = candidate;
                this.transportName = t.name();
                return sessionId;
            } catch (NeedCommKeyException e) {
                closeQuietly(candidate);
                throw e;   // 换传输方式没有意义
            } catch (IOException e) {
                closeQuietly(candidate);
                last = e;
                if (opt.transport == Transport.AUTO) {
                    log.info("4370 {} 通过 {} 连接失败（{}），尝试下一种传输", opt.host, t, e.getMessage());
                }
            }
        }
        throw last != null ? last : new IOException("无法连接设备 " + opt.host + ":" + opt.port);
    }

    // ====== 握手/认证辅助 ======

    /**
     * commKey 认证载荷，对应官方 commpro.c 的 MakeKey（与 pyzk make_commkey 逐字节一致）：
     * <pre>
     *   k = reverseBits32(key) + session                       // 32 位反比特后加会话号（按 32 位回绕）
     *   c = k 的四字节(小端) 分别 ^ 'Z'(0x5A) 'K'(0x4B) 'S'(0x53) 'O'(0x4F)
     *   交换两个 16 位半字：out = [c2, c3, c0, c1]             // 注意：字节整体右移两位
     *   ticks = 50：out = [c2^50, c3^50, 50, c1^50]            // 第 3 字节被 ticks 直接覆盖
     * </pre>
     * 早期实现按"字节累加 + 整体异或 ticks"计算，与设备端算法不同，
     * 会导致**任何密码（含正确的）都被回 2005 拒绝**，已按权威实现改正。
     */
    public static byte[] commKeyPayload(int key, int session) {
        int ticks = 50;
        int k = Integer.reverse(key) + session;   // int 加法天然按 32 位回绕，与 C 一致
        byte c0 = (byte) (k & 0xff);
        byte c1 = (byte) ((k >>> 8) & 0xff);
        byte c2 = (byte) ((k >>> 16) & 0xff);
        byte c3 = (byte) ((k >>> 24) & 0xff);
        c0 ^= 'Z';
        c1 ^= 'K';
        c2 ^= 'S';
        c3 ^= 'O';
        byte b = (byte) (ticks & 0xff);
        return new byte[]{(byte) (c2 ^ b), (byte) (c3 ^ b), b, (byte) (c1 ^ b)};
    }

    /**
     * 解析设备通讯密码字符串。
     * 设备菜单里显示的是十进制数字，因此纯数字按十进制解析；含 a-f 的按十六进制解析（兼容旧录入）。
     */
    public static int parseCommKey(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty()) return 0;
        try {
            if (s.matches("[0-9]+")) return Integer.parseInt(s);
            return Integer.parseUnsignedInt(s, 16);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String ackText(int ack) {
        switch (ack) {
            case CMD_ACK_OK: return "成功";
            case CMD_ACK_ERROR: return "设备返回错误";
            case CMD_ACK_DATA: return "数据";
            case CMD_ACK_UNAUTH: return "需要通讯密码";
            default: return "未知应答";
        }
    }

    // ====== 传输实现 ======

    private interface Link extends Closeable {
        Packet exchange(Packet req) throws IOException;
    }

    /** UDP：设备默认传输方式，直接收发 UDP 数据包 */
    private final class UdpLink implements Link {
        private final DatagramSocket ds;

        UdpLink() throws IOException {
            ds = new DatagramSocket();
            // connect 后内核只投递该对端的数据报，天然过滤其它来源
            ds.connect(new InetSocketAddress(opt.host, opt.port));
            ds.setSoTimeout(opt.timeoutMs);
        }

        @Override
        public Packet exchange(Packet req) throws IOException {
            byte[] frame = ZK4370Protocol.encodeUdp(req);
            IOException last = new IOException("等待设备响应超时 host=" + opt.host);
            for (int attempt = 0; attempt <= opt.udpRetries; attempt++) {
                try {
                    ds.send(new DatagramPacket(frame, frame.length));
                } catch (IOException e) {
                    throw new IOException("UDP 发送失败: " + e.getMessage(), e);
                }
                try {
                    byte[] buf = new byte[65535];
                    DatagramPacket in = new DatagramPacket(buf, buf.length);
                    ds.receive(in);
                    if (in.getLength() < HEADER_UDP_LEN) continue;
                    return ZK4370Protocol.decodeUdp(Arrays.copyOf(buf, in.getLength()));
                } catch (SocketTimeoutException e) {
                    last = new IOException("等待设备响应超时 host=" + opt.host
                        + "（已重发 " + (attempt + 1) + " 次，设备可能被其它软件占用或限流）");
                }
            }
            throw last;
        }

        @Override
        public void close() {
            try { ds.close(); } catch (Exception ignore) {}
        }
    }

    /** TCP：旧实现保留，部分固件/端口转发场景仍可用 */
    private final class TcpLink implements Link {
        private Socket sock;
        private OutputStream out;
        private InputStream in;

        TcpLink() throws IOException {
            sock = new Socket();
            sock.connect(new InetSocketAddress(opt.host, opt.port), opt.timeoutMs);
            sock.setSoTimeout(opt.timeoutMs);
            // 部分 JDK 默认走 IPv6 导致设备无响应，显式强制 IPv4
            if (sock.getInetAddress() instanceof java.net.Inet6Address) {
                try { sock.close(); } catch (IOException ignore) {}
                sock = new Socket();
                sock.connect(new InetSocketAddress(resolveIPv4(opt.host), opt.port), opt.timeoutMs);
                sock.setSoTimeout(opt.timeoutMs);
            }
            out = sock.getOutputStream();
            in = sock.getInputStream();
        }

        @Override
        public Packet exchange(Packet request) throws IOException {
            byte[] frame = ZK4370Protocol.encodeTcp(request);
            out.write(frame);
            out.flush();
            return recvResponse();
        }

        /** 单帧上限：防止异常/恶意设备无限发送导致内存耗尽 */
        private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

        private Packet recvResponse() throws IOException {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(8192);
            long deadline = System.currentTimeMillis() + opt.timeoutMs;
            byte[] tmp = new byte[8192];
            while (System.currentTimeMillis() < deadline) {
                int n;
                try { n = in.read(tmp); } catch (SocketTimeoutException e) { n = -1; }
                if (n <= 0) break;
                baos.write(tmp, 0, n);
                ByteBuffer buf = ByteBuffer.wrap(baos.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                Packet p = decodeTcp(buf);
                if (p != null) return p;
                if (baos.size() > MAX_FRAME_BYTES) {
                    throw new IOException("设备响应帧超过上限 " + MAX_FRAME_BYTES + " 字节 host=" + opt.host);
                }
            }
            throw new IOException("等待设备响应超时或断开 host=" + opt.host + " buf=" + baos.size());
        }

        @Override
        public void close() {
            try { if (sock != null) sock.close(); } catch (IOException ignore) {}
        }
    }

    // ====== 业务命令 ======

    /**
     * 解析 CMD_GET_FREE_SIZES 返回。
     *
     * <p>实测 xFace600（Ver 6.60）返回 <b>112 字节 = 28 个 int32</b>，字段偏移与 pyzk 一致：
     * <pre>
     *   ints[4]=用户数  ints[6]=指纹数  ints[8]=考勤记录数  ints[12]=卡数
     *   ints[14]=指纹容量 ints[15]=用户容量 ints[16]=记录容量
     *   偏移 80 起为 3 个 int32 的人脸信息：faces, ?, faces_cap
     * </pre>
     * 早期实现把前 8 字节当 4 个 short 读，**恒得全 0**，
     * 导致 getAttLogs() 里 {@code recordCount == 0} 直接返回空 —— 设备有数据也永远抓不到。
     *
     * @return {users, records, fingers, recordsCap, faces}
     */
    public static int[] parseFreeSizes(byte[] d) {
        int[] out = new int[5];
        if (d == null) return out;
        ByteBuffer bb = ByteBuffer.wrap(d).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (d.length >= 80) {
            out[0] = bb.getInt(4 * 4);   // users
            out[1] = bb.getInt(8 * 4);   // records
            out[2] = bb.getInt(6 * 4);   // fingers
            out[3] = bb.getInt(16 * 4);  // records capacity
            if (d.length >= 92) out[4] = bb.getInt(80);  // faces
        } else if (d.length >= 16) {
            // 老固件兜底：{users, fingers, records, capacity}
            out[0] = bb.getInt(0);
            out[2] = bb.getInt(4);
            out[1] = bb.getInt(8);
            out[3] = bb.getInt(12);
        }
        return out;
    }

    /**
     * 获取记录总数与容量（CMD_GET_FREE_SIZES）。
     * count[0]=用户数 count[1]=记录数 count[2]=指纹数 count[3]=记录容量 count[4]=人脸数
     */
    public int[] getFreeSizes() throws IOException {
        Packet p = exchange(new Packet(CMD_GET_FREE_SIZES, sessionId, replyId++, new byte[0]));
        if (p.command != CMD_ACK_OK) throw new IOException("GET_FREE_SIZES 失败 ack=" + p.command);
        return parseFreeSizes(p.data);
    }

    /** 读固件版本 */
    public String getVersion() throws IOException {
        Packet p = exchange(new Packet(CMD_GET_VERSION, sessionId, replyId++, new byte[0]));
        return new String(p.data, java.nio.charset.StandardCharsets.US_ASCII).trim();
    }

    /**
     * 读全量 AttLog 打卡流水。
     * 自动选择新旧固件协议：先尝试 1503/1504，不支持时回退 13+1500/1501。
     */
    public List<AttLogRecord> getAttLogs() throws IOException {
        int[] sizes = getFreeSizes();
        int recordCount = sizes[1];
        if (recordCount == 0) return new ArrayList<>();

        byte[] raw;
        try {
            raw = bulkRead(_CMD_PREPARE_BUFFER, _CMD_READ_BUFFER, recordCount);
        } catch (IOException e) {
            log.info("1503/1504 批量读失败，回退旧协议 13+1500/1501 ({}): {}", opt.host, e.getMessage());
            raw = oldStyleRead(recordCount);
        }
        if (raw == null || raw.length < 4) return new ArrayList<>();

        int payloadLen = raw.length - 4;
        int recordSize = payloadLen / Math.max(1, recordCount);
        if (recordSize != 8 && recordSize != 16 && recordSize != 40) {
            recordSize = payloadLen == 0 ? 0
                : (payloadLen % 40 == 0 ? 40 : payloadLen % 16 == 0 ? 16 : payloadLen % 8 == 0 ? 8 : 0);
            if (recordSize == 0) {
                throw new IOException("无法判定记录大小: payloadLen=" + payloadLen + " recordCount=" + recordCount);
            }
        }
        exchange(new Packet(CMD_FREE_DATA, sessionId, replyId++, new byte[0]));

        List<AttLogRecord> logs = parseAttLogs(raw, recordCount, recordSize);

        // 8/16 字节记录 userId 缺失，需要二次查用户表补全
        if (recordSize != 40) {
            try {
                java.util.Map<Integer, String> uidMap = uidToUserId();
                for (AttLogRecord r : logs) {
                    if (r.userId != null && (r.userId.isEmpty() || r.userId.equals(String.valueOf(r.uid)))) {
                        String mapped = uidMap.get(r.uid);
                        if (mapped != null) r.userId = mapped;
                    }
                }
            } catch (IOException e) {
                log.warn("用户表拉取失败，userId 可能缺失: {}", e.getMessage());
            }
        }
        return logs;
    }

    private byte[] bulkRead(int prepareCmd, int readCmd, int recordCount) throws IOException {
        Packet prep = exchange(new Packet(prepareCmd, sessionId, replyId++, new byte[0]));
        if (prep.command != CMD_ACK_OK && prep.command != CMD_ACK_DATA) {
            throw new IOException("prepareBuffer 失败 ack=" + prep.command);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + opt.maxReadMs;
        while (System.currentTimeMillis() < deadline) {
            Packet p = exchange(new Packet(readCmd, sessionId, replyId++, new byte[0]));
            if (p.command != CMD_ACK_DATA) {
                if (p.command == CMD_ACK_OK) break;
                throw new IOException("readBuffer 异常 ack=" + p.command);
            }
            if (p.data.length == 0) break;
            appendCapped(baos, p.data, opt.maxBulkBytes, "批量读");
        }
        return baos.toByteArray();
    }

    private byte[] oldStyleRead(int recordCount) throws IOException {
        Packet rrq = exchange(new Packet(CMD_ATTLOG_RRQ, sessionId, replyId++, new byte[0]));
        if (rrq.command == CMD_ACK_DATA) return rrq.data;
        if (rrq.command != CMD_ACK_OK) throw new IOException("CMD_ATTLOG_RRQ 失败 ack=" + rrq.command);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + opt.maxReadMs;
        while (System.currentTimeMillis() < deadline) {
            Packet p = exchange(new Packet(CMD_DATA, sessionId, replyId++, new byte[0]));
            if (p.command != CMD_ACK_DATA) {
                if (p.command == CMD_ACK_OK) break;
                throw new IOException("旧 1501 异常 ack=" + p.command);
            }
            if (p.data.length == 0) break;
            appendCapped(baos, p.data, opt.maxBulkBytes, "旧协议流水读");
        }
        return baos.toByteArray();
    }

    /** D-9：批量读累加字节硬上限；单测可直接调用此纯函数验证边界 */
    static void appendCapped(ByteArrayOutputStream baos, byte[] data, int maxBytes, String label)
        throws IOException {
        if (data == null || data.length == 0) return;
        if (baos.size() > maxBytes - data.length) {
            throw new IOException(label + "超过 " + maxBytes + " 字节上限，已中止拉取");
        }
        baos.write(data);
    }

    private java.util.Map<Integer, String> uidToUserId() throws IOException {
        java.util.Map<Integer, String> map = new java.util.HashMap<>();
        byte[] marker = new byte[]{ 'u', 's', 'e', 'r', 's', 0 };
        Packet prep = exchange(new Packet(CMD_DB_RRQ, sessionId, replyId++, marker));
        if (prep.command != CMD_ACK_OK && prep.command != CMD_ACK_DATA) return map;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + opt.maxReadMs;
        while (System.currentTimeMillis() < deadline) {
            Packet p = exchange(new Packet(CMD_DATA, sessionId, replyId++, new byte[0]));
            if (p.command != CMD_ACK_DATA) {
                if (p.command == CMD_ACK_OK) break;
                return map;
            }
            if (p.data.length == 0) break;
            appendCapped(baos, p.data, opt.maxBulkBytes, "用户表读");
        }
        byte[] raw = baos.toByteArray();
        int entry = 28;
        if (raw.length > 4 && (raw.length - 4) % 72 == 0) entry = 72;
        else if (raw.length > 4 && (raw.length - 4) % 16 == 0) entry = 16;
        int count = raw.length < 4 ? 0 : (raw.length - 4) / entry;
        ByteBuffer bb = ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (bb.remaining() >= 4) bb.getInt();
        for (int i = 0; i < count; i++) {
            if (bb.remaining() < entry) break;
            int uid = bb.getShort() & 0xffff;
            byte[] userIdBytes = new byte[Math.min(9, bb.remaining() - 1)];
            bb.get(userIdBytes);
            String userId = new String(userIdBytes, java.nio.charset.StandardCharsets.US_ASCII).split("\0")[0].trim();
            bb.position(bb.position() + entry - 2 - userIdBytes.length);
            if (!userId.isEmpty()) map.put(uid, userId);
        }
        exchange(new Packet(CMD_FREE_DATA, sessionId, replyId++, new byte[0]));
        return map;
    }

    private Packet exchange(Packet req) throws IOException {
        if (link == null) throw new IOException("未连接设备");
        return link.exchange(req);
    }

    // ====== 断开 ======

    public void disconnect() {
        if (link == null) return;
        try {
            if (sessionId != 0) {
                link.exchange(new Packet(CMD_EXIT, sessionId, replyId++, new byte[0]));
            }
        } catch (Exception ignore) {
        }
        close();
    }

    @Override
    public void close() {
        closeQuietly(link);
        link = null;
        sessionId = 0;
    }

    private static void closeQuietly(Link l) {
        if (l != null) {
            try { l.close(); } catch (Exception ignore) {}
        }
    }

    // ====== 健康测试 ======

    /** 探测结果：区分「不可达」「需要通讯密码」「握手成功」三种情况 */
    public static class PingResult {
        public boolean ok;
        public boolean reachable;
        public boolean authRequired;
        public String version;
        public String error;
        public String transport;
    }

    public static PingResult quickPingDetail(String host, int port, int commKey) {
        Options o = new Options();
        o.host = host;
        o.port = port;
        o.commKey = commKey;
        o.timeoutMs = 4000;
        o.udpRetries = 2;
        PingResult r = new PingResult();
        ZK4370Client c = new ZK4370Client(o);
        try {
            c.connect();
            r.ok = true;
            r.reachable = true;
            r.transport = c.getTransportName();
            try {
                String v = c.getVersion();
                r.version = (v == null || v.isBlank()) ? "ok" : v;
            } catch (IOException ignore) {
                r.version = "ok";
            }
            c.disconnect();
        } catch (NeedCommKeyException e) {
            r.reachable = true;
            r.authRequired = true;
            r.error = e.getMessage();
        } catch (Throwable th) {
            r.error = th.getClass().getSimpleName() + ": " + th.getMessage();
            boolean refused = th instanceof java.net.ConnectException;
            r.reachable = !refused;
        } finally {
            c.close();
        }
        if (!r.ok && r.error == null) r.error = "设备不可达";
        log.info("4370 健康探测 {}:{} -> ok={} transport={} auth={} err={}",
            host, port, r.ok, r.transport, r.authRequired, r.error);
        return r;
    }

    /** 兼容旧调用：成功返回版本号，失败返回 null */
    public static String quickPing(String host, int port) {
        PingResult r = quickPingDetail(host, port, 0);
        return r.ok ? r.version : null;
    }

    /** DNS 解析优先 IPv4 地址 */
    private static java.net.InetAddress resolveIPv4(String host) throws java.net.UnknownHostException {
        java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
        for (java.net.InetAddress a : all) {
            if (a instanceof java.net.Inet4Address) return a;
        }
        return all[0];
    }
}

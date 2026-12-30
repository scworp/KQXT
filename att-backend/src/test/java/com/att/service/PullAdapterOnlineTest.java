package com.att.service;

import com.att.dto.WebhookDTO;
import com.att.entity.AttDevice;
import com.att.entity.AttPerson;
import com.att.protocol.ZK4370Client;
import com.att.protocol.ZK4370Client.Options;
import com.att.protocol.ZK4370Protocol.AttLogRecord;
import com.att.util.PullLimits;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 拉取适配器 pull() 级单测（D-5 在线语义 + D-9 分页硬上限）。
 * 用假 HTTP 响应/假 4370 客户端替代真设备，覆盖此前"147 单测 + 580 回归全部漏网"的分支。
 */
class PullAdapterOnlineTest {

    private static final DateTimeFormatter DAHUA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter HIK_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static AttDevice device(String mode) {
        AttDevice d = new AttDevice();
        d.setId(1L);
        d.setMachineNo("TEST-" + mode);
        d.setDeviceIp("127.0.0.1");
        d.setPullMode(mode);
        d.setHttpPort(80);
        d.setHttpUser("admin");
        return d;
    }

    private static AttPersonService persons() {
        return new AttPersonService(null, null, null, null, null) {
            @Override
            public AttPerson getByAttNumber(String attNumber) { return null; }
        };
    }

    private static AttRecordService records() {
        return new AttRecordService(null, null, null, null, null, null, null, null, null, null) {
            @Override
            public boolean receiveWebhook(WebhookDTO dto) { return true; }
        };
    }

    /** 最小 HTTP 响应桩：只提供适配器用到的 status/body/headers */
    static final class Resp implements HttpResponse<String> {
        private final int status;
        private final String body;

        Resp(int status, String body) { this.status = status; this.body = body; }

        @Override public int statusCode() { return status; }
        @Override public HttpRequest request() { return null; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public String body() { return body; }
        @Override public Optional<javax.net.ssl.SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return URI.create("http://127.0.0.1/"); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    // ================= D-5 =================

    @Test
    @DisplayName("D-5 大华 HTTP 200 + found=0 仍判在线（此前空页被误标离线）")
    void dahuaEmptyPageStaysOnline() {
        DahuaCgiService svc = new DahuaCgiService(null, records(), persons()) {
            @Override
            protected HttpResponse<String> cgi(AttDevice d, String url, Duration timeout) {
                return new Resp(200, "found=0\r\n");
            }
        };
        ZK4370PullService.PullResult r = svc.pull(device("DAHUA"), true);
        assertTrue(r.online, r.message);
        assertTrue(r.message.contains("saved=0"), r.message);
    }

    @Test
    @DisplayName("D-5 大华非 200 仍判离线")
    void dahuaHttpErrorOffline() {
        DahuaCgiService svc = new DahuaCgiService(null, records(), persons()) {
            @Override
            protected HttpResponse<String> cgi(AttDevice d, String url, Duration timeout) {
                return new Resp(500, "boom");
            }
        };
        ZK4370PullService.PullResult r = svc.pull(device("DAHUA"), true);
        assertFalse(r.online);
        assertTrue(r.message.contains("HTTP 500"), r.message);
    }

    @Test
    @DisplayName("D-5 海康空事件仍判在线")
    void hikEmptyEventsStayOnline() {
        HikvisionIsapiService svc = new HikvisionIsapiService(null, records(), persons()) {
            @Override
            protected HttpResponse<String> isapi(AttDevice d, String url, String method, String body, Duration timeout) {
                return new Resp(200, "{\"AcsEvent\":{\"numOfMatches\":0,\"totalOccurrences\":0,\"InfoList\":[]}}");
            }
        };
        ZK4370PullService.PullResult r = svc.pull(device("HIK"), true);
        assertTrue(r.online, r.message);
    }

    @Test
    @DisplayName("D-5 4370 握手后读流水失败必须判离线（此前误标在线并刷新心跳）")
    void zkFailureAfterHandshakeIsOffline() {
        FakeZkService svc = new FakeZkService(true);
        ZK4370PullService.PullResult r = svc.pull(device("4370"), true);
        assertFalse(r.online, r.message);
        assertTrue(r.message.contains("CMD_ATTLOG_RRQ"), r.message);
    }

    @Test
    @DisplayName("D-5 4370 整次拉取成功才判在线")
    void zkFullSuccessIsOnline() {
        FakeZkService svc = new FakeZkService(false);
        ZK4370PullService.PullResult r = svc.pull(device("4370"), true);
        assertTrue(r.online, r.message);
        assertTrue(r.message.contains("OK"), r.message);
    }

    // ================= D-9 =================

    @Test
    @DisplayName("D-9 海康异常满页时受页数上限约束并标离线")
    void hikPageCapStopsAndMarksOffline() {
        String ts = LocalDateTime.now().minusHours(1).format(HIK_TIME);
        StringBuilder events = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            if (i > 0) events.append(',');
            events.append("{\"employeeNoString\":\"P").append(i).append("\",\"time\":\"").append(ts).append("\"}");
        }
        String body = "{\"AcsEvent\":{\"numOfMatches\":30,\"totalOccurrences\":999999,\"InfoList\":["
            + events + "]}}";
        HikvisionIsapiService svc = new HikvisionIsapiService(null, records(), persons()) {
            @Override
            protected HttpResponse<String> isapi(AttDevice d, String url, String method, String req, Duration timeout) {
                return new Resp(200, body);
            }
        };
        ZK4370PullService.PullResult r = svc.pull(device("HIK"), true);
        assertFalse(r.online, r.message);
        assertTrue(r.message.contains("安全上限"), r.message);
    }

    @Test
    @DisplayName("D-9 大华异常满页时受页数上限约束并标离线")
    void dahuaPageCapStopsAndMarksOffline() {
        String ts = LocalDateTime.now().minusHours(1).format(DAHUA_TIME);
        StringBuilder body = new StringBuilder("found=30\r\n");
        for (int i = 0; i < 30; i++) {
            body.append("records[").append(i).append("].UserID=P").append(i).append("\r\n")
                .append("records[").append(i).append("].CreateTime=").append(ts).append("\r\n");
        }
        DahuaCgiService svc = new DahuaCgiService(null, records(), persons()) {
            @Override
            protected HttpResponse<String> cgi(AttDevice d, String url, Duration timeout) {
                return new Resp(200, body.toString());
            }
        };
        ZK4370PullService.PullResult r = svc.pull(device("DAHUA"), true);
        assertFalse(r.online, r.message);
        assertTrue(r.message.contains("安全上限"), r.message);
    }

    @Test
    @DisplayName("D-9 总时限过期后单请求超时被压缩到 1ms")
    void requestTimeoutClampedToDeadline() {
        assertTrue(PullLimits.requestTimeout(System.currentTimeMillis() - 1, Duration.ofSeconds(15)).toMillis() <= 1);
        long left = PullLimits.requestTimeout(System.currentTimeMillis() + 3000, Duration.ofSeconds(15)).toMillis();
        assertTrue(left > 0 && left <= 3000, "left=" + left);
    }

    private static final class FakeClient extends ZK4370Client {
        private final boolean failAtLogs;

        FakeClient(Options opt, boolean fail) { super(opt); this.failAtLogs = fail; }

        @Override public int connect() { return 1; }
        @Override public String getVersion() { return "Ver 1.0"; }
        @Override public int[] getFreeSizes() { return new int[]{10, 10, 0, 0, 0}; }
        @Override public String getTransportName() { return "UDP"; }
        @Override public List<AttLogRecord> getAttLogs() throws IOException {
            if (failAtLogs) throw new IOException("CMD_ATTLOG_RRQ 失败 ack=2001");
            return List.of();
        }
        @Override public void disconnect() { }
        @Override public void close() { }
    }

    private static final class FakeZkService extends ZK4370PullService {
        private final boolean fail;

        FakeZkService(boolean fail) {
            super(null, records(), persons(), null);
            this.fail = fail;
        }

        @Override
        protected ZK4370Client newClient(Options o) { return new FakeClient(o, fail); }
    }
}

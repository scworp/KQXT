package com.att.service;

import com.att.dto.WebhookDTO;
import com.att.entity.AttDevice;
import com.att.entity.AttPerson;
import com.att.util.DeviceAddress;
import com.att.util.HttpDigest;
import com.att.util.LimitedBodyHandler;
import com.att.util.PullLimits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 海康威视考勤/门禁一体机 ISAPI HTTP 拉取适配器（2026-12-10 多品牌对接）。
 * <p>
 * 新款海康设备标配 ISAPI（HTTP + Digest 认证 + JSON），无需安装海康 SDK（C 库在 NAS Docker 不可用）。
 * 默认走门禁考勤事件接口 {@code POST /ISAPI/AccessControl/AcsEvent?format=json}（绝大多数考勤一体机支持），
 * 少数纯考勤型号只提供 {@code /ISAPI/Attendance/records}，可在设备上把"事件路径"改为该值。
 * <p>
 * <b>待真机验收</b>：无法在无海康设备的环境联调，固件差异（字段名/分页上限/时间格式）以真机日志为准修正。
 */
@Service
public class HikvisionIsapiService implements com.att.protocol.DevicePullAdapter {

    private static final Logger log = LoggerFactory.getLogger(HikvisionIsapiService.class);
    static final String MODE = "HIK";
    static final String DEFAULT_PATH = "/ISAPI/AccessControl/AcsEvent";
    private static final DateTimeFormatter ISAPI_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final int PAGE_SIZE = 30; // 海康 AcsEvent 单次上限常见 30/100，取保守值循环分页

    private final AttDeviceService deviceService;
    private final AttRecordService recordService;
    private final AttPersonService personService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public HikvisionIsapiService(AttDeviceService deviceService, AttRecordService recordService,
                                 AttPersonService personService) {
        this.deviceService = deviceService;
        this.recordService = recordService;
        this.personService = personService;
    }

    @Override
    public String mode() { return MODE; }

    /**
     * 海康事件路径校验（D-4 SSRF 加固）。
     * 该路径会被直接拼到 {@code http://ip:port} 之后；若允许 "@evil.example/x" 这类输入，
     * URI 会把设备地址解析成 userinfo、host 变成 evil.example，并把设备凭据发出去。
     * 因此只接受以 / 开头的相对路径，且限定为路径安全字符集。
     *
     * @return 错误信息；null 表示合法（含留空=用默认路径）
     */
    public static String validateHttpPath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String p = raw.trim();
        if (p.length() > 256) return "事件路径不能超过 256 字符";
        if (!p.startsWith("/")) return "事件路径必须以 / 开头（如 /ISAPI/AccessControl/AcsEvent）";
        if (p.startsWith("//")) return "事件路径不能以 // 开头（协议相对 URL 会改变目标主机）";
        if (!p.matches("^/[A-Za-z0-9/_.\\-%~]*$")) return "事件路径含非法字符（只允许字母数字及 / _ - . % ~）";
        if (p.contains("..")) return "事件路径不能包含 .. 目录穿越";
        return null;
    }

    @Override
    public ZK4370PullService.PullResult pull(AttDevice device, boolean manual) {
        ZK4370PullService.PullResult r = new ZK4370PullService.PullResult();
        if (!manual && device.getPullEnabled() != null && device.getPullEnabled() == 0) {
            r.message = "该设备已暂停自动抓取";
            return r;
        }
        String base = baseUrl(device);
        if (base == null) {
            r.message = "设备未配置 IP";
            markOffline(device);
            return r;
        }
        LocalDateTime watermark = device.getLastPullPunch();
        LocalDateTime start = watermark != null ? watermark.plusSeconds(1) : LocalDateTime.now().minusDays(1);
        LocalDateTime now = LocalDateTime.now();
        if (!start.isBefore(now)) {
            r.message = "OK saved=0 无新增记录";
            r.online = true;
            touch(device, r, watermark);
            return r;
        }
        try {
            String pathErr = validateHttpPath(device.getHttpPath());
            if (pathErr != null) {
                r.message = "事件路径配置非法: " + pathErr;
                log.warn("海康设备 {} 事件路径非法，已拒绝外连: {}", device.getDeviceIp(), pathErr);
                return r;
            }
            String path = device.getHttpPath() == null || device.getHttpPath().isBlank()
                ? DEFAULT_PATH : device.getHttpPath().trim();
            LocalDateTime maxPunch = watermark;
            int totalReported = -1;
            int position = 0;
            int pages = 0;
            long deadline = PullLimits.deadlineFrom(System.currentTimeMillis());
            while (true) {
                // D-9：总时限/页数/记录数三道硬闸；超限即停止分页并标离线，避免占住调度线程数小时
                if (pages >= PullLimits.MAX_HIK_PAGES || PullLimits.expired(deadline)
                    || r.saved + r.skipped >= PullLimits.MAX_RECORDS_PER_PULL) {
                    r.online = false;
                    r.message = "拉取超过安全上限（页数/时长/记录数），已停止并将设备标记离线";
                    markOffline(device);
                    touch(device, r, maxPunch);
                    return r;
                }
                pages++;
                String body = mapper.writeValueAsString(Map.of(
                    "AcsEventCond", Map.of(
                        "searchID", "att-" + device.getId() + "-" + System.currentTimeMillis(),
                        "searchResultPosition", position,
                        "maximumNumber", PAGE_SIZE,
                        "timeRangeList", List.of(Map.of(
                            "startTime", start.format(ISAPI_TIME),
                            "endTime", now.format(ISAPI_TIME))),
                        // 只取合法认证通过的刷卡事件，过滤报警/异常事件
                        "majorEventType", 0
                    )));
                HttpResponse<String> resp = isapi(device, base + path + "?format=json", "POST", body,
                    PullLimits.requestTimeout(deadline, Duration.ofSeconds(15)));
                if (resp.statusCode() == 404) {
                    r.message = "设备不支持事件路径 " + path + "（请在设备配置中改为 /ISAPI/Attendance/records 后重试）";
                    markOffline(device);
                    return r;
                }
                if (resp.statusCode() != 200) {
                    r.message = "ISAPI 返回 HTTP " + resp.statusCode() + "：" + snippet(resp.body());
                    markOffline(device);
                    return r;
                }
                JsonNode root = mapper.readTree(resp.body());
                JsonNode infoList = root.path("AcsEvent").path("InfoList");
                int matched = root.path("AcsEvent").path("numOfMatches").asInt(0);
                if (totalReported < 0) totalReported = root.path("AcsEvent").path("totalOccurrences").asInt(0);
                if (infoList.isArray()) {
                    for (JsonNode ev : infoList) {
                        String attNumber = ev.path("employeeNoString").asText(
                            ev.path("employeeNo").asText(""));
                        String timeStr = ev.path("time").asText("");
                        if (attNumber.isBlank() || timeStr.isBlank()) { r.skipped++; continue; }
                        LocalDateTime pt;
                        try { pt = LocalDateTime.parse(timeStr.trim(), ISAPI_TIME); }
                        catch (Exception e) { r.skipped++; continue; }
                        // 水位过滤（与 4370 同语义：删除视为最终意图，不补回）
                        if (watermark != null && !pt.isAfter(watermark)) { r.skipped++; continue; }
                        AttPerson person = personService.getByAttNumber(attNumber);
                        WebhookDTO dto = new WebhookDTO();
                        dto.setAttNumber(attNumber);
                        dto.setName(person != null ? person.getName()
                            : (ev.path("name").asText("").isBlank() ? attNumber : ev.path("name").asText()));
                        dto.setDepartment(person != null ? person.getDepartment() : "");
                        dto.setPunchTime(pt);
                        dto.setMachineNo(device.getMachineNo());
                        dto.setCompareMethod("ISAPI");
                        dto.setSerialNo("HIK-" + device.getId() + "-" + attNumber + "-" + timeStr);
                        boolean saved;
                        try { saved = recordService.receiveWebhook(dto, false); } catch (Exception ex) {
                            log.warn("海康入库异常 attNumber={}: {}", attNumber, ex.getMessage());
                            r.skipped++;
                            continue;
                        }
                        if (saved) {
                            r.saved++;
                            if (maxPunch == null || pt.isAfter(maxPunch)) maxPunch = pt;
                        } else r.skipped++;
                    }
                }
                r.online = true;
                // 分页推进：本页取满且还有剩余才继续
                if (matched < PAGE_SIZE) break;
                position += PAGE_SIZE;
                if (totalReported >= 0 && position >= totalReported) break;
            }
            r.message = String.format("OK saved=%d skipped=%d total=%d", r.saved, r.skipped, Math.max(totalReported, 0));
            // 整轮拉取成功后统一触发白名单生成，与真实打卡同批出现（不逐条抢跑）
            if (r.saved > 0) recordService.notifySyncBatchFinished();
            touch(device, r, maxPunch);
        } catch (Exception e) {
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            r.message = "连接/拉取失败: " + detail;
            markOffline(device);
            log.warn("海康拉取设备 {} 失败: {}", device.getDeviceIp(), detail);
            touch(device, r, null);
        }
        return r;
    }

    @Override
    public String testConnection(AttDevice device) {
        String base = baseUrl(device);
        if (base == null) return "设备未配置 IP";
        try {
            HttpResponse<String> resp = isapi(device, base + "/ISAPI/System/deviceInfo", "GET", null,
                Duration.ofSeconds(15));
            if (resp.statusCode() != 200) return "HTTP " + resp.statusCode() + "（401=账号密码错误；404=设备未开 ISAPI）";
            JsonNode root = mapper.readTree(resp.body());
            return null; // 成功
        } catch (Exception e) {
            return "连接失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    // ====== HTTP + Digest 认证 ======

    /** 构造设备 HTTP 基础地址（D-12：IPv6 自动加方括号，URI 合法） */
    public String baseUrl(AttDevice d) {
        if (d.getDeviceIp() == null || d.getDeviceIp().isBlank()) return null;
        return DeviceAddress.httpBase(d.getDeviceIp(), d.getHttpPort());
    }

    /**
     * 发送带 Digest 认证的 ISAPI 请求（401 挑战后自动带 Authorization 重发一次）。
     * protected + 可传入超时：单测可覆盖，且最后一页的请求超时会被压缩到剩余总时限内（D-9）。
     */
    protected HttpResponse<String> isapi(AttDevice d, String url, String method, String body, Duration timeout)
        throws Exception {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json");
        if ("POST".equals(method)) rb.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        else rb.GET();
        HttpResponse<String> resp = http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
        if (resp.statusCode() != 401) return resp;
        String auth = resp.headers().firstValue("WWW-Authenticate").orElse("");
        if (!auth.toLowerCase().contains("digest")) {
            // 设备可能允许 Basic
            rb.header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                (user(d) + ":" + pass(d)).getBytes(StandardCharsets.UTF_8)));
            if ("POST".equals(method)) rb.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            return http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
        }
        // D-14：海康与大华统一走 HttpDigest：每次随机 cnonce、qop 支持列表取首个支持项、
        // 兼容无 qop 的旧 RFC 2069 设备（旧实现复用挑战值/硬编码固定 cnonce）
        Map<String, String> ch = HttpDigest.parseChallenge(auth);
        URI u = URI.create(url);
        String uri = u.getRawPath() + (u.getRawQuery() != null ? "?" + u.getRawQuery() : "");
        String reqBody = "POST".equals(method) ? body : null;
        rb.header("Authorization", HttpDigest.buildAuthorization(
            user(d), pass(d), method, uri, reqBody, ch));
        if ("POST".equals(method)) rb.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
    }

    private String user(AttDevice d) { return d.getHttpUser() == null ? "admin" : d.getHttpUser(); }
    private String pass(AttDevice d) { return d.getHttpPass() == null ? "" : d.getHttpPass(); }

    private static String snippet(String s) {
        if (s == null) return "";
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    private void touch(AttDevice device, ZK4370PullService.PullResult r, LocalDateTime maxPunch) {
        try {
            AttDevice upd = new AttDevice();
            upd.setId(device.getId());
            upd.setLastPullTime(LocalDateTime.now());
            if (r.online) upd.setLastHeartbeat(LocalDateTime.now());
            upd.setOnline(r.online ? 1 : 0);
            if (r.online && maxPunch != null && (device.getLastPullPunch() == null || maxPunch.isAfter(device.getLastPullPunch()))) {
                upd.setLastPullPunch(maxPunch);
            }
            deviceService.update(upd);
        } catch (Exception e) { log.warn("更新海康设备状态失败: {}", e.getMessage()); }
    }

    private void markOffline(AttDevice device) {
        try {
            AttDevice upd = new AttDevice();
            upd.setId(device.getId());
            upd.setOnline(0);
            deviceService.update(upd);
        } catch (Exception ignore) {}
    }
}

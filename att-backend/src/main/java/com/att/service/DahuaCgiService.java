package com.att.service;

import com.att.dto.WebhookDTO;
import com.att.entity.AttDevice;
import com.att.entity.AttPerson;
import com.att.util.DeviceAddress;
import com.att.util.HttpDigest;
import com.att.util.LimitedBodyHandler;
import com.att.util.PullLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 大华考勤/门禁一体机 HTTP CGI 拉取适配器（2026-12-11 多品牌对接）。
 * <p>
 * 大华设备标配 CGI over HTTP + Digest 认证，无需安装大华 SDK：
 * <ul>
 *   <li>测试连接：{@code GET /cgi-bin/magicBox.cgi?action=getDeviceType}</li>
 *   <li>考勤记录：{@code GET /cgi-bin/recordFinder.cgi?action=doFindName&name=AttendanceRecord
 *       &condition.StartTime=yyyy-MM-dd HH:mm:ss&condition.EndTime=...}</li>
 * </ul>
 * 协议要点（以真机日志为准修正）：
 * <ul>
 *   <li>recordFinder <b>没有结果偏移量</b>，分页只能把 StartTime 前推到本页最新 CreateTime（含边界），
 *       用 RecNo 去重防止边界秒重复入库；</li>
 *   <li>响应为 key=value 文本，字段前缀固件差异较大，同时兼容
 *       {@code table.record.Item[n].X} 与 {@code records[n].X} 两种格式；</li>
 *   <li>考勤号优先取 UserID（回退 CardNo）；时间优先 CreateTimeRealUTC（Unix 秒，回退 CreateTime 文本）；
 *       协议没有可靠的进出方向字段 —— 与系统设计一致，打卡类型由系统按时间窗判定；</li>
 *   <li>记录查询路径可在设备上自定义（默认 AttendanceRecord，部分门禁机为 AccessControlCardRec）。</li>
 * </ul>
 * <p>
 * <b>待真机验收</b>：无大华真机环境，字段名/时间格式/分页上限按真机日志修正（与海康 ISAPI 同批次策略）。
 */
@Service
public class DahuaCgiService implements com.att.protocol.DevicePullAdapter {

    private static final Logger log = LoggerFactory.getLogger(DahuaCgiService.class);
    static final String MODE = "DAHUA";
    /** 记录查询的默认 CGI 查询串（设备可覆盖 name=AttendanceRecord → AccessControlCardRec） */
    static final String DEFAULT_QUERY = "action=doFindName&name=AttendanceRecord";
    private static final DateTimeFormatter DAHUA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    // 页数/时长/记录数上限统一由 PullLimits 定义（D-9），避免每页 15s × 200 页长时间占用调度线程

    private final AttDeviceService deviceService;
    private final AttRecordService recordService;
    private final AttPersonService personService;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public DahuaCgiService(AttDeviceService deviceService, AttRecordService recordService,
                           AttPersonService personService) {
        this.deviceService = deviceService;
        this.recordService = recordService;
        this.personService = personService;
    }

    @Override
    public String mode() { return MODE; }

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
            String query = device.getHttpPath() != null && !device.getHttpPath().isBlank()
                ? device.getHttpPath().trim() : DEFAULT_QUERY;
            // 处理历史脏配置：若把完整路径填进了 httpPath，剥掉前缀
            int cgi = query.indexOf("recordFinder.cgi?");
            if (cgi >= 0) query = query.substring(cgi + "recordFinder.cgi?".length());
            // 只填了记录类型名（如 AccessControlCardRec）→ 包装成完整查询参数
            if (!query.contains("action=")) query = "action=doFindName&name=" + query;

            LocalDateTime maxPunch = watermark;
            LocalDateTime pageStart = start;              // 分页游标：无 offset，靠前推 StartTime
            Set<String> seenRecNos = new HashSet<>();     // 边界秒去重
            long deadline = PullLimits.deadlineFrom(System.currentTimeMillis());
            int pages = 0;
            while (true) {
                // D-9：整次拉取的总时限、页数、记录数三道硬闸，任一超限即停止并标离线
                if (pages >= PullLimits.MAX_DAHUA_PAGES || PullLimits.expired(deadline)
                    || r.saved + r.skipped >= PullLimits.MAX_RECORDS_PER_PULL) {
                    r.online = false;
                    r.message = "拉取超过安全上限（页数/时长/记录数），已停止并将设备标记离线";
                    markOffline(device);
                    touch(device, r, maxPunch);
                    return r;
                }
                pages++;
                String url = base + "/cgi-bin/recordFinder.cgi?" + query
                    + "&condition.StartTime=" + enc(pageStart.format(DAHUA_TIME))
                    + "&condition.EndTime=" + enc(now.format(DAHUA_TIME));
                HttpResponse<String> resp = cgi(device, url,
                    PullLimits.requestTimeout(deadline, Duration.ofSeconds(15)));
                if (resp.statusCode() == 404) {
                    r.message = "设备不支持记录查询 " + query + "（门禁机可在设备配置中把查询改为 action=doFindName&name=AccessControlCardRec）";
                    markOffline(device);
                    return r;
                }
                if (resp.statusCode() != 200) {
                    r.message = "CGI 返回 HTTP " + resp.statusCode() + "：" + snippet(resp.body());
                    markOffline(device);
                    return r;
                }
                // D-5：HTTP 200 即证明设备可达；空结果（found=0）是正常空闲，不能标离线
                r.online = true;
                List<Map<String, String>> records = parseRecords(resp.body());
                if (records.isEmpty()) break;
                LocalDateTime newestInPage = null;
                int beforePage = r.saved + r.skipped;
                for (Map<String, String> rec : records) {
                    String attNumber = firstNonBlank(rec.get("UserID"), rec.get("CardNo"));
                    LocalDateTime pt = parseTime(rec);
                    if (attNumber == null || pt == null) { r.skipped++; continue; }
                    // 去重键：优先设备 RecNo；缺失时退化为「考勤号+秒」。
                    // 已知边界：同人同秒两条打卡（如掌纹+人脸连打）会丢一条 —— 与 ZK/HIK 现有
                    // 语义保持一致，且秒级重复卡对判定无影响（同窗口多次打卡取首卡），
                    // 待真机验收时确认固件是否始终下发 RecNo，再决定是否加细去重键。
                    String recNo = firstNonBlank(rec.get("RecNo"),
                        attNumber + "-" + (rec.get("CreateTimeRealUTC") != null
                            ? rec.get("CreateTimeRealUTC") : rec.get("CreateTime")));
                    if (recNo != null && !seenRecNos.add(recNo)) { r.skipped++; continue; }
                    // 水位过滤（与 4370/HIK 同语义：删除视为最终意图，不补回）
                    if (watermark != null && !pt.isAfter(watermark)) { r.skipped++; continue; }
                    if (pt.isAfter(now)) { r.skipped++; continue; } // 设备时钟超前，拒收
                    if (maxPunch == null || pt.isAfter(maxPunch)) maxPunch = pt;
                    if (newestInPage == null || pt.isAfter(newestInPage)) newestInPage = pt;
                    saveRecord(device, r, attNumber, pt, rec);
                }
                // 分页推进：游标前推到本页最新时刻（含边界，靠 RecNo 去重）。
                // 同一秒内跨页的记录不能因 newestInPage==pageStart 直接丢掉：只要本页有"新 seen 的记录"
                // 就用同一游标再取一页，靠 RecNo 去重终止；完全无新记录才结束，避免异常固件无限翻页。
                boolean newRecords = (r.saved + r.skipped) > beforePage;
                if (newestInPage == null || !newestInPage.isAfter(pageStart)) {
                    if (!newRecords) break;
                } else {
                    pageStart = newestInPage;
                }
            }
            r.message = String.format("OK saved=%d skipped=%d", r.saved, r.skipped);
            // 整轮拉取成功后统一触发白名单生成，与真实打卡同批出现（不逐条抢跑）
            if (r.saved > 0) recordService.notifySyncBatchFinished();
            touch(device, r, maxPunch);
        } catch (Exception e) {
            String detail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            r.message = "连接/拉取失败: " + detail;
            markOffline(device);
            log.warn("大华拉取设备 {} 失败: {}", device.getDeviceIp(), detail);
            touch(device, r, null);
        }
        return r;
    }

    @Override
    public String testConnection(AttDevice device) {
        String base = baseUrl(device);
        if (base == null) return "设备未配置 IP";
        try {
            HttpResponse<String> resp = cgi(device, base + "/cgi-bin/magicBox.cgi?action=getDeviceType",
                Duration.ofSeconds(15));
            if (resp.statusCode() == 401) return "HTTP 401：设备账号或密码错误";
            if (resp.statusCode() != 200) return "HTTP " + resp.statusCode() + "（设备未开 CGI/网络服务）";
            String body = resp.body();
            int i = body.indexOf("deviceType=");
            if (i < 0) return "设备已连接，但响应异常：" + snippet(body);
            return null; // 成功
        } catch (Exception e) {
            return "连接失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    // ====== 入库 ======

    private void saveRecord(AttDevice device, ZK4370PullService.PullResult r, String attNumber,
                            LocalDateTime pt, Map<String, String> rec) {
        AttPerson person = personService.getByAttNumber(attNumber);
        WebhookDTO dto = new WebhookDTO();
        dto.setAttNumber(attNumber);
        dto.setName(person != null ? person.getName() : firstNonBlank(rec.get("CardName"), attNumber));
        dto.setDepartment(person != null ? person.getDepartment() : "");
        dto.setPunchTime(pt);
        dto.setMachineNo(device.getMachineNo());
        dto.setCompareMethod("CGI");
        String stamp = rec.get("CreateTimeRealUTC") != null ? rec.get("CreateTimeRealUTC") : String.valueOf(pt);
        dto.setSerialNo("DAHUA-" + device.getId() + "-" + attNumber + "-" + stamp
            + (rec.get("RecNo") != null ? "-" + rec.get("RecNo") : ""));
        try {
            if (recordService.receiveWebhook(dto, false)) r.saved++;
            else r.skipped++;
        } catch (Exception ex) {
            log.warn("大华入库异常 attNumber={}: {}", attNumber, ex.getMessage());
            r.skipped++;
        }
    }

    // ====== 响应解析（key=value 文本，兼容两种前缀） ======

    /**
     * 解析 recordFinder 响应为记录列表。兼容：
     * table.record.Item[0].UserID=... 与 records[0].CardNo=...；顶层 found/table.TotalRecords 丢弃。
     */
    static List<Map<String, String>> parseRecords(String body) {
        List<Map<String, String>> list = new ArrayList<>();
        if (body == null) return list;
        Map<Integer, Map<String, String>> byIndex = new LinkedHashMap<>();
        for (String line : body.split("\r\n|\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String val = line.substring(eq + 1).trim();
            String idx = null, field = null;
            if (key.startsWith("table.record.Item[")) {          // table.record.Item[3].UserID
                int l = key.indexOf('['), r = key.indexOf(']');
                if (l >= 0 && r > l) {
                    idx = key.substring(l + 1, r);
                    field = key.substring(r + 1);                 // ".UserID" 或 ".CreateTime"
                    if (field.startsWith(".")) field = field.substring(1);
                }
            } else if (key.startsWith("records[")) {              // records[3].CardNo
                int l = key.indexOf('['), r = key.indexOf(']');
                if (l >= 0 && r > l) {
                    idx = key.substring(l + 1, r);
                    field = key.substring(r + 1);
                    if (field.startsWith(".")) field = field.substring(1);
                }
            }
            if (idx == null || field == null || field.isBlank()) continue;
            int i;
            try { i = Integer.parseInt(idx); } catch (NumberFormatException nfe) { continue; } // 非法索引行丢弃
            byIndex.computeIfAbsent(i, k -> new HashMap<>()).put(field, val);
        }
        // 按索引顺序输出
        List<Integer> keys = new ArrayList<>(byIndex.keySet());
        keys.sort(Integer::compareTo);
        for (Integer k : keys) list.add(byIndex.get(k));
        return list;
    }

    /** 时间：优先 CreateTimeRealUTC（Unix 秒，东八区），回退 CreateTime（yyyy-MM-dd HH:mm:ss） */
    static LocalDateTime parseTime(Map<String, String> rec) {
        String utc = rec.get("CreateTimeRealUTC");
        if (utc != null && !utc.isBlank() && utc.chars().allMatch(Character::isDigit)) {
            return LocalDateTime.ofEpochSecond(Long.parseLong(utc), 0, java.time.ZoneOffset.ofHours(8));
        }
        String t = rec.get("CreateTime");
        if (t == null || t.isBlank()) return null;
        try { return LocalDateTime.parse(t.trim(), DAHUA_TIME); }
        catch (Exception e) { return null; }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String snippet(String s) {
        if (s == null) return "";
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    // ====== HTTP + Digest 认证（大华标准认证方式，实现与海康同构、品牌各自演进） ======

    /** 构造设备 HTTP 基础地址（D-12：IPv6 自动加方括号，URI 合法） */
    public String baseUrl(AttDevice d) {
        if (d.getDeviceIp() == null || d.getDeviceIp().isBlank()) return null;
        return DeviceAddress.httpBase(d.getDeviceIp(), d.getHttpPort());
    }

    /**
     * 发送带 Digest 认证的 CGI 请求（401 挑战后自动带 Authorization 重发一次）。
     * protected 而非 private：单测可用假响应覆盖，验证 online 语义与分页上限（D-5/D-9）。
     */
    protected HttpResponse<String> cgi(AttDevice d, String url, Duration timeout) throws Exception {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET();
        HttpResponse<String> resp = http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
        if (resp.statusCode() != 401) return resp;
        String auth = resp.headers().firstValue("WWW-Authenticate").orElse("");
        if (!auth.toLowerCase().contains("digest")) {
            rb.header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                (user(d) + ":" + pass(d)).getBytes(StandardCharsets.UTF_8)));
            return http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
        }
        // D-14：统一走 HttpDigest（随机 cnonce、qop 列表取支持项、兼容 RFC 2069）
        Map<String, String> ch = HttpDigest.parseChallenge(auth);
        URI uri = URI.create(url);
        String pathUri = uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
        rb.header("Authorization", HttpDigest.buildAuthorization(
            user(d), pass(d), "GET", pathUri, null, ch));
        return http.send(rb.build(), new LimitedBodyHandler(PullLimits.MAX_RESPONSE_BYTES));
    }

    private String user(AttDevice d) { return d.getHttpUser() == null ? "admin" : d.getHttpUser(); }
    private String pass(AttDevice d) { return d.getHttpPass() == null ? "" : d.getHttpPass(); }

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
        } catch (Exception e) { log.warn("更新大华设备状态失败: {}", e.getMessage()); }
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

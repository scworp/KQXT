package com.att.controller;

import com.att.dto.WebhookDTO;
import com.att.entity.AttDevice;
import com.att.entity.AttPerson;
import com.att.service.AttDeviceService;
import com.att.service.AttPersonService;
import com.att.service.AttRecordService;
import com.att.service.OpLogService;
import com.att.util.ClientIpUtil;
import com.att.util.RateWindowLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 中控（ZKTeco）考勤机 Push通讯协议（ADMS/云考勤模式）对接端点。
 *
 * 设备端配置：菜单【云考勤/ADMS】→ 服务器地址填 http://<本机IP>:8082/iclock/
 * 交互流程（全部由设备主动发起）：
 *   1) GET  /iclock/getrequest?SN=设备序列号  —— 设备取服务器指令（心跳+握手）
 *      服务器返回指令文本：GET OPTION FROM / POST OPTIONS / POST ATTLOG
 *   2) POST /iclock/cdata?SN=设备序列号       —— 设备上报数据（OPTIONS配置、ATTLOG打卡流水）
 *      服务器返回 OK 确认，实现断点续传
 *   3) POST /iclock/devicecmd?SN=...           —— 设备上报服务器命令执行结果（本系统不下发命令）
 *   4) GET  /iclock/ping?SN=...                —— 部分固件的心跳
 *
 * 数据幂等：同一 SN+PIN+时间戳 重复推送自动去重（走 receiveWebhook 既有逻辑）
 * 打卡类型（上午签到/下午签到/下午下班）由系统时间窗判定，不依赖设备STATUS标签（已实测设备标签不可靠）
 */
@RestController
@RequestMapping("/iclock")
public class ZKPushController {

    private static final Logger log = LoggerFactory.getLogger(ZKPushController.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final int MAX_CDATA_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CDATA_LINES = 5000;
    /** 新 SN 自动注册：本机/IP 每分钟 10 台、全局 50 台、同一 SN 每分钟 3 次 */
    private static final int MAX_NEW_SN_PER_IP = 10;
    private static final int MAX_NEW_SN_GLOBAL = 50;
    private static final int MAX_NEW_SN_PER_SN = 3;
    private static final int MAX_CDATA_PER_IP = 600;
    private static final long RATE_WINDOW_MS = 60_000L;

    private final AttDeviceService deviceService;
    private final AttRecordService recordService;
    private final AttPersonService personService;
    private final OpLogService opLog;
    private final RateWindowLimiter registrationLimiter = new RateWindowLimiter(RATE_WINDOW_MS);
    private final RateWindowLimiter submitLimiter = new RateWindowLimiter(RATE_WINDOW_MS);

    /** 已完成初始化握手的设备SN（内存态；重启后设备重新握手，无副作用）。
     *  有界：异常/扫描场景可能产生大量不同 SN，超过上限时整体清空，避免内存无界增长 */
    private final Set<String> handshaked = ConcurrentHashMap.newKeySet();
    private static final int MAX_HANDSHAKE_SN = 5000;

    public ZKPushController(AttDeviceService deviceService, AttRecordService recordService,
                            AttPersonService personService, OpLogService opLog) {
        this.deviceService = deviceService;
        this.recordService = recordService;
        this.personService = personService;
        this.opLog = opLog;
    }

    /**
     * 设备取指令。无待下发命令时按协议返回 OK（参考 ZK Push/iClock 协议实现）；
     * 首次连接记录握手日志并触发设备注册。
     */
    @GetMapping(value = "/getrequest", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> getrequest(@RequestParam(required = false) String SN, HttpServletRequest req) {
        String clientIp = com.att.util.ClientIpUtil.resolve(req);
        if (SN != null && !SN.isBlank()) {
            registerDevice(SN, clientIp);
            if (!handshaked.contains(SN)) {
                if (handshaked.size() >= MAX_HANDSHAKE_SN) handshaked.clear();
                handshaked.add(SN);
                log.info("中控设备握手成功 SN={}, IP={}", SN, clientIp);
            }
        }
        return text("OK");
    }

    /**
     * 握手配置下发：设备以 GET /iclock/cdata?SN=xxx&options=all 请求初始化参数。
     * 该应答决定设备是否推送 ATTLOG（TransFlag/Realtime/TimeZone），缺失会导致设备只握手不传数据。
     */
    @GetMapping(value = "/cdata", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> cdataOptions(@RequestParam(required = false) String SN, HttpServletRequest req) {
        if (SN != null && !SN.isBlank()) registerDevice(SN, ClientIpUtil.resolve(req));
        String cfg = String.join("\r\n",
            "GET OPTION FROM: " + (SN == null ? "" : SN),
            "ATTLOGStamp=None",
            "OPERLOGStamp=None",
            "ATTPHOTOStamp=None",
            "ErrorDelay=30",
            "Delay=10",
            "TransTimes=00:00;14:05",
            "TransInterval=1",
            "TransFlag=TransData AttLog\tOpLog\tEnrollUser\tChgUser",
            "TimeZone=8",
            "Realtime=1",
            "Encrypt=None") + "\r\n";
        return text(cfg);
    }

    /**
     * 设备上报数据（OPTIONS配置 / ATTLOG打卡流水 / USERINFO人员 / OPLOG日志）。
     * 逐行解析，未识别行安全跳过；返回OK供设备断点续传。
     */
    @PostMapping(value = "/cdata", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> cdata(@RequestParam(required = false) String SN,
                                        HttpServletRequest req) throws IOException {
        String clientIp = ClientIpUtil.resolve(req);
        // D-8：先做频控，再读报文；无上限的 lines().collect() 会被超大 body 打爆内存
        if (!submitLimiter.allow("cdata-ip:" + clientIp, MAX_CDATA_PER_IP)) {
            log.warn("cdata 请求过于频繁，已拒绝 SN={} IP={}", SN, clientIp);
            return ResponseEntity.status(429).contentType(MediaType.TEXT_PLAIN).body("TOO MANY REQUESTS");
        }
        String body = readCdataBody(req);
        if (body == null) {
            log.warn("cdata 报文过大（>{})或行数过多（>{}），已拒绝 SN={} IP={}",
                MAX_CDATA_BYTES, MAX_CDATA_LINES, SN, clientIp);
            return ResponseEntity.status(413).contentType(MediaType.TEXT_PLAIN).body("PAYLOAD TOO LARGE");
        }
        if (SN == null || SN.isBlank()) {
            // 兼容SN在报文体首行的固件：~SerialNumber=xxx
            for (String line : body.split("\\r?\\n")) {
                if (line.startsWith("~SerialNumber=")) { SN = line.substring(14).trim(); break; }
            }
        }
        if (SN == null || SN.isBlank()) {
            log.warn("cdata缺少SN参数，忽略本次上报");
            return text("OK");
        }
        AttDevice device = registerDevice(SN, clientIp);
        if (device == null) {
            log.warn("新 SN={} 自动注册被频控拒绝 IP={}", SN, clientIp);
            return ResponseEntity.status(429).contentType(MediaType.TEXT_PLAIN).body("TOO MANY REQUESTS");
        }
        int saved = 0, skipped = 0;
        for (String rawLine : body.split("\\r?\\n")) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) continue;
            try {
                if (line.startsWith("~")) { parseOptions(device, line, SN, clientIp); continue; }
                String upper = line.toUpperCase();
                if (upper.startsWith("OPLOG") || upper.startsWith("OPTIONS")) continue;
                if (upper.startsWith("USERINFO")) { parseUserInfo(line, SN, clientIp); continue; }
                if (upper.startsWith("BIODATA") || upper.startsWith("PHOTO")) continue;
                // ATTLOG数据行：PIN<TAB>时间<TAB>状态<TAB>验证方式[<TAB>workcode...]
                // 兼容行首带"ATTLOG\t"前缀的固件
                String[] cols = line.split("\t");
                int i = 0;
                if (cols.length > 0 && "ATTLOG".equalsIgnoreCase(cols[0].trim())) i = 1;
                if (cols.length < i + 3) continue;   // 非打卡行，跳过
                String pin = cols[i].trim();
                String timeStr = cols[i + 1].trim();
                String status = cols[i + 2].trim();
                String verify = cols.length > i + 3 ? cols[i + 3].trim() : "";
                Boolean ok = savePunch(SN, device, pin, timeStr, status, verify);
                if (ok == null) { skipped++; continue; }   // 解析失败/缺PIN
                if (ok) saved++;
                else skipped++;   // 重复推送，幂等跳过
            } catch (Exception e) {
                log.warn("解析上报行失败 SN={}: {} -> {}", SN, line, e.getMessage());
                skipped++;
            }
        }
        if (saved + skipped > 0) {
            opLog.logSystem("DEVICE_PUNCH_PUSH", SN,
                "上报新增 " + saved + " 条，跳过 " + skipped + " 条 IP=" + clientIp, clientIp);
        }
        return text("OK");
    }

    /**
     * D-8：按字节与行数上限读取 cdata 报文。表单编码优先取容器解析出的 DATA 参数；
     * 原始报文逐行累加，超限立即返回 null（调用方回 413），绝不整体读入再判断。
     */
    private String readCdataBody(HttpServletRequest req) throws IOException {
        String body = req.getParameter("DATA");
        if (body == null) {
            StringBuilder sb = new StringBuilder();
            int bytes = 0;
            int lines = 0;
            try (BufferedReader reader = req.getReader()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (++lines > MAX_CDATA_LINES) return null;
                    int n = line.getBytes(StandardCharsets.UTF_8).length + 1;
                    if (bytes > MAX_CDATA_BYTES - n) return null;
                    sb.append(line).append('\n');
                    bytes += n;
                }
            }
            body = sb.toString();
        }
        // 兼容个别固件把未解析的 DATA= 前缀留在原始报文中
        if (body.startsWith("DATA=")) {
            body = java.net.URLDecoder.decode(body.substring(5), StandardCharsets.UTF_8);
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_CDATA_BYTES) return null;
        if (body.split("\\r?\\n", -1).length > MAX_CDATA_LINES) return null;
        return body;
    }

    /**
     * D-8：只有"此前未登记"的 SN 才需要限流 + 审计；已登记设备照常刷新心跳。
     * 限流分三层（单 SN / 来源 IP / 全局），任一超限即拒绝自动注册。
     */
    private AttDevice registerDevice(String sn, String ip) {
        if (sn == null || sn.isBlank()) return null;
        AttDevice existing = deviceService.findBySnOrMachineNo(sn);
        if (existing != null) {
            deviceService.getBySnAutoRegister(sn, ip);
            return existing;
        }
        if (!registrationLimiter.allow("sn:" + sn, MAX_NEW_SN_PER_SN)
            || !registrationLimiter.allow("ip:" + ip, MAX_NEW_SN_PER_IP)
            || !registrationLimiter.allow("all", MAX_NEW_SN_GLOBAL)) {
            return null;
        }
        AttDevice created = deviceService.getBySnAutoRegister(sn, ip);
        if (created != null) {
            opLog.logSystem("DEVICE_AUTO_REGISTER", sn, "首次推送自动注册 IP=" + ip, ip);
        }
        return created;
    }

    /** 设备上报命令执行结果；本系统不下发命令，确认即可 */
    @PostMapping(value = "/devicecmd", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> devicecmd(@RequestParam(required = false) String SN,
                                            HttpServletRequest req) {
        if (SN != null && !SN.isBlank()) registerDevice(SN, ClientIpUtil.resolve(req));
        return text("OK");
    }

    /** 心跳（协议约定应答 OK） */
    @GetMapping(value = {"/ping"}, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> ping(@RequestParam(required = false) String SN,
                                       HttpServletRequest req) {
        if (SN != null && !SN.isBlank()) registerDevice(SN, ClientIpUtil.resolve(req));
        return text("OK");
    }

    /** ADMS 3.0 注册握手：设备首次接入时请求，应答注册码 */
    @RequestMapping(value = "/registry", method = {RequestMethod.GET, RequestMethod.POST},
            produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> registry(HttpServletRequest req) {
        return text("RegistryCode=" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss")) + "\r\n");
    }

    /** ADMS 3.0 推送初始化：应答服务器参数，声明 TransTables 后设备才会实时推送打卡 */
    @RequestMapping(value = "/push", method = {RequestMethod.GET, RequestMethod.POST},
            produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> push(@RequestParam(required = false) String SN, HttpServletRequest req) {
        if (SN != null && !SN.isBlank()) registerDevice(SN, ClientIpUtil.resolve(req));
        String cfg = String.join("\r\n",
            "ServerVersion=3.0.1",
            "ServerName=ADMS",
            "PushVersion=3.0.1",
            "ErrorDelay=10",
            "RequestDelay=3",
            "TransInterval=1",
            "TransTables=User Transaction Facev7 templatev10",
            "TimeZone=8",
            "RealTime=1",
            "TimeoutSec=10") + "\r\n";
        return text(cfg);
    }

    // ---------------- 内部解析 ----------------

    /** 保存一条打卡：PIN→考勤号码，姓名查人员表（查不到用PIN占位），走既有幂等+时间窗判定 */
    private Boolean savePunch(String SN, AttDevice device, String pin, String timeStr,
                              String status, String verify) {
        if (pin == null || pin.isBlank()) return null;
        LocalDateTime punchTime = parseTime(timeStr);
        if (punchTime == null) { log.warn("打卡时间无法解析: {}", timeStr); return null; }
        // 与 webhook 入口一致的时钟质检：出厂默认时间/未来时间丢弃
        if (punchTime.getYear() <= 2000 || punchTime.isAfter(LocalDateTime.now().plusMinutes(5))) {
            log.warn("丢弃异常时间打卡 SN={} PIN={} {}", SN, pin, timeStr);
            return false;
        }
        try {
            AttPerson p = personService.getByAttNumber(pin);
            WebhookDTO dto = new WebhookDTO();
            dto.setAttNumber(pin);
            dto.setName(p != null ? p.getName() : pin);
            dto.setDepartment(p != null ? p.getDepartment() : null);
            dto.setPunchTime(punchTime);
            dto.setRecordStatus(statusText(status));
            dto.setMachineNo(device != null && device.getMachineNo() != null ? device.getMachineNo() : SN);
            dto.setCompareMethod(verifyText(verify));
            dto.setHasMask(0);
            dto.setTemperature(0);
            dto.setSerialNo(SN + "|" + pin + "|" + timeStr);
            return recordService.receiveWebhook(dto);
        } catch (Exception e) {
            log.error("保存打卡失败 SN={} PIN={} {}: {}", SN, pin, timeStr, e.getMessage());
            return null;
        }
    }

    /** OPTIONS配置行：~DeviceName=xxx / ~DeviceType=xxx 更新设备资料（D-8 留审计） */
    private void parseOptions(AttDevice device, String line, String sn, String ip) {
        if (device == null) return;
        String content = line.substring(1); // 去掉~
        int eq = content.indexOf('=');
        if (eq <= 0) return;
        String key = content.substring(0, eq).trim();
        String value = content.substring(eq + 1).trim();
        if (("DeviceName".equalsIgnoreCase(key) || "DeviceType".equalsIgnoreCase(key)) && !value.isBlank()
            && !value.equals(device.getModel())) {
            AttDevice up = new AttDevice();
            up.setId(device.getId());
            up.setModel(value);
            deviceService.update(up);
            opLog.logSystem("DEVICE_AUTO_MODEL", sn,
                "型号由 " + (device.getModel() == null ? "-" : device.getModel()) + " 改为 " + value + " IP=" + ip, ip);
        }
    }

    /**
     * USERINFO行：更新人员姓名映射（PIN<TAB>姓名...）。
     * D-8：私网终端可伪造 USERINFO 静默改掉人事系统里的姓名，因此只允许"补空"，
     * 已有姓名不被覆盖；新增/补空/被拒的改名全部留审计。
     */
    private void parseUserInfo(String line, String sn, String ip) {
        String[] cols = line.split("\t");
        if (cols.length < 2) return;
        String pin = cols[0].toUpperCase().startsWith("USERINFO") ? cols[0].replaceFirst("(?i)USERINFO", "").trim() : cols[0].trim();
        String name = cols[1].trim();
        if (pin.isBlank() || name.isBlank()) return;
        AttPerson p = personService.getByAttNumber(pin);
        if (p == null) {
            personService.autoCreateOrUpdate(name, pin, null);
            opLog.logSystem("PERSON_AUTO_CREATE", pin,
                "设备同步新增姓名=" + name + " SN=" + sn + " IP=" + ip, ip);
        } else if (p.getName() == null || p.getName().isBlank()) {
            personService.autoCreateOrUpdate(name, pin, p.getDepartment());
            opLog.logSystem("PERSON_AUTO_FILL_NAME", pin,
                "设备同步补空姓名=" + name + " SN=" + sn + " IP=" + ip, ip);
        } else if (!name.equals(p.getName())) {
            opLog.logSystem("PERSON_AUTO_RENAME_REJECTED", pin,
                "设备上报姓名=" + name + "，保留原姓名=" + p.getName() + " SN=" + sn + " IP=" + ip, ip);
            log.info("拒绝设备改姓名 PIN={} 设备值={} 原值={}", pin, name, p.getName());
        }
    }

    private LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDateTime.parse(s, FMT); } catch (Exception ignore) { }
        try { return LocalDateTime.parse(s + ":00", FMT); } catch (Exception ignore) { } // yyyy-MM-dd HH:mm
        try { return LocalDateTime.parse(s.replace("/", "-").replace("T", " "), FMT); } catch (Exception ignore) { }
        return null;
    }

    /** 设备STATUS码 → 中文留档（考勤类型判定由时间窗负责） */
    private String statusText(String s) {
        return switch (s == null ? "" : s.trim()) {
            case "0" -> "上班签到";
            case "1" -> "下班签退";
            case "2" -> "外出";
            case "3" -> "外出返回";
            case "4" -> "加班签到";
            case "5" -> "加班签退";
            default -> "状态" + (s == null ? "-" : s.trim());
        };
    }

    /** 验证方式码 → 中文（1指纹/4刷卡/15人脸为常见值，未知存原码） */
    private String verifyText(String v) {
        return switch (v == null ? "" : v.trim()) {
            case "1" -> "指纹";
            case "4" -> "刷卡";
            case "15" -> "面部";
            case "0" -> "密码";
            default -> (v == null || v.isBlank()) ? "" : "方式" + v.trim();
        };
    }

    private ResponseEntity<String> text(String body) {
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/plain;charset=utf-8"))
            .body(body);
    }
}

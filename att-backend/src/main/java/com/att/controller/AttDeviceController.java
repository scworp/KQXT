package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttDevice;
import com.att.service.AttConfigService;
import com.att.service.AttDeviceService;
import com.att.service.DevicePullDispatcher;
import com.att.service.HikvisionIsapiService;
import com.att.service.OpLogService;
import com.att.service.ZK4370PullService;
import com.att.util.AttPullSchedule;
import com.att.util.DeviceValidator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/device")
public class AttDeviceController {

    private final AttDeviceService deviceService;
    private final OpLogService opLog;
    private final DevicePullDispatcher pullDispatcher;
    private final AttConfigService configService;

    public AttDeviceController(AttDeviceService deviceService, OpLogService opLog,
                               DevicePullDispatcher pullDispatcher, HikvisionIsapiService hikService,
                               AttConfigService configService) {
        this.deviceService = deviceService;
        this.opLog = opLog;
        this.pullDispatcher = pullDispatcher;
        this.configService = configService;
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_VIEW)
    public Result<List<AttDevice>> list() {
        return Result.ok(deviceService.listAll());
    }

    @GetMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_VIEW)
    public Result<AttDevice> getById(@PathVariable Long id) {
        return Result.ok(deviceService.getById(id));
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_EDIT)
    public Result<?> save(@RequestBody AttDevice device, HttpServletRequest request) {
        if (device.getMachineNo() == null || device.getMachineNo().isBlank()) {
            return Result.fail(400, "机器号必填");
        }
        // D-11/D-12：统一校验并归一化（模式白名单、端口/间隔范围、路径格式、IP 字面量/IPv6）
        String vErr = DeviceValidator.normalizeAndValidate(device);
        if (vErr != null) return Result.fail(400, vErr);
        String runtimeErr = rejectRuntimeFields(device);
        if (runtimeErr != null) return Result.fail(400, runtimeErr);
        boolean ok;
        try {
            // 白名单写入：忽略请求里夹带的 online/lastPullPunch 等运行时字段
            ok = deviceService.saveEditable(device);
        } catch (RuntimeException e) {
            if (isDuplicateMachineNo(e)) return Result.fail(409, "机器号已存在: " + device.getMachineNo());
            throw e;
        }
        if (ok) opLog.log(request, "DEVICE_CREATE", device.getMachineNo(), describe(device, null));
        return Result.ok(ok);
    }

    @PutMapping
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_EDIT)
    public Result<?> update(@RequestBody AttDevice device, HttpServletRequest request) {
        if (device.getId() == null) return Result.fail(400, "设备ID不能为空");
        AttDevice before = deviceService.getById(device.getId());
        if (before == null) return Result.fail(404, "设备不存在");
        String vErr = DeviceValidator.normalizeAndValidate(device);
        if (vErr != null) return Result.fail(400, vErr);
        // 请求里若夹带运行时字段（水位/心跳/在线状态），明确拒绝，避免静默污染拉取水位
        String runtimeErr = rejectRuntimeFields(device);
        if (runtimeErr != null) return Result.fail(400, runtimeErr);
        boolean ok;
        try {
            // 白名单写入：只更新业务字段，运行时字段保持数据库原值
            ok = deviceService.updateEditable(device);
        } catch (RuntimeException e) {
            if (isDuplicateMachineNo(e)) return Result.fail(409, "机器号已被其他设备占用: " + device.getMachineNo());
            throw e;
        }
        // 审计记录"改了什么"，尤其是 IP、Web 账号/密码、SN 变更（事后排障必需）
        if (ok) opLog.log(request, "DEVICE_UPDATE", device.getMachineNo(), describe(device, before));
        return Result.ok(ok);
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_EDIT)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        AttDevice d = deviceService.getById(id);
        boolean ok = deviceService.delete(id);
        if (ok) opLog.log(request, "DEVICE_DELETE", d != null ? d.getMachineNo() : "设备#" + id,
            d != null ? "IP:" + d.getDeviceIp() + " 模式:" + d.getPullMode() : null);
        return Result.ok(ok);
    }

    /**
     * 立即对单台设备执行一次 4370 拉取（手动触发/测试）。
     * <p>总开关关闭时直接拒绝——关闭的语义是"本系统完全不碰这些设备"，避免和别的采集端抢流水。
     * 单台手动拉取不受该设备"暂停自动抓取"开关限制（用户已明确指定这一台）。
     */
    @PostMapping("/{id}/pull")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_PULL)
    public Result<Map<String, Object>> pullNow(@PathVariable Long id, HttpServletRequest request) {
        String off = pullDisabledReason();
        if (off != null) return Result.fail(409, off);
        AttDevice d = deviceService.getByIdWithCreds(id);
        if (d == null) return Result.fail(404, "设备不存在");
        if ("push".equalsIgnoreCase(d.getPullMode())) return Result.fail(400, "推送模式设备由设备主动上报，无需手动拉取");
        ZK4370PullService.DevicePullSummary s = pullDispatcher.pullOne(d, true);
        opLog.log(request, "DEVICE_PULL", d.getMachineNo(),
            "IP:" + d.getDeviceIp() + " saved=" + s.saved + " skipped=" + s.skipped + " online=" + s.online);
        Map<String, Object> out = new HashMap<>();
        out.put("saved", s.saved);
        out.put("skipped", s.skipped);
        out.put("online", s.online);
        out.put("message", s.message);
        return Result.ok(out);
    }

    /**
     * 立即拉取所有 4370 设备（手动触发）。
     * 不看间隔/同步时刻/时间窗，但总开关与单台设备的暂停开关仍然生效。
     */
    @PostMapping("/pullAll")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_PULL)
    public Result<?> pullAll(HttpServletRequest request) {
        String off = pullDisabledReason();
        if (off != null) return Result.fail(409, off);
        List<ZK4370PullService.DevicePullSummary> results = pullDispatcher.pullAllNow();
        int saved = 0, offline = 0, paused = 0;
        for (ZK4370PullService.DevicePullSummary s : results) {
            saved += s.saved;
            if (s.paused) paused++;
            else if (!s.online) offline++;
        }
        opLog.log(request, "DEVICE_PULL_ALL", "批量拉取",
            "设备数:" + results.size() + " 新增:" + saved + " 离线:" + offline + " 暂停:" + paused);
        return Result.ok(results);
    }

    /** 抓取总开关关闭时返回提示；开启或无配置（默认关闭）都按开关判定 */
    private String pullDisabledReason() {
        boolean enabled = configService.getBool(AttConfigService.KEY_PULL_ENABLED, false);
        return enabled ? null : "抓取功能当前已关闭，请先在上方打开「抓取总开关」";
    }

    /**
     * 测试拉取型设备连通性（海康 ISAPI 等）：验证 IP/端口/账号密码与 ISAPI 开关。
     * 返回 ok=true 或带原因的错误文本；不写入任何考勤数据。
     */
    @PostMapping("/{id}/test")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_EDIT)
    public Result<?> testConnection(@PathVariable Long id, HttpServletRequest request) {
        // D-6：总开关的语义是"关闭期间完全不连接设备"。测试连接同样会主动握手/发 HTTP 请求，
        // 必须和 pullNow/pullAll 走同一道闸门，不能成为绕开总开关的旁路。
        String off = pullDisabledReason();
        if (off != null) return Result.fail(409, off);
        AttDevice d = deviceService.getByIdWithCreds(id);
        if (d == null) return Result.fail(404, "设备不存在");
        if ("push".equalsIgnoreCase(d.getPullMode())) return Result.fail(400, "推送模式设备无需测试连接（设备主动上报即在线）");
        String err = pullDispatcher.testConnection(d);
        opLog.log(request, "DEVICE_TEST", d.getMachineNo(), err == null ? "连通" : err);
        return Result.ok(Map.of("ok", err == null, "message", err == null ? "连接成功" : err));
    }

    /**
     * 单台设备的自动抓取开关（设备列表里的开关直接用这个接口，避免整包 update 覆盖其他字段）。
     */
    @PutMapping("/{id}/pullEnabled")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_PULL)
    public Result<?> setPullEnabled(@PathVariable Long id, @RequestParam int enabled,
                                    HttpServletRequest request) {
        AttDevice d = deviceService.getById(id);
        if (d == null) return Result.fail(404, "设备不存在");
        AttDevice upd = new AttDevice();
        upd.setId(id);
        upd.setPullEnabled(enabled == 0 ? 0 : 1);
        boolean ok = deviceService.update(upd);
        if (ok) {
            opLog.log(request, "DEVICE_PULL_SWITCH", d.getMachineNo(),
                enabled == 0 ? "暂停自动抓取" : "恢复自动抓取");
        }
        return Result.ok(ok);
    }

    /**
     * 读取抓取策略（开关 + 同步时机）。
     * 返回结构同时兼顾"给前端渲染"和"给人看"：附带已暂停设备数、下次自动同步时间。
     */
    @GetMapping("/pullConfig")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_VIEW)
    public Result<Map<String, Object>> getPullConfig() {
        Map<String, String> cfg = configService.snapshot();
        boolean enabled = truthy(cfg.get(AttConfigService.KEY_PULL_ENABLED));
        // 自动同步开关默认开启：老库/无配置时行为不变（打开总开关即自动同步）
        boolean autoEnabled = cfg.get(AttConfigService.KEY_PULL_AUTO_ENABLED) == null
            || truthy(cfg.get(AttConfigService.KEY_PULL_AUTO_ENABLED));
        String mode = cfg.getOrDefault(AttConfigService.KEY_PULL_MODE, AttPullSchedule.MODE_INTERVAL);
        String timesCsv = cfg.getOrDefault(AttConfigService.KEY_PULL_TIMES, "");
        String window = cfg.getOrDefault(AttConfigService.KEY_PULL_WINDOW, "");
        int interval = parseOrDefault(cfg.get(AttConfigService.KEY_PULL_INTERVAL), ZK4370PullService.DEFAULT_INTERVAL_MIN);

        List<LocalTime> times = AttPullSchedule.parseTimes(timesCsv);
        List<String> timeList = new ArrayList<>();
        for (LocalTime t : times) timeList.add(String.format("%02d:%02d", t.getHour(), t.getMinute()));

        LocalTime[] w = AttPullSchedule.parseWindow(window);

        int total = 0, paused = 0;
        for (AttDevice d : deviceService.listAll()) {
            // 统计所有拉取模式设备（4370/HIK/DAHUA），推送模式不参与定时抓取
            if ("push".equalsIgnoreCase(d.getPullMode()) || d.getPullMode() == null) continue;
            total++;
            if (d.getPullEnabled() != null && d.getPullEnabled() == 0) paused++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("autoEnabled", autoEnabled);
        out.put("mode", mode);
        out.put("times", timeList);
        out.put("windowStart", w == null ? "" : String.format("%02d:%02d", w[0].getHour(), w[0].getMinute()));
        out.put("windowEnd", w == null ? "" : String.format("%02d:%02d", w[1].getHour(), w[1].getMinute()));
        out.put("intervalMin", interval);
        out.put("deviceCount", total);
        out.put("pausedCount", paused);
        out.put("nextRun", AttPullSchedule.MODE_FIXED.equalsIgnoreCase(mode) && enabled && autoEnabled
            ? nextFixedRun(times, window) : null);
        return Result.ok(out);
    }

    /**
     * 保存抓取策略。校验从严（时刻格式、数量、时间窗成对），避免存进"永远不触发"的配置。
     */
    @PutMapping("/pullConfig")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_PULL)
    public Result<?> savePullConfig(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        boolean enabled = truthy(str(body.get("enabled")));
        // 自动同步开关：缺省或未提供时默认开启（兼容老前端与脚本调用）
        boolean autoEnabled = body.get("autoEnabled") == null || truthy(str(body.get("autoEnabled")));
        String mode = str(body.get("mode"));
        if (mode == null || mode.isBlank()) mode = AttPullSchedule.MODE_INTERVAL;
        mode = mode.trim().toUpperCase();
        if (!AttPullSchedule.MODE_INTERVAL.equals(mode) && !AttPullSchedule.MODE_FIXED.equals(mode)) {
            return Result.fail(400, "同步方式只能是 INTERVAL（按间隔）或 FIXED（每天固定时刻）");
        }

        // 时刻列表：前端传数组，也接受逗号串
        List<LocalTime> times = new ArrayList<>();
        Object rawTimes = body.get("times");
        if (rawTimes instanceof List<?> list) {
            for (Object o : list) {
                LocalTime t = AttPullSchedule.parseTime(str(o));
                if (t != null) times.add(t);
            }
        } else if (rawTimes != null) {
            times = AttPullSchedule.parseTimes(String.valueOf(rawTimes));
        }
        times.sort(null);
        List<LocalTime> distinct = new ArrayList<>();
        for (LocalTime t : times) if (!distinct.contains(t)) distinct.add(t);

        if (AttPullSchedule.MODE_FIXED.equals(mode) && distinct.isEmpty()) {
            return Result.fail(400, "每天固定时刻同步至少需要填写 1 个时间点，如 08:30");
        }
        if (distinct.size() > AttPullSchedule.MAX_FIXED_TIMES) {
            return Result.fail(400, "固定时刻最多 " + AttPullSchedule.MAX_FIXED_TIMES + " 个");
        }

        String ws = str(body.get("windowStart"));
        String we = str(body.get("windowEnd"));
        boolean anyWindow = (ws != null && !ws.isBlank()) || (we != null && !we.isBlank());
        String window = "";
        if (anyWindow) {
            if (ws == null || ws.isBlank() || we == null || we.isBlank()) {
                return Result.fail(400, "同步时间窗需同时填写开始与结束时间（或都留空表示全天）");
            }
            LocalTime s = AttPullSchedule.parseTime(ws);
            LocalTime e = AttPullSchedule.parseTime(we);
            if (s == null || e == null) return Result.fail(400, "同步时间窗格式应为 HH:mm");
            if (!s.equals(e)) {
                window = String.format("%02d:%02d-%02d:%02d", s.getHour(), s.getMinute(), e.getHour(), e.getMinute());
            }
        }

        int interval = ZK4370PullService.DEFAULT_INTERVAL_MIN;
        String rawInterval = str(body.get("intervalMin"));
        if (rawInterval != null && !rawInterval.isBlank()) {
            try {
                interval = Integer.parseInt(rawInterval.trim());
            } catch (NumberFormatException e) {
                return Result.fail(400, "同步间隔必须是整数分钟");
            }
            if (interval < 1 || interval > 1440) return Result.fail(400, "同步间隔需在 1~1440 分钟之间");
        }

        Map<String, String> values = new LinkedHashMap<>();
        values.put(AttConfigService.KEY_PULL_ENABLED, enabled ? "1" : "0");
        values.put(AttConfigService.KEY_PULL_AUTO_ENABLED, autoEnabled ? "1" : "0");
        values.put(AttConfigService.KEY_PULL_MODE, mode);
        values.put(AttConfigService.KEY_PULL_TIMES, AttPullSchedule.formatTimes(distinct));
        values.put(AttConfigService.KEY_PULL_WINDOW, window);
        values.put(AttConfigService.KEY_PULL_INTERVAL, String.valueOf(interval));
        configService.putAll(values);

        opLog.log(request, "DEVICE_PULL_CONFIG", "抓取策略",
            "总开关:" + enabled + " 自动同步:" + autoEnabled + " 方式:" + mode
                + " 时刻:" + AttPullSchedule.formatTimes(distinct)
                + " 时间窗:" + (window.isBlank() ? "全天" : window) + " 间隔:" + interval + "min");
        return Result.ok(true);
    }

    /** 计算下一次自动同步时间（仅 FIXED 模式有意义）；今天剩余时刻都不在时间窗内则顺延到明天 */
    private String nextFixedRun(List<LocalTime> times, String window) {
        LocalDateTime now = LocalDateTime.now();
        for (int day = 0; day <= 1; day++) {
            for (LocalTime t : times) {
                LocalDateTime candidate = now.toLocalDate().plusDays(day).atTime(t);
                if (!candidate.isAfter(now)) continue;
                if (!AttPullSchedule.inWindow(window, t)) continue;
                return candidate.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            }
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int parseOrDefault(String v, int def) {
        if (v == null || v.isBlank()) return def;
        try {
            int n = Integer.parseInt(v.trim());
            return n > 0 ? n : def;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean truthy(String v) {
        return v != null && ("1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v));
    }

    /**
     * 4370 快速健康测试：对指定 IP 发握手请求。
     * 返回 ok / version / error，并额外给出 reachable（网络是否可达）、authRequired（是否缺通讯密码）、
     * transport（实际使用的传输方式 UDP/TCP），便于区分"网络不通"和"密码没填"。
     */
    @GetMapping("/healthCheck")
    @com.att.common.RequirePerm(com.att.common.Perms.DEVICE_EDIT)
    public Result<Map<String, Object>> healthCheck(@RequestParam String ip,
                                                   @RequestParam(defaultValue = "4370") int port,
                                                   HttpServletRequest request) {
        // 健康探测会让服务器主动外连目标地址，属敏感操作：权限收紧到 device.edit（VIEWER 不可探测内网），
        // 同时校验 IP 合法性与端口范围，避免被当成任意内网端口扫描器
        String ipErr = DeviceValidator.validateIp(ip);
        if (ipErr == null && (port < 1 || port > 65535)) ipErr = "端口需在 1~65535 之间";
        if (ipErr != null) {
            Map<String, Object> bad = new HashMap<>();
            bad.put("ok", false);
            bad.put("version", null);
            bad.put("error", ipErr);
            return Result.ok(bad);
        }
        // 若该 IP 已在设备表里，用它的通讯密码测试，避免"表里配了密码但测试不生效"的误判
        int commKey = 0;
        String normIp = ip.trim();
        if (normIp.startsWith("[") && normIp.endsWith("]") && normIp.length() > 2) {
            normIp = normIp.substring(1, normIp.length() - 1).trim();
        }
        boolean registered = false;
        for (AttDevice d : deviceService.listAllInternal()) {
            if (d.getDeviceIp() != null && d.getDeviceIp().trim().equals(normIp)) {
                registered = true;
                commKey = com.att.protocol.ZK4370Client.parseCommKey(d.getCommKey());
                break;
            }
        }
        // 非超管仅允许探测已登记设备地址，避免 MANAGER 借此对任意内网 IP:端口 做 4370 探测
        if (!registered && !com.att.common.Roles.isSuperAdmin(request)) {
            return Result.fail(403, "仅超级管理员可探测未登记设备地址");
        }
        Map<String, Object> r = new HashMap<>();
        try {
            com.att.protocol.ZK4370Client.PingResult pr =
                com.att.protocol.ZK4370Client.quickPingDetail(ip.trim(), port, commKey);
            r.put("ok", pr.ok);
            r.put("version", pr.version);
            r.put("error", pr.ok ? null : pr.error);
            r.put("reachable", pr.reachable);
            r.put("authRequired", pr.authRequired);
            r.put("transport", pr.transport);
            opLog.log(request, "DEVICE_HEALTH_CHECK", ip,
                pr.ok ? "成功 版本:" + pr.version + " 传输:" + pr.transport
                    : (pr.authRequired ? "需要通讯密码" : "失败:" + pr.error));
        } catch (Throwable th) {
            String msg = th.getMessage() == null ? th.getClass().getSimpleName() : th.getMessage();
            r.put("ok", false);
            r.put("version", null);
            r.put("error", "quickPing 异常: " + msg);
            opLog.log(request, "DEVICE_HEALTH_CHECK", ip, "失败: " + msg);
        }
        return Result.ok(r);
    }

    /**
     * 拒绝用户请求里夹带运行时字段。这些字段由内部链路（心跳/拉取水位/自动注册/定时离线）维护，
     * 若允许前端整包覆盖，管理员或被盗账号可把 lastPullPunch 改成未来时间让设备永久跳过拉取（静默漏采），
     * 或伪造在线状态/自动注册标记。注意 update 接口用整包实体，必须在写入前显式拦截。
     *
     * @return 错误信息；null 表示没有夹带运行时字段
     */
    private String rejectRuntimeFields(AttDevice device) {
        if (device.getOnline() != null) return "在线状态由系统维护，不能在设备资料里设置";
        if (device.getLastHeartbeat() != null) return "心跳时间由系统维护，不能在设备资料里设置";
        if (device.getLastPullTime() != null) return "拉取时间由系统维护，不能在设备资料里设置";
        if (device.getLastPullPunch() != null) return "拉取水位由系统维护，不能在设备资料里设置";
        if (device.getAutoRegistered() != null) return "自动注册标记由系统维护，不能在设备资料里设置";
        if (device.getCreateTime() != null) return "创建时间由系统维护，不能在设备资料里设置";
        return null;
    }

    /** 设备变更摘要（不含任何密码明文，只标记账号/密码是否设置或变更） */
    private String describe(AttDevice after, AttDevice before) {
        StringBuilder sb = new StringBuilder();
        sb.append("IP:").append(nvl(after.getDeviceIp()));
        sb.append(" 模式:").append(nvl(after.getPullMode()));
        if (after.getSn() != null && !after.getSn().isBlank()) sb.append(" SN:").append(after.getSn());
        if (after.getPullEnabled() != null) sb.append(" 抓取:").append(after.getPullEnabled() == 0 ? "暂停" : "启用");
        if (after.getPullIntervalMin() != null) sb.append(" 间隔:").append(after.getPullIntervalMin()).append("min");
        if (after.getHttpUser() != null && !after.getHttpUser().isBlank()) sb.append(" Web账号:已配置");
        if (after.getCommKey() != null && !after.getCommKey().isBlank()) sb.append(" 通信密码:已设置");
        if (after.getHttpPass() != null && !after.getHttpPass().isBlank()) sb.append(" Web密码:已设置");
        if (before != null) {
            if (!eq(before.getDeviceIp(), after.getDeviceIp())) sb.append(" [IP由").append(nvl(before.getDeviceIp())).append("变更]");
            if (!eq(before.getPullMode(), after.getPullMode())) sb.append(" [模式由").append(nvl(before.getPullMode())).append("变更]");
            if (!eq(before.getMachineNo(), after.getMachineNo())) sb.append(" [机器号由").append(nvl(before.getMachineNo())).append("变更]");
            if (!eq(before.getSn(), after.getSn())) sb.append(" [SN由").append(nvl(before.getSn())).append("变更]");
            if (!eq(before.getHttpUser(), after.getHttpUser())) {
                sb.append(" [Web账号由").append(nvl(before.getHttpUser())).append("变更为")
                    .append(nvl(after.getHttpUser())).append("]");
            }
            // 密码只写不读：旧值不回显，有新值即认为变更/设置（留空提交不会清空也不会触发该标记）
            if (after.getCommKey() != null && !after.getCommKey().isBlank()) {
                sb.append(Boolean.TRUE.equals(before.getCommKeySet()) ? " [通信密码变更]" : " [通信密码已设置]");
            }
            if (after.getHttpPass() != null && !after.getHttpPass().isBlank()) {
                sb.append(Boolean.TRUE.equals(before.getHttpPassSet()) ? " [Web密码变更]" : " [Web密码已设置]");
            }
            if (after.getPullEnabled() != null && !java.util.Objects.equals(before.getPullEnabled(), after.getPullEnabled()))
                sb.append(" [抓取开关设为").append(after.getPullEnabled() == 0 ? "暂停" : "启用").append("]");
        }
        return sb.toString();
    }

    private static String nvl(String s) { return s == null || s.isBlank() ? "-" : s; }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean isDuplicateMachineNo(RuntimeException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("att_device.machine_no") || m.contains("UNIQUE constraint failed: att_device");
    }
}

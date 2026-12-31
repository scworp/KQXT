package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.service.AttConfigService;
import com.att.service.OpLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 系统全局配置：系统名称可由超级管理员自定义，
 * 如"××单位考勤系统"，登录页/侧栏/浏览器标题全局生效。
 */
@RestController
@RequestMapping("/api/config")
public class SystemConfigController {

    /** att_config 键：系统显示名称（空=默认"考勤系统"） */
    public static final String KEY_SYSTEM_NAME = "system.name";
    public static final String DEFAULT_SYSTEM_NAME = "考勤系统";

    /** att_config 键：页脚版权信息（空=默认 "© 当前年份 系统名称 版权所有"） */
    public static final String KEY_COPYRIGHT = "system.copyright";
    /** 版权信息最长字数（页脚单行展示） */
    public static final int COPYRIGHT_MAX_LEN = 100;

    /** att_config 键：自定义 LOGO（PNG/JPEG/WebP 的 base64 data URL，空=不显示图标只留文字） */
    public static final String KEY_LOGO = "system.logo";
    /** LOGO 解码后最大字节数（200KB）；存库随 att.db 自动备份，不额外增加文件运维 */
    public static final int LOGO_MAX_BYTES = 200 * 1024;
    /** 对应 data URL 字符串上限（base64 膨胀约 4/3，再加余量） */
    public static final int LOGO_MAX_DATA_URL = 280 * 1024;

    private final AttConfigService configService;
    private final OpLogService opLog;
    private final com.att.service.TaskRunService taskRunService;

    public SystemConfigController(AttConfigService configService, OpLogService opLog,
                                  com.att.service.TaskRunService taskRunService) {
        this.configService = configService;
        this.opLog = opLog;
        this.taskRunService = taskRunService;
    }

    /** 系统名称（超管读写，ADMIN 模板默认持有 system.config，其他角色模板不含） */
    @GetMapping("/system")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<Map<String, Object>> getSystem() {
        return Result.ok(systemSettings());
    }

    /**
     * 保存系统名称、页脚版权信息、自定义 LOGO 与「打卡时刻按需查看」开关。
     * <p>
     * copyright / logo / punchTimeVisible 均可省略（老客户端只传 systemName 时保持原值）；
     * 传空串表示恢复默认/清除。
     */
    @PutMapping("/system")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> saveSystem(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String name = body.getOrDefault("systemName", "");
        if (name != null) name = name.trim();
        if (name == null || name.isEmpty()) return Result.fail(400, "系统名称不能为空");
        if (name.length() > 50) return Result.fail(400, "系统名称最长 50 字");

        boolean hasCopyright = body.containsKey("copyright");
        String copyright = null;
        if (hasCopyright) {
            copyright = body.get("copyright");
            copyright = copyright == null ? "" : copyright.trim();
            if (copyright.length() > COPYRIGHT_MAX_LEN) {
                return Result.fail(400, "版权信息最长 " + COPYRIGHT_MAX_LEN + " 字");
            }
        }
        boolean hasLogo = body.containsKey("logo");
        String logo = null;
        if (hasLogo) {
            try {
                logo = validateLogo(body.get("logo"));
            } catch (IllegalArgumentException e) {
                return Result.fail(400, e.getMessage());
            }
        }
        // 打卡时刻按需查看开关：只收 true/false（兼容 1/0），缺省表示不改
        boolean hasPunchVisible = body.containsKey("punchTimeVisible");
        boolean punchVisible = false;
        if (hasPunchVisible) {
            Boolean parsed = parseSwitch(body.get("punchTimeVisible"));
            if (parsed == null) return Result.fail(400, "打卡时刻查看开关只能为 true 或 false");
            punchVisible = parsed;
        }
        // 开关旧值必须在落库前读取，审计要记「旧值→新值」
        boolean oldPunchVisible = configService.punchTimeVisible();
        // 全部校验通过后再落库，避免"名称已改、版权/LOGO 校验失败"的半更新
        configService.put(KEY_SYSTEM_NAME, name);
        if (hasCopyright) configService.put(KEY_COPYRIGHT, copyright);
        if (hasLogo) configService.put(KEY_LOGO, logo);
        if (hasPunchVisible) {
            configService.put(AttConfigService.KEY_RECORD_PUNCH_TIME_VISIBLE, punchVisible ? "1" : "0");
        }
        opLog.log(request, "SYSTEM_CONFIG", "修改系统设置",
            name + (hasCopyright ? " 版权:" + (copyright.isEmpty() ? "默认" : copyright) : "")
                + (hasLogo ? " LOGO:" + (logo.isEmpty() ? "已清除" : "已设置") : "")
                + (hasPunchVisible
                    ? " 打卡时刻按需查看:" + (oldPunchVisible ? "开" : "关") + "→" + (punchVisible ? "开" : "关")
                    : ""));
        return Result.ok(systemSettings());
    }

    /** 开关解析：仅接受 true/false（兼容 1/0）；其他取值返回 null 由调用方报 400 */
    private static Boolean parseSwitch(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("1".equals(v) || "true".equals(v)) return Boolean.TRUE;
        if ("0".equals(v) || "false".equals(v)) return Boolean.FALSE;
        return null;
    }

    /**
     * 校验并规范化自定义 LOGO：仅接受 PNG/JPEG/WebP 的 base64 data URL，按魔数核验格式，
     * 解码后不超过 200KB。拒绝 SVG（避免脚本/外部引用面），审计也不记录 base64 内容。
     */
    private static String validateLogo(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim();
        if (s.length() > LOGO_MAX_DATA_URL) {
            throw new IllegalArgumentException("LOGO 图片不能超过 " + (LOGO_MAX_BYTES / 1024) + " KB");
        }
        String prefix = "data:image/";
        int comma = s.indexOf(";base64,");
        if (!s.startsWith(prefix) || comma < 0) {
            throw new IllegalArgumentException("LOGO 仅支持 PNG/JPEG/WebP 的 base64 图片");
        }
        String mime = s.substring(prefix.length(), comma).toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("png", "jpeg", "webp").contains(mime)) {
            throw new IllegalArgumentException("LOGO 仅支持 PNG/JPEG/WebP 格式");
        }
        String b64 = s.substring(comma + 8);
        byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("LOGO 图片数据不是合法 base64");
        }
        if (bytes.length == 0 || bytes.length > LOGO_MAX_BYTES) {
            throw new IllegalArgumentException("LOGO 图片不能超过 " + (LOGO_MAX_BYTES / 1024) + " KB");
        }
        boolean png = bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E
            && bytes[3] == 0x47 && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A;
        boolean jpeg = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
            && (bytes[2] & 0xFF) == 0xFF;
        boolean webp = bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
            && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
        if (!(png || jpeg || webp)) {
            throw new IllegalArgumentException("LOGO 文件内容与格式不符，仅支持 PNG/JPEG/WebP");
        }
        return prefix + mime + ";base64," + b64;
    }

    /**
     * 公开读取品牌信息：登录页与浏览器 favicon 也要展示，无需登录（仅暴露非敏感字段）。
     */
    @GetMapping("/public")
    @com.att.common.AllowAny
    public Result<Map<String, Object>> publicInfo() {
        return Result.ok(brandingSettings());
    }

    /** 设备推送字段映射（多品牌 Webhook 对接；JSON Pointer 格式，空=按标准字段上报） */
    public static final String KEY_WEBHOOK_MAP = "webhook.field.map";

    @GetMapping("/webhookMap")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<Map<String, String>> getWebhookMap() {
        return Result.ok(Map.of("fieldMap", configService.get(KEY_WEBHOOK_MAP, "")));
    }

    @PutMapping("/webhookMap")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> saveWebhookMap(@RequestBody Map<String, String> body, HttpServletRequest request) {
        String v = body.getOrDefault("fieldMap", "");
        if (v != null && !v.isBlank()) {
            try {
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(v);
            } catch (Exception e) {
                return Result.fail(400, "映射不是合法 JSON：" + e.getMessage());
            }
        }
        configService.put(KEY_WEBHOOK_MAP, v == null ? "" : v);
        opLog.log(request, "SYSTEM_CONFIG", "修改设备推送字段映射", v == null || v.isBlank() ? "清空" : v);
        return Result.ok(v);
    }

    /**
     * 后台任务健康快照（系统设置页「后台任务健康」卡片）：
     * 各定时任务最近执行/最近成功/连续失败次数/超时未执行标记。
     */
    @GetMapping("/tasks")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<Map<String, Object>> taskHealth() {
        return Result.ok(taskRunService.health());
    }

    /** 每日 03:40 清理 */
    public static final int OPLOG_RETENTION_DEFAULT = 730;
    public static final int OPLOG_RETENTION_MAX = 3650;

    @GetMapping("/retention")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<Map<String, Object>> getRetention() {
        return Result.ok(retentionView());
    }

    /**
     * 保存数据保留策略（当前仅操作审计日志保留天数；0=不清理）。
     */
    @PutMapping("/retention")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> saveRetention(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        Object raw = body == null ? null : body.get("oplogRetentionDays");
        if (raw == null) return Result.fail(400, "缺少 oplogRetentionDays");
        int days;
        try {
            days = raw instanceof Number ? ((Number) raw).intValue() : Integer.parseInt(String.valueOf(raw).trim());
        } catch (Exception e) {
            return Result.fail(400, "保留天数必须是整数");
        }
        if (days < 0 || days > OPLOG_RETENTION_MAX) {
            return Result.fail(400, "审计日志保留天数需在 0~" + OPLOG_RETENTION_MAX + " 之间（0=不清理）");
        }
        configService.put(AttConfigService.KEY_OPLOG_RETENTION_DAYS, String.valueOf(days));
        opLog.log(request, "OPLOG_RETENTION_CONFIG", "审计日志保留策略",
            days == 0 ? "保留天数=0（不清理）" : "保留 " + days + " 天");
        return Result.ok(retentionView());
    }

    private Map<String, Object> retentionView() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("oplogRetentionDays",
            configService.getInt(AttConfigService.KEY_OPLOG_RETENTION_DAYS, OPLOG_RETENTION_DEFAULT));
        m.put("oplogRetentionMax", OPLOG_RETENTION_MAX);
        return m;
    }

    private String systemName() {
        String v = configService.getOne(KEY_SYSTEM_NAME);
        return (v == null || v.isBlank()) ? DEFAULT_SYSTEM_NAME : v;
    }

    /** 生效的版权文案：自定义优先，留空则按「© 当前年份 系统名称 版权所有」生成（改系统名称自动跟随） */
    private String copyright() {
        String v = configService.getOne(KEY_COPYRIGHT);
        if (v != null && !v.isBlank()) return v.trim();
        return "© " + java.time.Year.now().getValue() + " " + systemName() + " 版权所有";
    }

    /** 自定义 LOGO：空串表示不显示图标只留文字；非法遗留值按空处理 */
    private String logo() {
        try {
            return validateLogo(configService.getOne(KEY_LOGO));
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private Map<String, Object> brandingSettings() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("systemName", systemName());
        m.put("copyright", copyright());
        String raw = configService.getOne(KEY_COPYRIGHT);
        // 是否自定义过：前端据此区分「默认文案跟随系统名」与「自定义固定文案」
        m.put("copyrightCustom", raw != null && !raw.isBlank());
        m.put("logo", logo());
        return m;
    }

    /**
     * 系统设置页完整视图 = 品牌信息 + 内部策略开关。
     * <p>
     * 只给 {@code /api/config/system}（需 system.config 权限）用：公开接口 {@code /api/config/public}
     * 仍只返回品牌信息，不对外暴露内部策略开关。
     */
    private Map<String, Object> systemSettings() {
        Map<String, Object> m = brandingSettings();
        // 打卡时刻按需查看开关（默认关）：前端系统设置页据此渲染开关，非超管页面据此决定是否显示「查看」入口
        m.put("punchTimeVisible", configService.punchTimeVisible());
        return m;
    }
}

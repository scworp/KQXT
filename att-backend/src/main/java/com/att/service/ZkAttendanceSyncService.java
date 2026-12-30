package com.att.service;

import com.att.dto.ZkSyncConfigDTO;
import com.att.dto.ZkSyncTestDTO;
import com.att.integration.zk.ZkAttendanceClient;
import com.att.util.AttPullSchedule;
import com.att.util.CredentialCipher;
import com.att.util.ZkSyncValidator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 外部考勤接口同步服务（方案 B：镜像表 + 投影到 att_record + 系统设置 UI/接口管理）。
 * <p>
 * 配置保存在 att_config（zk.sync.*），密码用 {@link CredentialCipher} AES-GCM 加密落库、接口只返回
 * passwordSet 标记；同步窗口为 [今天 - lookbackDays 00:00:00, 今天 23:59:59]，按 attendanceId 幂等。
 * <p>
 * 边界：只调用外部只读接口（GetApiVersion / Login / DepartGetUserAttendPageList），
 * 不修改外部数据；每页一个事务交给 {@link ZkAttendanceProjectionService} 落镜像并投影。
 */
@Service
public class ZkAttendanceSyncService {

    private static final Logger log = LoggerFactory.getLogger(ZkAttendanceSyncService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final String TRIGGER_MANUAL = "manual";
    public static final String TRIGGER_SCHEDULED = "scheduled";

    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 200;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int SYNC_READ_TIMEOUT_MS = 60000;
    private static final int TEST_READ_TIMEOUT_MS = 15000;
    /** 单次同步总时长上限：到点后停止拉取后续页，避免 HTTP 线程/调度线程被超长同步长期占用 */
    private static final long MAX_SYNC_DURATION_MS = 5 * 60 * 1000L;

    private final AttConfigService configService;
    private final CredentialCipher cipher;
    private final ZkAttendanceProjectionService projectionService;
    private final OpLogService opLogService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** 同步进度（仅运行中有意义，供顶栏/配置页进度条展示） */
    private volatile int progressPages = 0;
    private volatile int progressTotalPages = 0;
    private volatile int progressFetched = 0;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NotifyService notifyService;

    /**
     * 同步数据到达触发白名单生成（2026-12-21）。
     * 单测手工构造时为 null，自动跳过；同步为分页事务，调用时各页已提交。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WhitelistTriggerService whitelistTriggerService;

    public ZkAttendanceSyncService(AttConfigService configService, CredentialCipher cipher,
                                   ZkAttendanceProjectionService projectionService,
                                   OpLogService opLogService) {
        this.configService = configService;
        this.cipher = cipher;
        this.projectionService = projectionService;
        this.opLogService = opLogService;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isEnabled() {
        return truthy(configService.snapshot().get(AttConfigService.KEY_ZK_ENABLED));
    }

    /** 配置视图：绝不返回密码明文/密文，只返回 passwordSet；lastResult 为最近一次同步摘要 */
    public Map<String, Object> viewConfig() {
        Map<String, String> cfg = configService.snapshot();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", truthy(cfg.get(AttConfigService.KEY_ZK_ENABLED)));
        out.put("baseUrl", nonBlank(cfg.get(AttConfigService.KEY_ZK_BASE_URL))
            ? cfg.get(AttConfigService.KEY_ZK_BASE_URL) : ZkSyncValidator.DEFAULT_BASE_URL);
        out.put("username", cfg.getOrDefault(AttConfigService.KEY_ZK_USERNAME, ""));
        String pwd = cfg.get(AttConfigService.KEY_ZK_PASSWORD);
        out.put("passwordSet", pwd != null && !pwd.isBlank());
        String token = cfg.get(AttConfigService.KEY_ZK_TOKEN);
        boolean tokenSet = token != null && !token.isBlank();
        out.put("tokenSet", tokenSet);
        // 凭据模式：token=静态令牌优先；password=账号密码自动登录
        out.put("authMode", tokenSet ? "token" : "password");
        out.put("lookbackDays", clampDays(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_LOOKBACK_DAYS),
            ZkSyncValidator.DEFAULT_LOOKBACK_DAYS)));
        out.put("intervalMin", clampInterval(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_INTERVAL_MIN),
            ZkSyncValidator.DEFAULT_INTERVAL_MIN)));
        String savedMode = AttPullSchedule.MODE_FIXED.equalsIgnoreCase(cfg.get(AttConfigService.KEY_ZK_MODE))
            ? AttPullSchedule.MODE_FIXED : AttPullSchedule.MODE_INTERVAL;
        out.put("mode", savedMode);
        List<String> timeList = new ArrayList<>();
        for (java.time.LocalTime t : AttPullSchedule.parseTimes(cfg.get(AttConfigService.KEY_ZK_TIMES))) {
            timeList.add(String.format("%02d:%02d", t.getHour(), t.getMinute()));
        }
        out.put("times", timeList);
        out.put("retentionDays", clampRetention(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_RETENTION_DAYS),
            ZkSyncValidator.DEFAULT_RETENTION_DAYS)));
        out.put("lastRun", cfg.getOrDefault(AttConfigService.KEY_ZK_LAST_RUN, ""));
        out.put("lastSuccess", cfg.getOrDefault(AttConfigService.KEY_ZK_LAST_SUCCESS, ""));
        out.put("lastResult", parseLastResult(cfg.get(AttConfigService.KEY_ZK_LAST_RESULT)));
        out.put("running", running.get());
        Map<String, Object> prog = new LinkedHashMap<>();
        prog.put("pages", progressPages);
        prog.put("totalPages", progressTotalPages);
        prog.put("fetched", progressFetched);
        prog.put("percent", progressTotalPages > 0
            ? Math.min(99, (int) Math.round(progressPages * 100.0 / progressTotalPages)) : 0);
        out.put("progress", prog);
        try {
            out.put("manualDeletedCount", projectionService.countManualDeleted());
        } catch (Exception e) {
            out.put("manualDeletedCount", 0);
            log.warn("统计人工删除镜像行数失败: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 保存配置：校验并归一化字段；密码留空表示不修改，新密码加密落库。
     * 启用时强制要求 baseUrl 有效、账号与密码均已填写。
     */
    public Map<String, Object> saveConfig(ZkSyncConfigDTO dto) {
        Map<String, String> cfg = configService.snapshot();
        boolean currentEnabled = truthy(cfg.get(AttConfigService.KEY_ZK_ENABLED));
        String currentBase = nonBlank(cfg.get(AttConfigService.KEY_ZK_BASE_URL))
            ? cfg.get(AttConfigService.KEY_ZK_BASE_URL) : ZkSyncValidator.DEFAULT_BASE_URL;
        String currentUser = cfg.getOrDefault(AttConfigService.KEY_ZK_USERNAME, "");
        String currentPassEnc = cfg.getOrDefault(AttConfigService.KEY_ZK_PASSWORD, "");
        int currentLookback = clampDays(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_LOOKBACK_DAYS),
            ZkSyncValidator.DEFAULT_LOOKBACK_DAYS));
        int currentInterval = clampInterval(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_INTERVAL_MIN),
            ZkSyncValidator.DEFAULT_INTERVAL_MIN));
        int currentRetention = clampRetention(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_RETENTION_DAYS),
            ZkSyncValidator.DEFAULT_RETENTION_DAYS));

        boolean enabled = dto != null && dto.getEnabled() != null ? dto.getEnabled() : currentEnabled;
        String baseUrl = ZkSyncValidator.normalizeBaseUrl(dto != null && dto.getBaseUrl() != null
            ? dto.getBaseUrl() : currentBase);
        String username = ZkSyncValidator.normalizeUsername(dto != null && dto.getUsername() != null
            ? dto.getUsername() : currentUser);
        String newPass = dto != null ? ZkSyncValidator.normalizePasswordOrNull(dto.getPassword()) : null;
        int lookback = ZkSyncValidator.normalizeLookbackDays(dto != null && dto.getLookbackDays() != null
            ? dto.getLookbackDays() : currentLookback);
        int interval = ZkSyncValidator.normalizeIntervalMin(dto != null && dto.getIntervalMin() != null
            ? dto.getIntervalMin() : currentInterval);
        int retention = ZkSyncValidator.normalizeRetentionDays(dto != null && dto.getRetentionDays() != null
            ? dto.getRetentionDays() : currentRetention);
        String currentMode = AttPullSchedule.MODE_FIXED.equalsIgnoreCase(cfg.get(AttConfigService.KEY_ZK_MODE))
            ? AttPullSchedule.MODE_FIXED : AttPullSchedule.MODE_INTERVAL;
        String mode = (dto != null && dto.getMode() != null && !dto.getMode().isBlank())
            ? ZkSyncValidator.normalizeMode(dto.getMode()) : currentMode;
        List<java.time.LocalTime> fixedTimes = (dto != null && dto.getTimes() != null)
            ? ZkSyncValidator.normalizeFixedTimes(dto.getTimes())
            : AttPullSchedule.parseTimes(cfg.getOrDefault(AttConfigService.KEY_ZK_TIMES, ""));
        if (AttPullSchedule.MODE_FIXED.equals(mode) && fixedTimes.isEmpty()) {
            throw new IllegalArgumentException("每天定时拉取至少需要设置 1 个时间点（如 10:10、14:40）");
        }

        boolean hasOldPass = currentPassEnc != null && !currentPassEnc.isBlank();
        String currentBaseNorm;
        try {
            currentBaseNorm = ZkSyncValidator.normalizeBaseUrl(currentBase);
        } catch (IllegalArgumentException e) {
            currentBaseNorm = currentBase;
        }
        String currentUserNorm = currentUser == null ? "" : currentUser.trim();
        // 地址或账号变更时若未重新填写密码，拒绝保存：避免旧密码被静默绑定到新地址/新账号，
        // 也杜绝"只改地址保存后旧密码被发往新主机"（与测试连接的回退规则一致）
        if (hasOldPass && newPass == null
            && (!baseUrl.equals(currentBaseNorm) || !username.equals(currentUserNorm))) {
            throw new IllegalArgumentException("接口地址或账号已变更，请重新填写登录密码后保存");
        }

        String passEnc = newPass != null ? cipher.encrypt(newPass) : currentPassEnc;
        boolean hasPass = passEnc != null && !passEnc.isBlank();

        // 静态令牌：null/不传=不修改；"__CLEAR__"=清除；其它=解密后密文落库
        String currentTokenEnc = cfg.getOrDefault(AttConfigService.KEY_ZK_TOKEN, "");
        String rawToken = dto != null ? dto.getToken() : null;
        String tokenEnc;
        boolean clearToken = "__CLEAR__".equals(rawToken);
        if (clearToken) {
            tokenEnc = "";
        } else if (rawToken != null && !rawToken.isBlank()) {
            String norm = rawToken.trim();
            if (norm.regionMatches(true, 0, "Bearer ", 0, 7)) norm = norm.substring(7).trim();
            if (norm.isEmpty()) throw new IllegalArgumentException("访问令牌无效");
            tokenEnc = cipher.encrypt(norm);
        } else {
            tokenEnc = currentTokenEnc;
        }
        boolean hasToken = tokenEnc != null && !tokenEnc.isBlank();

        if (enabled) {
            if (username.isBlank()) throw new IllegalArgumentException("启用同步前请填写账号");
            // 静态令牌模式下也要求账号（查询日志与归属），但不再强制要求密码
            if (!hasToken && !hasPass) throw new IllegalArgumentException("启用同步前请填写密码或访问令牌");
        }

        Map<String, String> values = new LinkedHashMap<>();
        values.put(AttConfigService.KEY_ZK_ENABLED, enabled ? "1" : "0");
        values.put(AttConfigService.KEY_ZK_BASE_URL, baseUrl);
        values.put(AttConfigService.KEY_ZK_USERNAME, username);
        if (newPass != null) values.put(AttConfigService.KEY_ZK_PASSWORD, passEnc);
        if (rawToken != null) values.put(AttConfigService.KEY_ZK_TOKEN, tokenEnc);
        values.put(AttConfigService.KEY_ZK_LOOKBACK_DAYS, String.valueOf(lookback));
        values.put(AttConfigService.KEY_ZK_INTERVAL_MIN, String.valueOf(interval));
        values.put(AttConfigService.KEY_ZK_MODE, mode);
        values.put(AttConfigService.KEY_ZK_TIMES, AttPullSchedule.formatTimes(fixedTimes));
        values.put(AttConfigService.KEY_ZK_RETENTION_DAYS, String.valueOf(retention));
        int written = configService.putAll(values);
        if (written != values.size()) {
            throw new IllegalStateException("保存配置未完整写入，请重试");
        }
        return viewConfig();
    }

    /**
     * 测试连接（不影响已保存配置）：优先使用请求里填写的地址/账号/密码；
     * 密码留空时仅允许在「地址与账号均与已保存配置一致」时回退已保存密码
     * （地址或账号变更必须现场重填密码，防止已保存密码被发往新目标）。
     * 对外失败信息仅给脱敏分类，HTTP 状态/外部 Description 只写服务端日志。
     */
    public Map<String, Object> testConnection(ZkSyncTestDTO dto) {
        Map<String, String> cfg = configService.snapshot();
        String savedBaseRaw = nonBlank(cfg.get(AttConfigService.KEY_ZK_BASE_URL))
            ? cfg.get(AttConfigService.KEY_ZK_BASE_URL) : ZkSyncValidator.DEFAULT_BASE_URL;
        String savedBase = ZkSyncValidator.normalizeBaseUrl(savedBaseRaw);
        String savedUserRaw = cfg.getOrDefault(AttConfigService.KEY_ZK_USERNAME, "");
        String savedUser = ZkSyncValidator.normalizeUsername(savedUserRaw);
        String baseRaw = dto != null && nonBlank(dto.getBaseUrl()) ? dto.getBaseUrl() : savedBase;
        String baseUrl = ZkSyncValidator.normalizeBaseUrl(baseRaw);
        String userRaw = dto != null && nonBlank(dto.getUsername()) ? dto.getUsername() : savedUser;
        String username = ZkSyncValidator.normalizeUsername(userRaw);
        if (username.isBlank()) throw new IllegalArgumentException("请填写账号");

        // 凭据解析：现场 token > 已保存 token（地址/账号未变）> 现场密码 > 已保存密码（解密失败明确报错）
        Credential cred = resolveCredential(cfg, dto, baseUrl, username, savedBase, savedUser, true);
        int lookback = clampDays(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_LOOKBACK_DAYS),
            ZkSyncValidator.DEFAULT_LOOKBACK_DAYS));

        long startMs = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            ZkAttendanceClient client = new ZkAttendanceClient(baseUrl, username, cred.password,
                CONNECT_TIMEOUT_MS, TEST_READ_TIMEOUT_MS, 5 * 60 * 1000L,
                ZkAttendanceClient.DEFAULT_MAX_RESPONSE_BYTES, cred.token);
            LocalDate today = LocalDate.now();
            String start = TS.format(today.minusDays(lookback).atStartOfDay());
            String end = TS.format(today.plusDays(1).atStartOfDay().minusSeconds(1));
            ZkAttendanceClient.PageResult page = client.queryPage(start, end, 1, 1);
            out.put("ok", true);
            out.put("authMode", cred.token != null ? "token" : "password");
            out.put("message", "连接成功：" + (cred.token != null ? "令牌" : "账号密码")
                + "鉴权与考勤查询接口正常（抽查 " + page.rows.size() + " 条）");
        } catch (Exception e) {
            log.warn("外部考勤测试连接失败 baseUrl={} username={} mode={}: {}",
                baseUrl, username, cred.token != null ? "token" : "password", e.getMessage());
            out.put("ok", false);
            out.put("message", "连接失败：" + safeCategoryMessage(e));
            out.put("diagnosis", diagnose(e, cred.token != null));
        }
        out.put("durationMs", System.currentTimeMillis() - startMs);
        return out;
    }

    /** 解析后的鉴权凭据：token 与 password 二选一（token 优先） */
    private static final class Credential {
        final String token;
        final String password;
        Credential(String token, String password) {
            this.token = token;
            this.password = password;
        }
    }

    /**
     * 统一凭据解析（测试连接与正式同步共用）。
     * <p>顺序：现场 token → 已保存 token（仅地址/账号未变时）→ 现场密码 → 已保存密码。
     * <p>关键修复：已保存的密文若能解出但为空（典型：加密密钥变更/丢失导致 Tag mismatch），
     * 明确抛错要求重新填写，绝不再静默用空密码去登录（那会让服务端返回误导性的溢出异常）。
     *
     * @param allowFieldToken 测试连接允许现场 token；正式同步只读取已保存 token
     */
    private Credential resolveCredential(Map<String, String> cfg, ZkSyncTestDTO dto,
                                         String baseUrl, String username, String savedBase, String savedUser,
                                         boolean allowFieldToken) {
        // 1) 现场 token（测试连接）
        if (allowFieldToken && dto != null && nonBlank(dto.getToken())) {
            return new Credential(normalizeTokenText(dto.getToken()), "");
        }
        // 2) 已保存 token（地址/账号未变，避免令牌被发往新目标）
        String tokenEnc = cfg.get(AttConfigService.KEY_ZK_TOKEN);
        if (nonBlank(tokenEnc) && baseUrl.equals(savedBase) && username.equals(savedUser)) {
            String token = normalizeTokenText(cipher.decrypt(tokenEnc));
            if (token != null && !token.isBlank()) return new Credential(token, "");
            // 令牌密文解不开 → 明确提示（令牌同样是加密存储）
            throw new CredentialBrokenException("已保存的访问令牌无法解密（加密密钥已变更或丢失），"
                + "请在系统设置重新粘贴令牌，或清除令牌改回账号密码登录");
        }
        // 地址/账号变更且没有现场 token：拒绝回退任何已保存凭据
        if (!baseUrl.equals(savedBase) || !username.equals(savedUser)) {
            throw new IllegalArgumentException("接口地址或账号已变更，请重新填写密码或令牌后测试连接");
        }
        // 3) 现场密码
        String fieldPwd = dto != null ? ZkSyncValidator.normalizePasswordOrNull(dto.getPassword()) : null;
        if (fieldPwd != null && !fieldPwd.isBlank()) return new Credential(null, fieldPwd);
        // 4) 已保存密码
        String pwdEnc = cfg.get(AttConfigService.KEY_ZK_PASSWORD);
        if (nonBlank(pwdEnc)) {
            String pwd = cipher.decrypt(pwdEnc);
            if (pwd == null || pwd.isBlank()) {
                throw new CredentialBrokenException("已保存的密码无法解密（加密密钥已变更或丢失），"
                    + "请在系统设置重新填写密码并保存；如为容器部署，请确认 ATT_CRED_KEY 或密钥文件已持久化");
            }
            return new Credential(null, pwd);
        }
        throw new IllegalArgumentException("请填写密码或访问令牌（或先在系统设置保存）");
    }

    private static String normalizeTokenText(String token) {
        if (token == null || token.isBlank()) return null;
        String t = token.trim();
        if (t.regionMatches(true, 0, "Bearer ", 0, 7)) t = t.substring(7).trim();
        return t.isEmpty() ? null : t;
    }

    /** 凭据不可用（密钥变更/丢失导致解密失败）：对外直接展示明确提示，归类为配置问题 */
    private static final class CredentialBrokenException extends RuntimeException {
        CredentialBrokenException(String message) { super(message); }
    }

    /** 手动立即同步：未开启直接拒绝；并发执行拒绝；其余执行结果（含失败原因）在摘要中返回 */
    public Map<String, Object> runManualSync() {
        return runManualSync(false);
    }

    /**
     * 手动立即同步。
     *
     * @param restoreDeleted true=先清除镜像表的 MANUAL_DELETED 标记再同步，用于测试后把已删除的外部投影重新建回来；
     *                       false=保持原语义，人工删除的记录不复活
     */
    public Map<String, Object> runManualSync(boolean restoreDeleted) {
        if (!isEnabled()) throw new IllegalStateException("外部考勤同步已关闭，请先开启开关");
        return execute(TRIGGER_MANUAL, restoreDeleted);
    }

    /** 定时触发：未开启/正在运行/异常均静默兜底，绝不影响主业务与下一轮调度 */
    public void syncScheduled() {
        try {
            if (!isEnabled()) return;
            if (running.get()) {
                log.debug("外部考勤同步正在执行，跳过本轮定时触发");
                return;
            }
            Map<String, Object> s = execute(TRIGGER_SCHEDULED, false);
            if (Boolean.TRUE.equals(s.get("ok"))) {
                log.info("外部考勤定时同步完成: {}", s.get("message"));
            } else {
                log.warn("外部考勤定时同步未成功: {}", s.get("message"));
            }
        } catch (Throwable e) {
            log.error("外部考勤定时同步异常（已忽略，不影响下轮）: {}", e.getMessage());
        }
    }

    /** 同步执行核心：单飞锁 + 分页拉取 + 每页投影 + 状态落库。任何异常都被收敛到返回摘要。 */
    private Map<String, Object> execute(String trigger, boolean restoreDeleted) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("上一次外部考勤同步尚未结束，请稍后再试");
        }
        int restoredDeleted = 0;
        long startMs = System.currentTimeMillis();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("time", LocalDateTime.now().format(TS));
        summary.put("trigger", trigger);
        summary.put("ok", false);
        summary.put("message", "");
        int pages = 0, fetched = 0, errorPages = 0;
        int mirrorNew = 0, mirrorUpdated = 0, projectedNew = 0, projectedUpdated = 0;
        int removed = 0, noPunch = 0, duplicate = 0, conflict = 0, invalid = 0, error = 0;
        int autoCreated = 0, autoCreateBlocked = 0, manualKept = 0, mirrorPurged = 0;
        boolean timedOut = false;
        int autoCreateLeft = ZkAttendanceProjectionService.MAX_AUTO_CREATE_PER_SYNC;
        try {
            Map<String, String> cfg = configService.snapshot();
            if (!truthy(cfg.get(AttConfigService.KEY_ZK_ENABLED))) {
                throw new IllegalStateException("外部考勤同步已关闭");
            }
            if (restoreDeleted) {
                restoredDeleted = projectionService.resetManualDeleted();
                log.info("外部考勤同步：已清除 {} 条人工删除标记，本轮将重新投影", restoredDeleted);
            }
            String baseUrl = ZkSyncValidator.normalizeBaseUrl(cfg.get(AttConfigService.KEY_ZK_BASE_URL));
            String username = ZkSyncValidator.normalizeUsername(cfg.get(AttConfigService.KEY_ZK_USERNAME));
            if (username.isBlank()) throw new IllegalArgumentException("未配置同步账号");
            // 凭据统一解析：静态令牌优先；密码解密失败时明确报错（不再静默用空密码登录）
            Credential cred = resolveCredential(cfg, null, baseUrl, username, baseUrl, username, false);
            summary.put("authMode", cred.token != null ? "token" : "password");
            int lookback = clampDays(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_LOOKBACK_DAYS),
                ZkSyncValidator.DEFAULT_LOOKBACK_DAYS));
            LocalDate today = LocalDate.now();
            String winStart = TS.format(today.minusDays(lookback).atStartOfDay());
            String winEnd = TS.format(today.plusDays(1).atStartOfDay().minusSeconds(1));
            summary.put("windowStart", winStart);
            summary.put("windowEnd", winEnd);

            ZkAttendanceClient client = new ZkAttendanceClient(baseUrl, username, cred.password,
                CONNECT_TIMEOUT_MS, SYNC_READ_TIMEOUT_MS, 5 * 60 * 1000L,
                ZkAttendanceClient.DEFAULT_MAX_RESPONSE_BYTES, cred.token);
            int pageIndex = 1, pageCount = 1;
            progressPages = 0;
            progressTotalPages = 0;
            progressFetched = 0;
            while (pageIndex <= pageCount && pages < MAX_PAGES) {
                if (System.currentTimeMillis() - startMs >= MAX_SYNC_DURATION_MS) {
                    timedOut = true;
                    break;
                }
                ZkAttendanceClient.PageResult page = client.queryPage(winStart, winEnd, pageIndex, PAGE_SIZE);
                pages++;
                pageCount = Math.max(1, page.pageCount);
                fetched += page.rows.size();
                progressPages = pages;
                progressTotalPages = pageCount;
                progressFetched = fetched;
                if (!page.rows.isEmpty()) {
                    try {
                        ZkAttendanceProjectionService.PageStats ps =
                            projectionService.ingestPage(page.rows, autoCreateLeft);
                        mirrorNew += ps.getMirrorNew();
                        mirrorUpdated += ps.getMirrorUpdated();
                        projectedNew += ps.getProjectedNew();
                        projectedUpdated += ps.getProjectedUpdated();
                        removed += ps.getRemoved();
                        noPunch += ps.getNoPunch();
                        duplicate += ps.getDuplicate();
                        conflict += ps.getConflict();
                        invalid += ps.getInvalid();
                        error += ps.getError();
                        autoCreated += ps.getAutoCreated();
                        autoCreateLeft = Math.max(0, autoCreateLeft - ps.getAutoCreated());
                        autoCreateBlocked += ps.getAutoCreateBlocked();
                        manualKept += ps.getManualKept();
                    } catch (Exception e) {
                        errorPages++;
                        log.error("外部考勤第 {} 页入库失败（{} 条），继续后续页: {}",
                            pageIndex, page.rows.size(), e.getMessage());
                    }
                }
                if (page.rows.isEmpty()) break;
                pageIndex++;
            }
            // 镜像表保留策略：只清过期镜像，不动 att_record 投影；失败不影响本轮同步结果
            try {
                int retention = clampRetention(parseIntDefault(cfg.get(AttConfigService.KEY_ZK_RETENTION_DAYS),
                    ZkSyncValidator.DEFAULT_RETENTION_DAYS));
                mirrorPurged = projectionService.cleanupExpired(retention);
            } catch (Exception e) {
                log.warn("外部考勤镜像过期清理失败: {}", e.getMessage());
            }
            if (autoCreateBlocked > 0) {
                try {
                    opLogService.logSystem("ZK_AUTO_CREATE_LIMIT", "外部考勤同步",
                        "本轮自动建档达到上限（" + ZkAttendanceProjectionService.MAX_AUTO_CREATE_PER_SYNC
                            + " 人），另有 " + autoCreateBlocked + " 条记录待下轮处理");
                } catch (Exception ignore) { /* 审计失败不影响同步 */ }
            }
            boolean ok = errorPages == 0 && !timedOut;
            summary.put("ok", ok);
            summary.put("message", timedOut
                ? "同步达到单次时长上限（" + (MAX_SYNC_DURATION_MS / 60000) + " 分钟），已完成 " + pages
                    + " 页、拉取 " + fetched + " 条；剩余记录将由后续同步继续处理"
                : (ok
                    ? "同步完成：拉取 " + fetched + " 条，新增投影 " + projectedNew + " 条，更新 " + projectedUpdated
                        + " 条，移除 " + removed + " 条"
                    : "部分页面入库失败（" + errorPages + " 页），其余页已同步；拉取 " + fetched + " 条"));
            if (!ok && notifyService != null) {
                notifyService.sendAsync("ZK_SYNC_FAIL", "外部考勤同步未完全成功", String.valueOf(summary.get("message")));
            }
        } catch (Exception e) {
            summary.put("ok", false);
            summary.put("message", safeCategoryMessage(e));
            log.warn("外部考勤同步失败 trigger={}: {}", trigger, e.getMessage());
            if (notifyService != null) {
                notifyService.sendAsync("ZK_SYNC_FAIL", "外部考勤同步失败", String.valueOf(summary.get("message")));
            }
            if (TRIGGER_SCHEDULED.equals(trigger)) {
                try {
                    opLogService.logSystem("ZK_SYNC_FAIL", "外部考勤同步", "定时同步失败：" + summary.get("message"));
                } catch (Exception ignore) { /* 审计失败不影响状态记录 */ }
            }
        } finally {
            summary.put("pages", pages);
            summary.put("fetched", fetched);
            summary.put("errorPages", errorPages);
            summary.put("mirrorNew", mirrorNew);
            summary.put("mirrorUpdated", mirrorUpdated);
            summary.put("projectedNew", projectedNew);
            summary.put("projectedUpdated", projectedUpdated);
            summary.put("removed", removed);
            summary.put("noPunch", noPunch);
            summary.put("duplicate", duplicate);
            summary.put("conflict", conflict);
            summary.put("invalid", invalid);
            summary.put("error", error);
            summary.put("autoCreated", autoCreated);
            summary.put("autoCreateBlocked", autoCreateBlocked);
            summary.put("manualKept", manualKept);
            summary.put("restoredDeleted", restoredDeleted);
            summary.put("mirrorPurged", mirrorPurged);
            summary.put("timedOut", timedOut);
            summary.put("durationMs", System.currentTimeMillis() - startMs);
            running.set(false);
            recordStatus(summary);
            // 本轮同步有新增/更新的真实打卡投影 → 触发白名单视同出勤生成（各页事务已提交）
            if ((projectedNew > 0 || projectedUpdated > 0) && whitelistTriggerService != null) {
                whitelistTriggerService.onSyncDataArrived();
            }
        }
        return summary;
    }

    private void recordStatus(Map<String, Object> summary) {
        Map<String, String> values = new LinkedHashMap<>();
        String now = LocalDateTime.now().format(TS);
        values.put(AttConfigService.KEY_ZK_LAST_RUN, now);
        if (Boolean.TRUE.equals(summary.get("ok"))) values.put(AttConfigService.KEY_ZK_LAST_SUCCESS, now);
        try {
            values.put(AttConfigService.KEY_ZK_LAST_RESULT, JSON.writeValueAsString(summary));
        } catch (Exception e) {
            log.warn("外部考勤同步结果序列化失败: {}", e.getMessage());
        }
        try {
            configService.putAll(values);
        } catch (Exception e) {
            log.warn("外部考勤同步状态写入失败: {}", e.getMessage());
        }
    }

    private static Object parseLastResult(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return JSON.readValue(raw, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("ok", false);
            fallback.put("message", "历史同步结果格式异常");
            return fallback;
        }
    }

    /**
     * 连接诊断引擎：把失败异常归到具体阶段/原因，并给出可执行的下一步建议。
     * 仅返回脱敏分类与建议，不返回外部响应原文/密码/令牌。
     */
    private static Map<String, Object> diagnose(Throwable e, boolean tokenMode) {
        String m = e == null || e.getMessage() == null ? "" : e.getMessage();
        String stage = "未知阶段", category = "unknown", title = "外部考勤接口调用失败";
        List<String> suggestions = new ArrayList<>();
        if (m.contains("无法解密") || m.contains("账号或密码为空")) {
            stage = "本地凭据"; category = "credential"; title = "本地保存的登录凭据无法解密";
            suggestions.add("在系统设置重新填写登录密码并保存");
            suggestions.add("容器部署请确认 ATT_CRED_KEY 或 data/.att-cred-key 与保存密码时一致且已持久化");
            suggestions.add("如只是临时测试，可粘贴浏览器 F12 抓包得到的访问令牌兜底（令牌会过期）");
        } else if (m.contains("静态访问令牌已失效")) {
            stage = "令牌鉴权"; category = "token_expired"; title = "访问令牌已失效";
            suggestions.add("在云端网页重新登录后抓取最新 Authorization Bearer Token 并粘贴保存");
            suggestions.add("或在访问令牌栏填 CLEAR 清除令牌，改回账号密码登录");
        } else if (m.contains("获取服务器时间戳")) {
            stage = "基础连通性"; category = "network_or_base_url"; title = "无法获取外部考勤服务器版本信息";
            suggestions.add("检查接口地址与端口是否可从本服务所在网络访问");
            suggestions.add("确认外部考勤服务已启动，且防火墙未拦截");
        } else if (looksLikeServerFault(m)) {
            stage = "账号登录"; category = "server_fault"; title = "外部考勤服务端异常";
            suggestions.add("这是云端服务端自身返回的异常，与本地网络和密码格式无关");
            suggestions.add("联系考勤系统管理员检查云端服务状态/日志");
            suggestions.add("可先用浏览器抓包令牌临时兜底，同时排查云端账号状态");
        } else if (m.contains("登录失败")) {
            stage = "账号登录"; category = "auth"; title = "外部考勤账号登录失败";
            suggestions.add("核对接口地址、登录账号与密码（注意大小写与空格）");
            suggestions.add("确认云端账号未被禁用、锁定或要求修改密码");
            suggestions.add("如密码刚在云端修改过，请在本系统重新填写并保存");
        } else if (m.contains("Authorization") || m.contains("接口调用失败") || m.contains("接口返回非 JSON")
            || m.contains("响应超过大小上限")) {
            stage = "考勤查询"; category = "query_api"; title = "考勤查询接口调用异常";
            suggestions.add("确认账号有查询「考勤记录」的权限");
            suggestions.add("检查接口地址是否指向正确的考勤服务版本");
            suggestions.add("如使用令牌模式，请更新令牌或改用账号密码登录");
        } else if (m.contains("HTTP 请求失败")) {
            stage = "网络连接"; category = "network"; title = "无法连接外部考勤接口";
            suggestions.add("检查接口地址、端口与网络连通性（本服务所在机器能否访问目标地址）");
            suggestions.add("确认目标服务未停机、未改端口");
            suggestions.add("如为 HTTPS 自签证书或代理环境，请联系管理员确认网络策略");
        } else {
            suggestions.add("查看后台日志中的“外部考勤测试连接失败”记录获取更详细信息");
            suggestions.add("核对接口地址、账号、密码/令牌与网络后重试");
        }
        if (tokenMode && "unknown".equals(category)) {
            suggestions.add("当前为静态令牌模式，可先更新令牌或填 CLEAR 改回账号密码登录");
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("stage", stage);
        d.put("category", category);
        d.put("title", title);
        d.put("suggestions", suggestions);
        return d;
    }

    /**
     * 对外错误信息脱敏：不返回外部 HTTP 状态、响应 Description、URL 等可被用于内网探测的信号，
     * 仅按失败阶段给出分类提示；详细原因只写服务端日志。
     */
    private static String safeCategoryMessage(Throwable e) {
        String m = e == null || e.getMessage() == null ? "" : e.getMessage();
        // 凭据解密失败/令牌失效：这些提示由我们自己生成，明确且不含敏感信息，直接透传，
        // 避免被下面的"登录失败/账号密码"分类吞掉而误导用户反复改密码。
        if (e instanceof CredentialBrokenException) return m;
        if (m.contains("无法解密") || m.contains("静态访问令牌已失效")) return m;
        if (m.contains("账号或密码为空")) return "外部考勤凭据解密失败，请在系统设置重新填写密码或检查加密密钥（ATT_CRED_KEY）";
        if (m.contains("获取服务器时间戳")) return "无法获取外部考勤服务器版本信息，请检查接口地址、端口与网络";
        if (looksLikeServerFault(m)) return "外部考勤服务端异常，请检查服务状态或联系考勤系统管理员";
        if (m.contains("登录失败")) return "外部考勤账号登录失败，请检查账号与密码";
        if (m.contains("Authorization") || m.contains("接口调用失败") || m.contains("接口返回非 JSON")
            || m.contains("响应超过大小上限")) {
            return "外部考勤查询接口调用异常，请检查接口地址、账号权限与返回格式";
        }
        if (m.contains("HTTP 请求失败")) return "无法连接外部考勤接口，请检查接口地址、端口与网络";
        return "外部考勤接口调用异常，请检查配置或查看后台日志";
    }

    /**
     * 中控服务端自身异常特征：这类返回说明对方在处理请求时抛异常（如 .NET 溢出/越界/空引用），
     * 与账号密码是否正确无关；必须与真正的“登录失败/凭据错误”区分，避免误导用户反复改密码。
     * 仅用于内部消息分类，不对外泄露对方 Description 原文。
     */
    private static boolean looksLikeServerFault(String message) {
        if (message == null || message.isEmpty()) return false;
        String s = message.toLowerCase(java.util.Locale.ROOT);
        return s.contains("arithmetic operation resulted in an overflow")
            || s.contains("index was outside the bounds")
            || s.contains("object reference not set")
            || s.contains("unhandled exception")
            || s.contains("nullreferenceexception")
            || s.contains("argumentoutofrangeexception")
            || s.contains("divide by zero");
    }

    private static int clampRetention(int v) {
        return Math.min(Math.max(v, 0), ZkSyncValidator.MAX_RETENTION_DAYS);
    }

    private static boolean truthy(String v) {
        return v != null && ("1".equals(v) || "true".equalsIgnoreCase(v) || "on".equalsIgnoreCase(v));
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static int parseIntDefault(String v, int def) {
        if (v == null || v.isBlank()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clampDays(int v) {
        return Math.min(Math.max(v, 0), ZkSyncValidator.MAX_LOOKBACK_DAYS);
    }

    private static int clampInterval(int v) {
        return Math.min(Math.max(v, 1), ZkSyncValidator.MAX_INTERVAL_MIN);
    }
}

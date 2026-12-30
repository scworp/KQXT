package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.service.AttStatusService;
import com.att.service.PermService;
import com.att.service.ZkAttendanceSyncService;
import com.att.task.ZkAttendanceSyncScheduler;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 顶栏状态：外部同步摘要（仅具备 system.config 的角色返回）+ 当期待处置异常数（仅具备 exception.view 的角色返回）。
 * <p>
 * 权限分级：入口要求 dashboard.view；但字段再按功能权限裁剪，避免考勤管理员/查看员仅凭 dashboard.view
 * 通过接口拿到外部考勤同步时间/条数/结果摘要或异常数量。
 */
@RestController
@RequestMapping("/api/header")
public class HeaderStatusController {

    private static final Logger log = LoggerFactory.getLogger(HeaderStatusController.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ZkAttendanceSyncService syncService;
    private final ZkAttendanceSyncScheduler scheduler;
    private final AttStatusService statusService;
    private final PermService permService;
    private final AttUserMapper userMapper;

    private volatile long pendingCacheAt = 0L;
    private volatile int pendingCache = 0;
    private volatile String pendingCacheDate = "";

    public HeaderStatusController(ZkAttendanceSyncService syncService, ZkAttendanceSyncScheduler scheduler,
                                  AttStatusService statusService, PermService permService,
                                  AttUserMapper userMapper) {
        this.syncService = syncService;
        this.scheduler = scheduler;
        this.statusService = statusService;
        this.permService = permService;
        this.userMapper = userMapper;
    }

    @GetMapping("/status")
    @RequirePerm(Perms.DASHBOARD_VIEW)
    public Result<?> status(HttpServletRequest request) {
        Set<String> perms = Collections.emptySet();
        try {
            Object uid = request.getAttribute("userId");
            if (uid instanceof Number n) {
                AttUser user = userMapper.selectById(n.longValue());
                if (user != null) perms = permService.effectiveOf(user);
            }
        } catch (Exception e) {
            log.warn("顶栏读取当前用户权限失败: {}", e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverTime", LocalDateTime.now().format(TS));

        // 外部同步摘要只对 system.config 角色返回；无权限时字段为 null（前端自动隐藏胶囊）
        if (perms.contains(Perms.SYSTEM_CONFIG)) {
            Map<String, Object> zk = new LinkedHashMap<>();
            try {
                Map<String, Object> v = syncService.viewConfig();
                zk.put("enabled", v.get("enabled"));
                zk.put("running", v.get("running"));
                zk.put("lastRun", v.get("lastRun"));
                zk.put("lastSuccess", v.get("lastSuccess"));
                zk.put("nextRun", scheduler.nextRunAt());
                zk.put("progress", v.get("progress"));
                Object lr = v.get("lastResult");
                if (lr instanceof Map<?, ?> m) {
                    zk.put("lastOk", m.get("ok"));
                    zk.put("lastMessage", m.get("message"));
                    zk.put("lastTime", m.get("time"));
                    zk.put("lastFetched", m.get("fetched"));
                    zk.put("lastManualKept", m.get("manualKept"));
                }
            } catch (Exception e) {
                log.warn("顶栏读取外部同步状态失败: {}", e.getMessage());
                zk.put("enabled", false);
            }
            out.put("zk", zk);
        } else {
            out.put("zk", null);
        }

        // 待处置异常数只对 exception.view 角色返回
        if (perms.contains(Perms.EXCEPTION_VIEW)) {
            String today = LocalDate.now().toString();
            long now = System.currentTimeMillis();
            if (!today.equals(pendingCacheDate) || now - pendingCacheAt > 30_000L) {
                try {
                    Object p = statusService.dashboardStats(LocalDate.now()).get("pendingExceptions");
                    pendingCache = p instanceof Number ? ((Number) p).intValue() : 0;
                } catch (Exception e) {
                    log.debug("顶栏统计待处置异常失败: {}", e.getMessage());
                }
                pendingCacheAt = now;
                pendingCacheDate = today;
            }
            out.put("pendingExceptions", pendingCache);
        } else {
            out.put("pendingExceptions", 0);
        }
        return Result.ok(out);
    }
}

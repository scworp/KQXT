package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.dto.ZkSyncConfigDTO;
import com.att.dto.ZkSyncTestDTO;
import com.att.service.OpLogService;
import com.att.service.ZkAttendanceSyncService;
import com.att.service.ZkPersonMapService;
import com.att.service.ZkReconcileService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 外部考勤接口同步配置（系统设置页使用，权限 system.config，默认仅超级管理员）。
 * <p>
 * 端点：
 * <ul>
 *   <li>GET  /api/config/zkSync      读取配置（密码只返回 passwordSet）与最近同步结果</li>
 *   <li>PUT  /api/config/zkSync      保存配置（密码加密落库；留空表示不修改）</li>
 *   <li>POST /api/config/zkSync/test 测试连接（可用表单值，留空回退已保存配置）</li>
 *   <li>POST /api/config/zkSync/run  立即同步（需已开启同步开关；restoreDeleted=true 时先清除人工删除标记再投影）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/config/zkSync")
public class ZkSyncConfigController {

    private final ZkAttendanceSyncService syncService;
    private final ZkReconcileService reconcileService;
    private final ZkPersonMapService personMapService;
    private final OpLogService opLog;
    private final com.att.task.ZkAttendanceSyncScheduler syncScheduler;

    public ZkSyncConfigController(ZkAttendanceSyncService syncService, ZkReconcileService reconcileService,
                                  ZkPersonMapService personMapService, OpLogService opLog,
                                  com.att.task.ZkAttendanceSyncScheduler syncScheduler) {
        this.syncService = syncService;
        this.reconcileService = reconcileService;
        this.personMapService = personMapService;
        this.opLog = opLog;
        this.syncScheduler = syncScheduler;
    }

    @GetMapping
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<Map<String, Object>> getConfig() {
        Map<String, Object> view = syncService.viewConfig();
        view.put("nextRun", syncScheduler.nextRunAt());
        return Result.ok(view);
    }

    @PutMapping
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> saveConfig(@RequestBody ZkSyncConfigDTO dto, HttpServletRequest request) {
        try {
            boolean passwordChanged = dto != null && dto.getPassword() != null && !dto.getPassword().isBlank();
            Map<String, Object> view = syncService.saveConfig(dto);
            String detail = "启用:" + view.get("enabled")
                + " 地址:" + view.get("baseUrl")
                + " 账号:" + view.get("username")
                + " 回看:" + view.get("lookbackDays") + "天"
                + " 方式:" + view.get("mode")
                + ("FIXED".equals(view.get("mode"))
                    ? " 定时时刻:" + view.get("times")
                    : " 间隔:" + view.get("intervalMin") + "min")
                + " 密码:" + (passwordChanged ? "已更新"
                : (Boolean.TRUE.equals(view.get("passwordSet")) ? "未修改" : "未设置"));
            opLog.log(request, "ZK_SYNC_CONFIG", "外部考勤同步", detail);
            return Result.ok(view);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/test")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> testConnection(@RequestBody(required = false) ZkSyncTestDTO dto,
                                    HttpServletRequest request) {
        try {
            Map<String, Object> result = syncService.testConnection(dto);
            boolean ok = Boolean.TRUE.equals(result.get("ok"));
            String msg = String.valueOf(result.get("message"));
            if (msg.length() > 200) msg = msg.substring(0, 200);
            opLog.log(request, "ZK_SYNC_TEST", "外部考勤接口", (ok ? "成功: " : "失败: ") + msg);
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 同步对账中心：按日期范围实时统计镜像原始行、未打卡、有效打卡、投影/人工保留/重复/冲突/异常，
     * 并返回按日汇总与可下钻分页明细。口径与 {@link ZkReconcileService} 注释一致。
     */
    @GetMapping("/reconcile")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> reconcile(@RequestParam(required = false) String startDate,
                               @RequestParam(required = false) String endDate,
                               @RequestParam(required = false, defaultValue = "ALL") String state,
                               @RequestParam(required = false, defaultValue = "") String keyword,
                               @RequestParam(required = false, defaultValue = "1") int page,
                               @RequestParam(required = false, defaultValue = "20") int size) {
        try {
            return Result.ok(reconcileService.reconcile(startDate, endDate, state, keyword, page, size));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 数据准确性测试工作台：跨层一致性检查（恒等式/投影/时间/人员/未投影/本地多余记录） */
    @GetMapping("/accuracy")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> accuracy(@RequestParam(required = false) String startDate,
                              @RequestParam(required = false) String endDate) {
        try {
            return Result.ok(reconcileService.accuracy(startDate, endDate));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 人员匹配治理：未匹配/已绑定列表 */
    @GetMapping("/personMap/list")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> personMapList(@RequestParam(required = false, defaultValue = "UNMATCHED") String status,
                                   @RequestParam(required = false, defaultValue = "") String keyword,
                                   @RequestParam(required = false, defaultValue = "1") int page,
                                   @RequestParam(required = false, defaultValue = "20") int size) {
        return Result.ok(personMapService.list(status, keyword, page, size));
    }

    /** 人员匹配治理：候选人员搜索 */
    @GetMapping("/personMap/persons")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> personMapPersons(@RequestParam(required = false, defaultValue = "") String keyword) {
        return Result.ok(personMapService.searchPersons(keyword, 30));
    }

    /** 人员匹配治理：绑定外部工号到已有人员 */
    @PostMapping("/personMap/bind")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> personMapBind(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            String code = body == null || body.get("externalCode") == null ? null : String.valueOf(body.get("externalCode"));
            Long personId = null;
            try {
                if (body != null && body.get("personId") != null) personId = Long.valueOf(String.valueOf(body.get("personId")));
            } catch (NumberFormatException ignore) { /* 交由服务层报“请选择要绑定的人员” */ }
            Map<String, Object> r = personMapService.bind(code, personId);
            opLog.log(request, "ZK_USER_BIND", "外部人员匹配",
                "外部工号:" + r.get("externalCode") + " -> " + r.get("personName") + "（考勤号:" + r.get("personAttNumber") + "）");
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 人员匹配治理：解除绑定 */
    @PostMapping("/personMap/unbind")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> personMapUnbind(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            String code = body == null || body.get("externalCode") == null ? null : String.valueOf(body.get("externalCode"));
            int n = personMapService.unbind(code);
            opLog.log(request, "ZK_USER_UNBIND", "外部人员匹配", "解除外部工号绑定:" + code + "（删除 " + n + " 条）");
            return Result.ok(n);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/run")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> runNow(@RequestParam(defaultValue = "false") boolean restoreDeleted,
                            HttpServletRequest request) {
        if (!syncService.isEnabled()) {
            return Result.fail(409, "外部考勤同步已关闭，请先开启开关");
        }
        try {
            Map<String, Object> summary = syncService.runManualSync(restoreDeleted);
            boolean ok = Boolean.TRUE.equals(summary.get("ok"));
            String detail = (ok ? "成功: " : "失败: ") + summary.get("message")
                + " (拉取:" + summary.get("fetched")
                + " 新增:" + summary.get("projectedNew")
                + " 更新:" + summary.get("projectedUpdated")
                + " 移除:" + summary.get("removed")
                + " 冲突:" + summary.get("conflict")
                + " 重复:" + summary.get("duplicate")
                + " 人工保留:" + summary.get("manualKept")
                + (restoreDeleted ? " 恢复删除:" + summary.get("restoredDeleted") : "") + ")";
            opLog.log(request, restoreDeleted ? "ZK_SYNC_RESTORE_RUN" : "ZK_SYNC_RUN", "外部考勤同步", detail);
            return Result.ok(summary);
        } catch (IllegalStateException e) {
            return Result.fail(409, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }
}

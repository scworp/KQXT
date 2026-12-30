package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.service.BackupService;
import com.att.service.OpLogService;
import com.att.util.BootRestore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 备份与恢复管理（系统设置页）：列表、立即备份、校验、下载、恢复预检与指引。
 * <p>
 * 恢复不在运行中的服务内直接覆盖数据库文件（SQLite 文件被占用时强换会导致损坏或丢事务），
 * 而是提供“预检（完整性 + SHA-256 校验）+ 停服恢复指引”，由部署脚本在停服状态下完成文件替换。
 */
@RestController
@RequestMapping("/api/config/backups")
public class BackupAdminController {

    private final BackupService backupService;
    private final OpLogService opLog;
    private final String dbPath;

    public BackupAdminController(BackupService backupService, OpLogService opLog,
                                 @Value("${spring.datasource.url:}") String datasourceUrl) {
        this.backupService = backupService;
        this.opLog = opLog;
        String p = BootRestore.dbPathFromUrl(datasourceUrl);
        this.dbPath = p != null ? p : System.getenv().getOrDefault("ATT_DB", "./att.db");
    }

    @GetMapping
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> list() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir", backupService.getBackupDir());
        out.put("backups", backupService.listBackups());
        return Result.ok(out);
    }

    @PostMapping("/run")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> runNow(HttpServletRequest request) {
        boolean ok = backupService.manualBackup();
        opLog.log(request, "BACKUP_MANUAL", "数据库备份", ok ? "手动备份成功" : "手动备份失败（请查看任务健康/审计）");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("message", ok ? "备份完成且完整性校验通过" : "备份失败，请查看后台任务健康或服务端日志");
        out.put("backups", backupService.listBackups());
        return Result.ok(out);
    }

    @PostMapping("/verify")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> verify(@RequestBody Map<String, Object> body) {
        try {
            String name = body == null || body.get("name") == null ? null : String.valueOf(body.get("name"));
            return Result.ok(backupService.verifyBackup(name));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @GetMapping("/download")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public ResponseEntity<?> download(@RequestParam("name") String name) {
        try {
            File f = backupService.resolveBackup(name);
            Resource resource = new FileSystemResource(f);
            String encoded = URLEncoder.encode(f.getName(), StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(f.length())
                .body(resource);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("code", 400, "msg", e.getMessage()));
        }
    }

    @PostMapping("/restorePreflight")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> restorePreflight(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            String name = body == null || body.get("name") == null ? null : String.valueOf(body.get("name"));
            Map<String, Object> verify = backupService.verifyBackup(name);
            String path = String.valueOf(verify.get("path"));
            List<String> steps = new ArrayList<>();
            steps.add("先点「立即备份」保留当前数据库（或在恢复前手工备份 data/att.db）。");
            steps.add("停止考勤服务（Docker/NAS 部署执行 docker stop kq-attendance；Windows 部署执行 stop.bat）。");
            steps.add("在部署目录执行恢复脚本：powershell -ExecutionPolicy Bypass -File restore.ps1 -BackupFile \"" + path + "\"；"
                + "Docker/NAS 部署请将备份文件复制覆盖部署目录 data/att.db（容器内路径以实际挂载为准）。");
            steps.add("启动考勤服务（docker start kq-attendance / start.bat），登录后检查「后台任务健康」与考勤记录。");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("name", verify.get("name"));
            out.put("path", path);
            out.put("verified", verify);
            out.put("steps", steps);
            out.put("command", "powershell -ExecutionPolicy Bypass -File restore.ps1 -BackupFile \"" + path + "\"");
            boolean ok = Boolean.TRUE.equals(verify.get("ok"));
            opLog.log(request, "BACKUP_RESTORE_PREFLIGHT", "数据库恢复预检",
                "备份:" + name + " 校验:" + (ok ? "通过" : "未通过") + " " + verify.get("message"));
            return Result.ok(out);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 一键恢复第一段：校验备份 → 写待恢复标记 → 留审计 → 延迟退出让容器重启。
     * 第二段在 BootRestore.applyOnBoot（Spring 启动前）完成实际文件覆盖。
     */
    @PostMapping("/restore")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> restore(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String name = body == null || body.get("name") == null ? null : String.valueOf(body.get("name"));
        final Map<String, Object> verify;
        try {
            verify = backupService.verifyBackup(name);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
        if (!Boolean.TRUE.equals(verify.get("ok"))) {
            return Result.fail(400, "备份校验未通过，拒绝恢复：" + verify.get("message"));
        }
        String operator = String.valueOf(request.getAttribute("username"));
        java.io.File backup = new java.io.File(String.valueOf(verify.get("path")));
        try {
            BootRestore.request(dbPath, backup.toPath(), operator);
        } catch (Exception e) {
            return Result.fail(500, "写恢复标记失败，已中止恢复：" + e.getMessage());
        }
        opLog.log(request, "BACKUP_RESTORE_REQUEST", "数据库恢复请求",
            "备份:" + verify.get("name") + " 校验通过，已写恢复标记，等待服务重启执行覆盖");

        // 延迟退出：确保 Result 响应先送达前端，再由容器 restart 策略拉起执行第二段。
        Thread t = new Thread(() -> {
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            System.exit(0);
        }, "restore-reboot");
        t.setDaemon(true);
        t.start();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", verify.get("name"));
        out.put("message", "备份校验通过，恢复标记已写入，服务即将重启完成恢复（约 10-30 秒）");
        return Result.ok(out);
    }

    /** 本次启动是否由一键恢复而来（供前端显示「已从xx备份恢复」提示）。 */
    @GetMapping("/lastRestore")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> lastRestore() {
        Map<String, Object> out = new LinkedHashMap<>();
        String result = BootRestore.readResult(dbPath);
        out.put("restored", result != null && (result.startsWith("OK") || result.startsWith("FAIL")));
        out.put("result", result);
        return Result.ok(out);
    }

    /** 前端关闭恢复提示时清除结果标记（不影响审计）。 */
    @DeleteMapping("/lastRestore")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> clearLastRestore() {
        BootRestore.clearResult(dbPath);
        return Result.ok("已清除");
    }
}

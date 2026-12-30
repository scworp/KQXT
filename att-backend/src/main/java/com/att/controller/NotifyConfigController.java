package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.service.NotifyService;
import com.att.service.OpLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 消息提醒（Webhook）配置：查看、保存、发送测试消息。
 * 权限沿用系统设置 system.config（默认仅超级管理员）。
 */
@RestController
@RequestMapping("/api/config/notify")
public class NotifyConfigController {

    private final NotifyService notifyService;
    private final OpLogService opLog;

    public NotifyConfigController(NotifyService notifyService, OpLogService opLog) {
        this.notifyService = notifyService;
        this.opLog = opLog;
    }

    @GetMapping
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> getConfig() {
        return Result.ok(notifyService.viewConfig());
    }

    @PutMapping
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> saveConfig(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
            String type = body == null || body.get("type") == null ? "GENERIC" : String.valueOf(body.get("type"));
            String url = body == null || body.get("url") == null ? null : String.valueOf(body.get("url"));
            Map<String, Object> view = notifyService.saveConfig(enabled, type, url);
            opLog.log(request, "NOTIFY_CONFIG", "消息提醒",
                "启用:" + view.get("enabled") + " 类型:" + view.get("type") + " 地址:" + (Boolean.TRUE.equals(view.get("urlSet")) ? "已设置" : "未设置"));
            return Result.ok(view);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/test")
    @RequirePerm(Perms.SYSTEM_CONFIG)
    public Result<?> test(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            String type = body == null || body.get("type") == null ? "GENERIC" : String.valueOf(body.get("type"));
            String url = body == null || body.get("url") == null ? null : String.valueOf(body.get("url"));
            Map<String, Object> r = notifyService.testSend(type, url);
            boolean ok = Boolean.TRUE.equals(r.get("ok"));
            opLog.log(request, "NOTIFY_TEST", "消息提醒", (ok ? "成功: " : "失败: ") + r.get("message"));
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }
}

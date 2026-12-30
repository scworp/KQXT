package com.att.controller;

import com.att.common.Result;
import com.att.service.AttStatusService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 考勤统计点模型：前端据此动态生成"状态列"（如 上午签到 / 下午签到 / 下午下班）
 */
@RestController
@RequestMapping("/api/status")
public class AttStatusController {

    private final AttStatusService statusService;

    public AttStatusController(AttStatusService statusService) {
        this.statusService = statusService;
    }

    @GetMapping("/points")
    @com.att.common.RequirePerm({})
    public Result<List<Map<String, Object>>> points() {
        return Result.ok(statusService.pointColumns());
    }
}
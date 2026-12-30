package com.att.controller;

import com.att.common.Result;
import com.att.dto.HandleDTO;
import com.att.service.AttDailyService;
import com.att.service.OpLogService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 考勤日汇总：全部实时计算，与考勤记录页共享同一判定口径
 */
@RestController
@RequestMapping("/api/daily")
public class AttDailyController {

    private final AttDailyService dailyService;
    private final OpLogService opLog;

    public AttDailyController(AttDailyService dailyService, OpLogService opLog) {
        this.dailyService = dailyService;
        this.opLog = opLog;
    }

    @GetMapping("/byDate")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<List<Map<String, Object>>> byDate(@RequestParam String date,
                                                    @RequestParam(required = false) String department,
                                                    HttpServletRequest request) {
        List<Map<String, Object>> rows = dailyService.listByDate(LocalDate.parse(date), department);
        maskIfNotAdmin(rows, request);
        return Result.ok(rows);
    }

    @GetMapping("/byRange")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<List<Map<String, Object>>> byRange(@RequestParam String startDate,
                                                     @RequestParam String endDate,
                                                     @RequestParam(required = false) String department,
                                                     HttpServletRequest request) {
        LocalDate s = LocalDate.parse(startDate), e = LocalDate.parse(endDate);
        if (s.isAfter(e)) return Result.fail(400, "开始日期不能晚于结束日期");
        if (s.plusDays(31).isBefore(e)) return Result.fail(400, "区间查询不能超过 31 天");
        List<Map<String, Object>> rows = dailyService.listByDateRange(s, e, department);
        maskIfNotAdmin(rows, request);
        return Result.ok(rows);
    }

    @GetMapping("/byPerson")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<List<Map<String, Object>>> byPerson(@RequestParam String attNumber,
                                                      @RequestParam String startDate,
                                                      @RequestParam String endDate,
                                                      HttpServletRequest request) {
        LocalDate s = LocalDate.parse(startDate), e = LocalDate.parse(endDate);
        if (s.isAfter(e)) return Result.fail(400, "开始日期不能晚于结束日期");
        if (s.plusDays(92).isBefore(e)) return Result.fail(400, "个人区间查询不能超过 92 天");
        List<Map<String, Object>> rows = dailyService.listByPerson(attNumber, s, e);
        maskIfNotAdmin(rows, request);
        return Result.ok(rows);
    }

    @GetMapping("/page")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<Page<Map<String, Object>>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String department,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer handled,
            HttpServletRequest request) {
        Page<Map<String, Object>> result = dailyService.page(page, size, date, department, status, handled);
        maskIfNotAdmin(result.getRecords(), request);
        return Result.ok(result);
    }

    /**
     * 隐私口径：精确打卡时刻（统计点 punchTime）仅超管可见，非超管返回前裁剪。
     * 必须在日汇总统计（出勤率等）完成后调用，裁剪只影响展示数据；超管本人不受影响。
     */
    private void maskIfNotAdmin(List<Map<String, Object>> rows, HttpServletRequest request) {
        if (!com.att.common.Roles.isSuperAdmin(request)) {
            com.att.service.AttStatusService.maskPunchTimes(rows);
        }
    }

    /**
     * 异常处置：补卡/免责按统计点修正，确认异常仅标记已处置
     */
    @PutMapping("/handle")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_HANDLE)
    public Result<?> handle(@RequestBody HandleDTO dto, HttpServletRequest request) {
        if (dto.getAttNumber() == null && dto.getId() == null) return Result.fail("缺少考勤号码或记录ID");
        boolean ok = dailyService.handleDaily(dto, (String) request.getAttribute("username"));
        if (ok) {
            opLog.log(request, "DAILY_HANDLE", "日汇总 " + dto.getAttNumber() + " " + dto.getDate(),
                typeText(dto.getType()) + (dto.getRemark() != null ? " 原因:" + dto.getRemark() : ""));
        }
        return ok ? Result.ok("处置成功") : Result.fail("记录不存在");
    }

    @GetMapping("/dashboard")
    @com.att.common.RequirePerm(com.att.common.Perms.DASHBOARD_VIEW)
    public Result<Map<String, Object>> dashboard(@RequestParam String date) {
        return Result.ok(dailyService.dashboard(LocalDate.parse(date)));
    }

    /**
     * 异常模式分析（近30天连续迟到/频繁缺卡）
     */
    @GetMapping("/analysis")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<List<Map<String, Object>>> analysis(@RequestParam(required = false) String date) {
        LocalDate d = date != null && !date.isBlank() ? LocalDate.parse(date) : LocalDate.now();
        return Result.ok(dailyService.analyzePatterns(d));
    }

    @GetMapping("/summary/dept")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_VIEW)
    public Result<List<Map<String, Object>>> summaryByDept(@RequestParam String startDate,
                                                           @RequestParam String endDate,
                                                           @RequestParam(required = false) String department) {
        return Result.ok(dailyService.summaryByDepartment(LocalDate.parse(startDate), LocalDate.parse(endDate), department));
    }

    /**
     * 兼容旧接口：状态一律实时计算，此处仅刷新处置标记载体快照
     */
    @PostMapping("/generate")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_HANDLE)
    public Result<?> generate(@RequestParam String date) {
        dailyService.generateDailySummary(LocalDate.parse(date));
        return Result.ok("生成完成");
    }

    /**
     * 撤销处置：恢复待处置，并回滚本次处置写入的修正记录（按 handle_ref 精确对应）。
     * 与处置同权（daily.handle）——能处置就能撤销，不必再找超管。
     */
    @PutMapping("/unhandle")
    @com.att.common.RequirePerm(com.att.common.Perms.DAILY_HANDLE)
    public Result<?> unhandle(@RequestBody HandleDTO dto, HttpServletRequest request) {
        if (dto.getId() == null && (dto.getAttNumber() == null || dto.getDate() == null)) {
            return Result.fail("缺少记录ID或考勤号码+日期");
        }
        Map<String, Object> r = dailyService.unhandleDaily(dto.getId(), dto.getAttNumber(), dto.getDate(),
            dto.getRemark());
        if (!Boolean.TRUE.equals(r.get("ok"))) {
            return Result.fail(String.valueOf(r.get("message")));
        }
        String detail = "撤销" + typeText((String) r.get("previousType"))
            + "（原备注:" + (r.get("previousRemark") == null ? "无" : r.get("previousRemark")) + "）"
            + "，回滚修正 " + r.get("revertedFixes") + " 条"
            + (dto.getRemark() == null || dto.getRemark().isBlank() ? "" : " 原因:" + dto.getRemark());
        opLog.log(request, "DAILY_UNHANDLE", "日汇总 " + r.get("attNumber") + " " + r.get("date"), detail);
        return Result.ok(r);
    }

    /** 处置类型中文名：审计详情写给管理员看，直接落 CORRECT/EXEMPT/CONFIRM 没人看得懂 */
    private static String typeText(String type) {
        if (type == null) return "";
        return switch (type) {
            case "CORRECT" -> "补卡";
            case "EXEMPT" -> "免责";
            case "CONFIRM" -> "确认异常";
            default -> type;
        };
    }
}



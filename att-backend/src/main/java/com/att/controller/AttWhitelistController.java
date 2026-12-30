package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttWhitelist;
import com.att.service.AttWhitelistService;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/whitelist")
public class AttWhitelistController {

    private final AttWhitelistService whitelistService;
    private final com.att.mapper.AttPersonMapper personMapper;
    private final com.att.service.OpLogService opLog;
    private final com.att.service.WhitelistWindowService windowService;

    public AttWhitelistController(AttWhitelistService whitelistService,
                                  com.att.mapper.AttPersonMapper personMapper,
                                  com.att.service.OpLogService opLog,
                                  com.att.service.WhitelistWindowService windowService) {
        this.whitelistService = whitelistService;
        this.personMapper = personMapper;
        this.opLog = opLog;
        this.windowService = windowService;
    }

    /** 白名单随机打卡时间范围设置（含当前生效规则的允许范围，供页面按规则约束录入） */
    @GetMapping("/randomWindows")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_VIEW)
    public Result<Map<String, Object>> randomWindows() {
        return Result.ok(windowService.settingsView());
    }

    /**
     * 保存白名单随机打卡时间范围。
     * 每个时段必须完整落在当前生效打卡规则的对应签到/签退窗内，越界返回 400 并说明允许范围。
     */
    @PutMapping("/randomWindows")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> saveRandomWindows(@RequestBody Map<String, Object> body,
                                       jakarta.servlet.http.HttpServletRequest request) {
        try {
            Map<String, Object> view = windowService.save(body);
            opLog.log(request, "WHITELIST_UPDATE", "白名单随机时间范围", "按打卡规则约束更新随机窗口");
            return Result.ok(view);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_VIEW)
    public Result<List<AttWhitelist>> list() {
        return Result.ok(whitelistService.listAllIncludingDisabled());
    }

    @GetMapping("/enabled")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_VIEW)
    public Result<List<AttWhitelist>> listEnabled() {
        return Result.ok(whitelistService.listEnabled());
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> save(@RequestBody AttWhitelist w, jakarta.servlet.http.HttpServletRequest request) {
        if (w.getAttNumber() == null || w.getAttNumber().isBlank()) return Result.fail(400, "考勤号码不能为空");
        String bad = validateRandomWindow(w);
        if (bad != null) return Result.fail(400, bad);
        com.att.entity.AttPerson p = personMapper.selectOne(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.att.entity.AttPerson>()
                .eq(com.att.entity.AttPerson::getAttNumber, w.getAttNumber()));
        if (p == null || Integer.valueOf(1).equals(p.getDeleted())) {
            return Result.fail(400, "考勤号码不存在人员: " + w.getAttNumber());
        }
        if (com.att.service.AttStatusService.isExemptOn(p, LocalDate.now())) {
            return Result.fail(400, "「" + p.getName() + "」已设置免考勤，无需加入白名单（免考勤人员不参与打卡考核）");
        }
        w.setPersonId(p.getId());
        w.setPersonName(p.getName());
        boolean ok = whitelistService.save(w);
        if (ok) opLog.log(request, "WHITELIST_CREATE", w.getPersonName() + "(" + w.getAttNumber() + ")", null);
        return Result.ok(ok);
    }

    @PutMapping
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> update(@RequestBody AttWhitelist w, jakarta.servlet.http.HttpServletRequest request) {
        String bad = validateRandomWindow(w);
        if (bad != null) return Result.fail(400, bad);
        if (w.getAttNumber() != null && !w.getAttNumber().isBlank()) {
            com.att.entity.AttPerson p = personMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.att.entity.AttPerson>()
                    .eq(com.att.entity.AttPerson::getAttNumber, w.getAttNumber()));
            if (p == null || Integer.valueOf(1).equals(p.getDeleted())) {
                return Result.fail(400, "考勤号码不存在人员: " + w.getAttNumber());
            }
            if (com.att.service.AttStatusService.isExemptOn(p, LocalDate.now())) {
                return Result.fail(400, "「" + p.getName() + "」已设置免考勤，无需加入白名单（免考勤人员不参与打卡考核）");
            }
            w.setPersonId(p.getId());
            w.setPersonName(p.getName());
        }
        boolean ok = whitelistService.update(w);
        if (ok) opLog.log(request, "WHITELIST_UPDATE", "白名单#" + w.getId(), null);
        return Result.ok(ok);
    }

    /** 条目级随机窗基础校验：起止必须成对且起早于止（全局随机窗另按规则窗强校验） */
    private static String validateRandomWindow(AttWhitelist w) {
        boolean hasStart = w.getRandomStart() != null;
        boolean hasEnd = w.getRandomEnd() != null;
        if (hasStart != hasEnd) return "随机窗口起止须同时填写，或同时留空使用全局设置";
        if (hasStart && !w.getRandomStart().isBefore(w.getRandomEnd())) {
            return "随机窗口起必须早于止";
        }
        return null;
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> delete(@PathVariable Long id, jakarta.servlet.http.HttpServletRequest request) {
        boolean ok = whitelistService.delete(id);
        if (ok) opLog.log(request, "WHITELIST_DELETE", "白名单#" + id, null);
        return Result.ok(ok);
    }

    @PutMapping("/{id}/enabled")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> toggleEnabled(@PathVariable Long id, @RequestParam int enabled,
                                   jakarta.servlet.http.HttpServletRequest request) {
        boolean ok;
        try {
            ok = whitelistService.toggleEnabled(id, enabled);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
        if (ok) opLog.log(request, "WHITELIST_TOGGLE", "白名单#" + id, "enabled=" + enabled);
        return Result.ok(ok);
    }

    /**
     * 手动触发白名单自动打卡
     * 支持三种用法：
     *   1. 不传参数 —— 只生成今天
     *   2. 传 date（可配合单条id）—— 生成指定某天
     *   3. 传 startDate + endDate（可配合单条id）—— 批量重生成历史时间段
     * 规则：只生成"签到窗已结束"的时段（如上午10点生成，下午13:00~13:30窗口未结束则跳过并提示稍后再点），
     *       不产生未来时间的打卡；不允许生成未来日期（范围自动截断到今天）。
     */
    @PostMapping("/run")
    @com.att.common.RequirePerm(com.att.common.Perms.WHITELIST_EDIT)
    public Result<?> run(
            @RequestParam(required = false) String date,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) Long id,
            jakarta.servlet.http.HttpServletRequest request) {
        try {
            LocalDate today = LocalDate.now();
            Object result;
            if (startDate != null && !startDate.isBlank() && endDate != null && !endDate.isBlank()) {
                LocalDate s = LocalDate.parse(startDate);
                LocalDate e = LocalDate.parse(endDate);
                if (s.isAfter(today)) return Result.fail("不能为未来日期生成打卡，最早可选今天");
                if (e.isAfter(today)) e = today;
                result = whitelistService.autoPunchForRange(s, e, id);
            } else {
                LocalDate d = (date != null && !date.isBlank()) ? LocalDate.parse(date) : today;
                if (d.isAfter(today)) return Result.fail("不能为未来日期生成打卡，最早可选今天");
                result = whitelistService.autoPunchForDate(d, id, true);
            }
            opLog.log(request, "WHITELIST_RUN", "白名单自动生成", date != null ? date : startDate + "~" + endDate);
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            return Result.fail(e.getMessage());
        }
    }
}



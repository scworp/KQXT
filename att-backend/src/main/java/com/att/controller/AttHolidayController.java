package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttHoliday;
import com.att.service.AttHolidayService;
import com.att.service.HolidaySyncService;
import com.att.service.OpLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/holiday")
public class AttHolidayController {

    private final AttHolidayService holidayService;
    private final HolidaySyncService syncService;
    private final OpLogService opLog;

    public AttHolidayController(AttHolidayService holidayService, HolidaySyncService syncService,
                                OpLogService opLog) {
        this.holidayService = holidayService;
        this.syncService = syncService;
        this.opLog = opLog;
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_VIEW)
    public Result<List<AttHoliday>> list() {
        return Result.ok(holidayService.listAll());
    }

    @GetMapping("/byMonth")
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_VIEW)
    public Result<List<AttHoliday>> byMonth(@RequestParam int year, @RequestParam int month) {
        return Result.ok(holidayService.listByMonth(year, month));
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_EDIT)
    public Result<?> save(@RequestBody AttHoliday h, HttpServletRequest request) {
        if (h.getDate() == null || h.getType() == null || h.getType().isBlank()) {
            return Result.fail(400, "日期与类型不能为空");
        }
        Result<?> r;
        try {
            r = Result.ok(holidayService.save(h));
        } catch (org.springframework.dao.DuplicateKeyException
                 | org.springframework.jdbc.UncategorizedSQLException e) {
            return Result.fail(400, "该日期已存在节假日配置: " + h.getDate() + "，请直接修改原条目");
        }
        // 休息日直接决定当天全员判定为 REST 还是缺卡，属于最高影响的配置类操作，必须审计
        opLog.log(request, "HOLIDAY_CREATE", String.valueOf(h.getDate()),
            "类型:" + ("WORK".equals(h.getType()) ? "工作日(调休上班)" : "休息日")
                + (h.getRemark() == null ? "" : " 备注:" + h.getRemark()));
        return r;
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_EDIT)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        AttHoliday h = holidayService.getById(id);
        Result<?> r = Result.ok(holidayService.delete(id));
        opLog.log(request, "HOLIDAY_DELETE",
            h != null && h.getDate() != null ? String.valueOf(h.getDate()) : "休息日#" + id,
            h == null ? null : "类型:" + h.getType() + "（当天恢复为按星期自动判定）");
        return r;
    }

    /** 在线同步国家法定节假日（多镜像 + 内置兜底，智能去重） */
    @PostMapping("/sync")
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_EDIT)
    public Result<HolidaySyncService.SyncResult> sync(@RequestParam(defaultValue = "0") int year,
                                                      HttpServletRequest request) {
        if (year == 0) year = java.time.LocalDate.now().getYear();
        Result<HolidaySyncService.SyncResult> r = syncService.sync(year);
        if (r.getCode() == 200 && r.getData() != null) {
            opLog.log(request, "HOLIDAY_SYNC", "同步" + year + "年国家法定节假日", r.getData().summary());
        }
        return r;
    }

    /** 从本地 JSON 文件导入节假日 */
    @PostMapping("/import")
    @com.att.common.RequirePerm(com.att.common.Perms.HOLIDAY_EDIT)
    public Result<HolidaySyncService.SyncResult> importFile(@RequestParam("file") MultipartFile file,
                                                            HttpServletRequest request) {
        Result<HolidaySyncService.SyncResult> r = syncService.importFile(file);
        if (r.getCode() == 200 && r.getData() != null) {
            opLog.log(request, "HOLIDAY_IMPORT", "导入国家法定节假日", r.getData().summary());
        }
        return r;
    }
}

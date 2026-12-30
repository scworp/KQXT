package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttDepartment;
import com.att.service.AttDepartmentService;
import com.att.service.OpLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 部门管理（ADMIN 管维护；读接口 VIEWER+，供人员编辑下拉等场景使用）
 */
@RestController
@RequestMapping("/api/department")
public class AttDepartmentController {

    private final AttDepartmentService service;
    private final OpLogService opLog;

    public AttDepartmentController(AttDepartmentService service, OpLogService opLog) {
        this.service = service;
        this.opLog = opLog;
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_VIEW)
    public Result<List<AttDepartment>> list() {
        return Result.ok(service.listWithCount());
    }

    /** 启用中的部门名称列表（人员编辑下拉） */
    @GetMapping("/enabled")
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_VIEW)
    public Result<List<String>> enabled() {
        return Result.ok(service.listEnabledNames());
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_EDIT)
    public Result<AttDepartment> save(@RequestBody AttDepartment d, HttpServletRequest request) {
        AttDepartment saved = service.saveOrUpdate(d);
        opLog.log(request, "DEPT_SAVE", saved.getName(),
            (d.getId() == null ? "新增部门" : "修改部门") + " sort=" + saved.getSort()
                + " enabled=" + saved.getEnabled()
                + " parent=" + (saved.getParentId() == null ? "无（一级部门）" : saved.getParentId()));
        return Result.ok(saved);
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_EDIT)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        AttDepartment d = service.listWithCount().stream()
            .filter(x -> x.getId().equals(id)).findFirst().orElse(null);
        service.delete(id);
        opLog.log(request, "DEPT_DELETE", d != null ? d.getName() : String.valueOf(id), "删除部门");
        return Result.ok(null);
    }

    /** 历史记录部门校正：预览差异 */
    @GetMapping("/fixPreview")
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_VIEW)
    public Result<List<Map<String, Object>>> fixPreview() {
        return Result.ok(service.fixPreview());
    }

    /** 历史记录部门校正：执行 */
    @PostMapping("/fixRecords")
    @com.att.common.RequirePerm(com.att.common.Perms.DEPARTMENT_EDIT)
    public Result<Map<String, Object>> fixRecords(HttpServletRequest request) {
        int fixed = service.fixRecords();
        int dailyFixed = service.fixDailyRecords();
        opLog.log(request, "DEPT_FIX_RECORDS", "部门校正",
            "历史记录部门快照对齐档案（排除数据保留人员），修正打卡记录 " + fixed + " 条、日汇总 " + dailyFixed + " 条");
        return Result.ok(Map.of("fixed", fixed, "dailyFixed", dailyFixed));
    }
}

package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttPerson;
import com.att.service.AttPersonService;
import com.att.service.OpLogService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/person")
public class AttPersonController {

    private final AttPersonService personService;
    private final OpLogService opLog;
    private final com.att.service.PersonImportService personImportService;

    public AttPersonController(AttPersonService personService, OpLogService opLog,
                               com.att.service.PersonImportService personImportService) {
        this.personService = personService;
        this.opLog = opLog;
        this.personImportService = personImportService;
    }

    /**
     * 批量导入人员花名册（Excel .xls/.xlsx 或 CSV/TXT）。
     * <p>
     * 表头按名称识别（姓名/考勤号/部门/入职日期 等，列顺序随意），格式与编码处理复用
     * {@link com.att.service.ImportParser#parseRawTable}。逐行独立入库：不合格的行跳过并回报原因，
     * 不会因为一行错误让整批失败。部门名不存在时自动建立部门。
     */
    @PostMapping("/import")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> importExcel(@RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                 HttpServletRequest request) {
        if (file == null || file.isEmpty()) return Result.fail(400, "请先选择文件");
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String lower = filename.toLowerCase();
        if (!(lower.endsWith(".xls") || lower.endsWith(".xlsx")
            || lower.endsWith(".csv") || lower.endsWith(".txt"))) {
            return Result.fail(400, "仅支持 .xls / .xlsx / .csv / .txt 格式");
        }
        try {
            byte[] content = file.getBytes();
            if (content.length == 0) return Result.fail(400, "文件内容为空");
            java.util.List<java.util.List<String>> table =
                com.att.service.ImportParser.parseRawTable(content, filename);
            java.util.List<com.att.service.PersonImportParser.Row> rows =
                com.att.service.PersonImportParser.parse(table);
            java.util.Map<String, Object> r = personImportService.importBatch(rows);
            opLog.log(request, "PERSON_IMPORT", "文件:" + filename,
                "总行数:" + r.get("totalRows") + " 导入:" + r.get("importedRows")
                    + " 跳过:" + r.get("skippedRows")
                    + (((java.util.List<?>) r.get("createdDepartments")).isEmpty() ? ""
                        : " 新建部门:" + r.get("createdDepartments")));
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (java.io.IOException e) {
            return Result.fail(400, "文件读取失败: " + e.getMessage());
        } catch (RuntimeException e) {
            return Result.fail(400, "文件解析失败：" + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }


    /** 人员统计数量（总/在职/离职/停用/已删除/当前生效免考勤/实际参与打卡考勤） */
    @GetMapping("/stats")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<java.util.Map<String, Object>> stats(
            @RequestParam(required = false) String department) {
        return Result.ok(personService.stats(department));
    }

    @GetMapping("/page")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<Page<AttPerson>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String department,
            @RequestParam(defaultValue = "false") boolean includeDeleted,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) Boolean hasLeave,
            @RequestParam(required = false) Boolean exempt) {
        return Result.ok(personService.page(page, size, keyword, department, includeDeleted, status, hasLeave, exempt));
    }

    /**
     * 恢复已软删除人员。
     * 软删期间考勤号仍被唯一索引占用，不存在同号在职人员，因此恢复不会冲突；
     * 恢复后状态置为在职，但白名单不会自动启用（需管理员确认是否继续免打卡）。
     */
    @PutMapping("/{id}/restore")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> restore(@PathVariable Long id, HttpServletRequest request) {
        AttPerson p = personService.getById(id);
        if (p == null) return Result.fail(404, "人员不存在");
        if (!Integer.valueOf(1).equals(p.getDeleted())) return Result.fail(400, "该人员未被删除，无需恢复");
        boolean ok = personService.restore(id);
        if (ok) {
            opLog.log(request, "PERSON_RESTORE", p.getName() + "(" + p.getAttNumber() + ")",
                "恢复为在职；关联配置未自动启用");
            return Result.ok("已恢复");
        }
        return Result.fail(400, "恢复失败");
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<List<AttPerson>> list() {
        return Result.ok(personService.listAll());
    }

    @GetMapping("/departments")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<List<String>> departments() {
        return Result.ok(personService.listDepartments());
    }

    @GetMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<AttPerson> getById(@PathVariable Long id) {
        return Result.ok(personService.getById(id));
    }

    /** 考勤号占用即时检查（前端编辑人员失焦时提示）：occupied=true 表示已被占用 */
    @GetMapping("/checkAttNumber")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_VIEW)
    public Result<java.util.Map<String, Object>> checkAttNumber(@RequestParam String attNumber,
                                                                @RequestParam(required = false) Long excludeId) {
        AttPerson hit = personService.getByAttNumberAny(attNumber);
        boolean occupied = hit != null && (excludeId == null || !hit.getId().equals(excludeId));
        return Result.ok(java.util.Map.of(
            "occupied", occupied,
            "owner", occupied && hit.getName() != null ? hit.getName() : ""));
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> save(@RequestBody AttPerson person, HttpServletRequest request) {
        String err = validatePerson(person, true);
        if (err != null) return Result.fail(400, err);
        if (personService.getByAttNumberAny(person.getAttNumber()) != null) {
            return Result.fail(400, "考勤号已存在（含已删除人员）：" + person.getAttNumber());
        }
        if (person.getStatus() == null) person.setStatus(1);
        if (person.getDeleted() == null) person.setDeleted(0);
        boolean ok;
        try {
            ok = personService.save(person);
        } catch (RuntimeException e) {
            if (isDupAttNumber(e)) return Result.fail(400, "考勤号已存在（含已删除人员）：" + person.getAttNumber());
            throw e;
        }
        if (ok) opLog.log(request, "PERSON_CREATE", person.getName() + "(" + person.getAttNumber() + ")",
            "部门:" + person.getDepartment());
        return Result.ok(ok);
    }

    @PutMapping
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> update(@RequestBody AttPerson person, HttpServletRequest request) {
        if (person.getId() == null) return Result.fail(400, "人员ID不能为空");
        // update 允许只传部分字段（null 不更新），但显式传空串必须拦住：
        // 把考勤号改成空串会让该人的历史记录失去关联，姓名改空则界面显示为空白
        String err = validatePerson(person, false);
        if (err != null) return Result.fail(400, err);
        if (person.getAttNumber() != null && !person.getAttNumber().isBlank()) {
            AttPerson other = personService.getByAttNumberAny(person.getAttNumber());
            if (other != null && !other.getId().equals(person.getId())) {
                return Result.fail(400, "考勤号已被其他人员占用：" + person.getAttNumber());
            }
        }
        java.util.Map<String, Object> summary;
        try {
            summary = personService.updateWithAttNumberMigration(person);
        } catch (IllegalArgumentException e) {
            // 改号预检冲突：新号在历史打卡里已有记录，迁移会撞唯一索引
            return Result.fail(400, e.getMessage());
        } catch (RuntimeException e) {
            if (isDupAttNumber(e)) return Result.fail(400, "考勤号已被其他人员占用：" + person.getAttNumber());
            throw e;
        }
        if (Boolean.TRUE.equals(summary.get("changed"))) {
            // 改号是高风险操作（历史记录/白名单/修正/账号四处一起迁移），审计必须留下完整链路
            opLog.log(request, "PERSON_ATT_NO_CHANGE",
                person.getName() + "(" + summary.get("oldAttNumber") + " → " + summary.get("newAttNumber") + ")",
                "迁移 打卡" + summary.get("records") + "条 关联配置" + summary.get("whitelist")
                    + "条 修正" + summary.get("fixes") + "条 账号" + summary.get("users") + "个");
        } else {
            opLog.log(request, "PERSON_UPDATE", person.getName() + "(" + person.getAttNumber() + ")", null);
        }
        // 调部门联动回写历史记录（2026-12-24 方案 A）：单独留一条审计，谁在哪天把谁从哪个部门调到哪个部门、
        // 同步了多少条历史打卡一目了然（PERSON_UPDATE 本身 detail 为空，看不出部门变化）。
        if (Boolean.TRUE.equals(summary.get("deptChanged"))) {
            String deptTarget = (person.getName() != null ? person.getName() : "人员#" + person.getId())
                + "(" + (summary.get("newAttNumber") != null ? summary.get("newAttNumber") : person.getAttNumber()) + ")";
            String deptDetail = "ARCHIVE".equals(summary.get("deptSyncSkipped"))
                ? "部门 " + summary.get("oldDepartment") + " → " + summary.get("newDepartment")
                    + "（转入数据保留人员，历史记录保留原部门，不回写）"
                : "部门 " + summary.get("oldDepartment") + " → " + summary.get("newDepartment")
                    + "，同步历史打卡 " + summary.get("deptRecords") + " 条、日汇总 " + summary.get("deptDaily") + " 条";
            opLog.log(request, "PERSON_DEPT_SYNC", deptTarget, deptDetail);
        }
        return Result.ok(summary);
    }

    /**
     * 人员字段校验。
     *
     * @param create true=新建（姓名与考勤号必填）；false=更新（仅校验显式传入的值）
     */
    private String validatePerson(AttPerson p, boolean create) {
        if (p == null) return "人员信息不能为空";
        boolean hasName = p.getName() != null && !p.getName().isBlank();
        boolean hasAtt = p.getAttNumber() != null && !p.getAttNumber().isBlank();
        if (create) {
            if (!hasName) return "姓名必填";
            if (!hasAtt) return "考勤号码必填";
        } else {
            if (p.getName() != null && !hasName) return "姓名不能为空";
            if (p.getAttNumber() != null && !hasAtt) return "考勤号码不能为空";
        }
        if (hasAtt && p.getAttNumber().length() > 32) return "考勤号码不能超过 32 个字符";
        if (hasName && p.getName().length() > 50) return "姓名不能超过 50 个字符";
        if (p.getStatus() != null && p.getStatus() != 0 && p.getStatus() != 1) return "状态值只能为 0（停用）或 1（在职）";
        if (p.getLeaveDate() != null && !String.valueOf(p.getLeaveDate()).isBlank()) {
            try {
                java.time.LocalDate.parse(String.valueOf(p.getLeaveDate()).trim());
            } catch (Exception e) {
                return "离职日期格式应为 YYYY-MM-DD";
            }
        }
        return null;
    }

    /** sqlite唯一约束异常被Spring包装为UncategorizedSQLException，只能按信息匹配 */
    private static boolean isDupAttNumber(RuntimeException e) {
        return String.valueOf(e.getMessage()).contains("att_person.att_number");
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_DELETE)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        AttPerson p = personService.getById(id);
        // 删除人员 + 联动停用白名单是一个事务（见 AttPersonService.deleteWithWhitelist）。
        // 以前这两步在 Controller 里分开写，中间失败会留下「人删了、白名单还在」的半成品：
        // 白名单定时任务继续给已删除的人生成视同出勤的假打卡。
        boolean ok = personService.deleteWithWhitelist(id);
        if (ok) {
            opLog.log(request, "PERSON_DELETE", p != null ? p.getName() + "(" + p.getAttNumber() + ")" : "人员#" + id, "关联配置联动停用");
        }
        return Result.ok(ok);
    }

    @PutMapping("/{id}/status")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> toggleStatus(@PathVariable Long id, @RequestParam int status,
                                  @RequestParam(required = false) String leaveDate,
                                  HttpServletRequest request) {
        if (status != 0 && status != 1) return Result.fail(400, "状态值只能为 0（停用）或 1（在职）");
        if (leaveDate != null && !leaveDate.isBlank()) {
            try {
                java.time.LocalDate.parse(leaveDate.trim());
            } catch (Exception e) {
                return Result.fail(400, "离职日期格式应为 YYYY-MM-DD");
            }
        }
        boolean ok = personService.toggleStatus(id, status, leaveDate);
        if (ok) {
            String detail = status == 1
                ? "启用（复职，离职日期已清除）"
                : (leaveDate != null && !leaveDate.isBlank()
                    ? "离职登记，离职日期 " + leaveDate.trim()
                    : "停用（未登记离职日期，不计入统计）");
            opLog.log(request, "PERSON_STATUS", "人员#" + id, detail);
        }
        return Result.ok(ok);
    }

    /**
     * 设置/取消「免考勤」（经领导批准不参与日常打卡考核）。
     * <p>
     * 请求体：{attendanceExempt: 1|0, exemptStart: 'YYYY-MM-DD'（启用时空=今天）, exemptEnd: 可选（空=长期）,
     * exemptReason: 可选（批准依据/备注）}。
     * 生效后免考勤区间内不计入应出勤与考核，但在职身份与人数不变；启用时自动停用其白名单条目。
     */
    @PutMapping("/{id}/exempt")
    @com.att.common.RequirePerm(com.att.common.Perms.PERSON_EDIT)
    public Result<?> setExempt(@PathVariable Long id, @RequestBody(required = false) java.util.Map<String, Object> body,
                               HttpServletRequest request) {
        Object flag = body == null ? null : body.get("attendanceExempt");
        boolean exempt = "1".equals(String.valueOf(flag)) || Boolean.TRUE.equals(flag);
        java.time.LocalDate start = null, end = null;
        try {
            if (body != null && body.get("exemptStart") != null
                && !String.valueOf(body.get("exemptStart")).isBlank()) {
                start = java.time.LocalDate.parse(String.valueOf(body.get("exemptStart")).trim());
            }
            if (body != null && body.get("exemptEnd") != null
                && !String.valueOf(body.get("exemptEnd")).isBlank()) {
                end = java.time.LocalDate.parse(String.valueOf(body.get("exemptEnd")).trim());
            }
        } catch (Exception e) {
            return Result.fail(400, "免考勤日期格式应为 YYYY-MM-DD");
        }
        String reason = body == null || body.get("exemptReason") == null
            ? null : String.valueOf(body.get("exemptReason"));
        AttPerson p = personService.getById(id);
        String who = p == null ? "人员#" + id : p.getName() + "(" + p.getAttNumber() + ")";
        java.util.Map<String, Object> summary;
        try {
            summary = personService.setExempt(id, exempt, start, end, reason);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
        if (exempt) {
            String range = summary.get("start") + " ~ "
                + (summary.get("end") == null ? "长期" : summary.get("end"));
            StringBuilder detail = new StringBuilder("开启免考勤 ").append(range);
            if (reason != null && !reason.isBlank()) detail.append("；说明：").append(reason.trim());
            int off = summary.get("whitelistDisabled") instanceof Number n ? n.intValue() : 0;
            if (off > 0) detail.append("；自动停用关联配置 ").append(off).append(" 条");
            opLog.log(request, "PERSON_EXEMPT", who, detail.toString());
        } else {
            opLog.log(request, "PERSON_EXEMPT", who, "取消免考勤");
        }
        return Result.ok(summary);
    }
}

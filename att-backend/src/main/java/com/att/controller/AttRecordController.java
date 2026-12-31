package com.att.controller;

import com.att.common.Result;
import com.att.dto.ImportResultDTO;
import com.att.entity.AttRecord;
import com.att.service.AttRecordService;
import com.att.service.ImportParser;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/record")
public class AttRecordController {

    private static final Logger log = LoggerFactory.getLogger(AttRecordController.class);

    private final AttRecordService recordService;
    private final com.att.service.OpLogService opLog;
    private final com.att.service.AttConfigService configService;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;

    public AttRecordController(AttRecordService recordService, com.att.service.OpLogService opLog,
                               com.att.service.AttConfigService configService,
                               com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.recordService = recordService;
        this.opLog = opLog;
        this.configService = configService;
        this.mapper = mapper;
    }

    /**
     * 设备 Webhook 推送接口（鉴权见 AuthInterceptor 设备密钥校验）。
     * <p>
     * 2026-12-10 多品牌增强：除固定结构（attNumber/name/punchTime）外，支持在 att_config
     * 配置 <b>webhook.field.map</b>（JSON Pointer 映射，如 {@code {"attNumber":"/staffId","name":"/personName","punchTime":"/checkTime"}}），
     * 让支持"自定义 HTTP 上报"的其他品牌设备不改代码即可接入。映射只在固定结构缺关键字段时生效。
     */
    @PostMapping("/webhook")
    public Result<?> webhook(@RequestBody(required = false) com.fasterxml.jackson.databind.JsonNode body) {
        if (body == null || body.isMissingNode()) return Result.fail(400, "请求体为空");
        com.att.dto.WebhookDTO dto = tryConvert(body);
        if (dto == null || isMissingKey(dto)) {
            com.att.dto.WebhookDTO mapped = applyFieldMap(body);
            if (mapped != null) dto = mapped;
        }
        // 入参校验：缺字段或明显异常时间直接拒收，避免NPE并让设备得到明确反馈
        if (dto == null || dto.getAttNumber() == null || dto.getAttNumber().isBlank()
            || dto.getName() == null || dto.getName().isBlank() || dto.getPunchTime() == null) {
            return Result.fail(400, "参数缺失：name、attNumber、punchTime 为必填（或配置 webhook.field.map 映射）");
        }
        java.time.LocalDateTime pt = dto.getPunchTime();
        if (pt.isAfter(java.time.LocalDateTime.now().plusMinutes(5))) {
            return Result.fail(400, "打卡时间在未来，已拒收——请检查终端时钟");
        }
        if (pt.getYear() <= 2000) {
            return Result.fail(400, "打卡时间不晚于2000年，已拒收——终端时钟未同步");
        }
        boolean ok = recordService.receiveWebhook(dto);
        return Result.ok(ok ? "success" : "duplicate");
    }

    private boolean isMissingKey(com.att.dto.WebhookDTO dto) {
        return dto.getAttNumber() == null || dto.getAttNumber().isBlank() || dto.getPunchTime() == null;
    }

    /** 按固定结构反序列化（时间格式不符等异常返回 null） */
    private com.att.dto.WebhookDTO tryConvert(com.fasterxml.jackson.databind.JsonNode body) {
        try {
            return mapper.treeToValue(body, com.att.dto.WebhookDTO.class);
        } catch (Exception e) {
            // 外部设备与第三方平台普遍发 ISO 8601（2026-12-10T09:40:00），而全局 Jackson 按
            // "yyyy-MM-dd HH:mm:ss" 解析，直接失败会被误报成"参数缺失"，排查时极难联想到格式问题。
            // 这里把 T 换成空格重试一次，两种格式都能收。
            try {
                com.fasterxml.jackson.databind.JsonNode copy = body.deepCopy();
                com.fasterxml.jackson.databind.JsonNode t = copy.get("punchTime");
                if (t != null && t.isTextual() && t.asText().contains("T")) {
                    ((com.fasterxml.jackson.databind.node.ObjectNode) copy)
                        .put("punchTime", t.asText().replace('T', ' '));
                }
                return mapper.treeToValue(copy, com.att.dto.WebhookDTO.class);
            } catch (Exception ignore) {
                return null;
            }
        }
    }

    /**
     * 按 att_config webhook.field.map（JSON Pointer 映射）从任意 JSON 中提取标准字段。
     * punchTime 支持 "yyyy-MM-dd HH:mm:ss" 与 ISO "yyyy-MM-dd'T'HH:mm:ss" 两种格式。
     */
    private com.att.dto.WebhookDTO applyFieldMap(com.fasterxml.jackson.databind.JsonNode body) {
        String mapJson = configService.get("webhook.field.map", "");
        if (mapJson == null || mapJson.isBlank()) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode map = mapper.readTree(mapJson);
            String attNumber = textAt(body, map, "attNumber");
            String name = textAt(body, map, "name");
            String timeStr = textAt(body, map, "punchTime");
            if (attNumber == null || timeStr == null) return null;
            java.time.LocalDateTime pt;
            try {
                pt = java.time.LocalDateTime.parse(timeStr.trim(),
                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            } catch (Exception e) {
                pt = java.time.LocalDateTime.parse(timeStr.trim()); // ISO
            }
            com.att.dto.WebhookDTO dto = new com.att.dto.WebhookDTO();
            dto.setAttNumber(attNumber);
            dto.setName(name == null || name.isBlank() ? attNumber : name);
            dto.setPunchTime(pt);
            String dept = textAt(body, map, "department");
            dto.setDepartment(dept == null ? "" : dept);
            String machine = textAt(body, map, "machineNo");
            dto.setMachineNo(machine);
            // D-13：字段映射同样支持 SN（部分推送平台只提供设备序列号）
            dto.setSn(textAt(body, map, "sn"));
            return dto;
        } catch (Exception e) {
            log.warn("webhook 字段映射解析失败: {}", e.getMessage());
            return null;
        }
    }

    private String textAt(com.fasterxml.jackson.databind.JsonNode body,
                          com.fasterxml.jackson.databind.JsonNode map, String field) {
        com.fasterxml.jackson.databind.JsonNode n = body.at(map.path(field).asText(""));
        return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    /**
     * 手动导入考勤数据（Excel .xls/.xlsx 或 CSV/TXT）。
     * <p>
     * 解析交给 {@link ImportParser}：魔数嗅探真实格式、Excel 流式读取、CSV 编码自适应、
     * 表头语义映射（支持本系统导出文件回导）。此处只负责上传校验、调用与审计。
     */
    /**
     * 导入前预检：只解析不入库，返回格式、总行数、前 20 行样例与必填字段缺失统计，
     * 供导入页在真正写入前先确认文件/表头是否识别正确。
     */
    @PostMapping("/importPreview")
    @com.att.common.RequirePerm(com.att.common.Perms.IMPORT_RECORD)
    public Result<?> importPreview(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) return Result.fail(400, "请先选择文件");
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String lower = filename.toLowerCase();
        if (!(lower.endsWith(".xls") || lower.endsWith(".xlsx") || lower.endsWith(".csv") || lower.endsWith(".txt"))) {
            return Result.fail(400, "仅支持 .xls / .xlsx / .csv / .txt 格式");
        }
        try {
            byte[] content = file.getBytes();
            if (content.length == 0) return Result.fail(400, "文件内容为空");
            com.att.service.ImportParser.ParseResult parsed = com.att.service.ImportParser.parse(content, filename);
            if (parsed.rows().isEmpty()) {
                return Result.fail(400, "文件里没有可解析的数据行，请确认首行为表头、表头未被修改、CSV 编码为 UTF-8 或 GBK");
            }
            int missingName = 0, missingAtt = 0, missingPunch = 0;
            List<Map<String, Object>> sample = new ArrayList<>();
            int idx = 0;
            for (com.att.dto.ImportRowDTO r : parsed.rows()) {
                if (isBlank(r.getName())) missingName++;
                if (isBlank(r.getAttNumber())) missingAtt++;
                if (isBlank(r.getPunchTime())) missingPunch++;
                if (idx < 20) {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("rowNo", idx + 1);
                    x.put("department", r.getDepartment());
                    x.put("name", r.getName());
                    x.put("attNumber", r.getAttNumber());
                    x.put("punchTime", r.getPunchTime());
                    x.put("recordStatus", r.getRecordStatus());
                    x.put("machineNo", r.getMachineNo());
                    sample.add(x);
                }
                idx++;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("filename", filename);
            out.put("format", parsed.format());
            out.put("totalRows", parsed.rows().size());
            out.put("sampleRows", sample);
            out.put("missingName", missingName);
            out.put("missingAttNumber", missingAtt);
            out.put("missingPunchTime", missingPunch);
            out.put("parseOk", missingAtt == 0 && missingPunch == 0);
            return Result.ok(out);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (IOException e) {
            return Result.fail(400, "文件读取失败: " + e.getMessage());
        } catch (RuntimeException e) {
            return Result.fail(400, "文件解析失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    @PostMapping("/import")
    @com.att.common.RequirePerm(com.att.common.Perms.IMPORT_RECORD)
    public Result<ImportResultDTO> importExcel(@RequestParam("file") MultipartFile file,
                                               jakarta.servlet.http.HttpServletRequest request) {
        if (file == null || file.isEmpty()) return Result.fail(400, "请先选择文件");

        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String lower = filename.toLowerCase();
        boolean extOk = lower.endsWith(".xls") || lower.endsWith(".xlsx")
                     || lower.endsWith(".csv") || lower.endsWith(".txt");
        if (!extOk) return Result.fail(400, "仅支持 .xls / .xlsx / .csv / .txt 格式");

        try {
            byte[] content = file.getBytes();
            if (content.length == 0) return Result.fail(400, "文件内容为空");

            ImportParser.ParseResult parsed = ImportParser.parse(content, filename);
            if (parsed.rows().isEmpty()) {
                return Result.fail(400, "文件里没有可解析的数据行。请确认："
                    + "1) 首行为表头（姓名/考勤号码/日期时间 等）；"
                    + "2) 表头文字未被修改；3) CSV 编码为 UTF-8 或 GBK");
            }

            String importUser = (String) request.getAttribute("username");
            ImportResultDTO result = recordService.manualImport(parsed.rows(), importUser);
            opLog.log(request, "RECORD_IMPORT", "文件:" + filename,
                "格式:" + parsed.format() + " 总行数:" + result.getTotalRows()
                    + " 导入:" + result.getImportedRows() + " 跳过:" + result.getSkippedRows()
                    + (result.getRevivedPersons() > 0 ? " 恢复人员:" + result.getRevivedPersons() : ""));
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            // 行数超限等业务约束
            return Result.fail(400, e.getMessage());
        } catch (IOException e) {
            log.warn("导入文件读取失败: {}", e.getMessage());
            return Result.fail(400, "文件读取失败: " + e.getMessage());
        } catch (RuntimeException e) {
            log.error("导入解析异常", e);
            return Result.fail(400, "文件解析失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /**
     * 最近的手动导入批次（导入页「可撤销批次」列表）。
     */
    @GetMapping("/importBatches")
    @com.att.common.RequirePerm(com.att.common.Perms.IMPORT_RECORD)
    public Result<List<Map<String, Object>>> importBatches(@RequestParam(defaultValue = "20") int limit,
                                                           jakarta.servlet.http.HttpServletRequest request) {
        // 除超级管理员外只能看自己上传的批次；过滤条件来自登录态，不接受前端传入
        String user = com.att.common.Roles.isSuperAdmin(request)
            ? null : (String) request.getAttribute("username");
        return Result.ok(recordService.listImportBatches(limit, user));
    }

    /**
     * 撤销一整批手动导入（误导入救援）。
     * <p>
     * 与导入同权：能导入就能撤销自己导入的那批，不必找超管。审计记录批次号、删除条数、
     * 清理的日汇总标记数、保留的手工修正数与撤销原因——撤销本身也是「改数据」，必须可追溯。
     */
    @PostMapping("/rollbackBatch")
    @com.att.common.RequirePerm(com.att.common.Perms.IMPORT_RECORD)
    public Result<Map<String, Object>> rollbackBatch(@RequestBody(required = false) Map<String, String> body,
                                                    jakarta.servlet.http.HttpServletRequest request) {
        if (body == null) return Result.fail(400, "缺少批次号");
        String batch = body.get("batchNo");
        String remark = body.get("remark");
        try {
            String restrict = com.att.common.Roles.isSuperAdmin(request)
                ? null : (String) request.getAttribute("username");
            Map<String, Object> r = recordService.rollbackImportBatch(batch, remark, restrict);
            opLog.log(request, "RECORD_IMPORT_ROLLBACK", "批次:" + r.get("batchNo"),
                "删除记录:" + r.get("deletedRecords") + " 涉及人员:" + r.get("persons")
                    + " 清理日汇总标记:" + r.get("clearedDailyMarkers")
                    + " 保留人工修正:" + r.get("remainingFixes")
                    + (remark == null || remark.isBlank() ? "" : " 原因:" + remark));
            return Result.ok(r);
        } catch (SecurityException e) {
            return Result.fail(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 导入归属纠正（I5）：把本批次某占位考勤号的记录改归属到点选的目标人员。
     * 与导入同权（import.record），非超管只能处理自己上传的批次；只移动本批次记录。
     */
    @PostMapping("/reassignImport")
    @com.att.common.RequirePerm(com.att.common.Perms.IMPORT_RECORD)
    public Result<Map<String, Object>> reassignImport(@RequestBody(required = false) Map<String, String> body,
                                                      jakarta.servlet.http.HttpServletRequest request) {
        if (body == null) return Result.fail(400, "缺少参数");
        String batch = body.get("batchNo");
        String fromAtt = body.get("fromAttNumber");
        String toAtt = body.get("toAttNumber");
        String user = (String) request.getAttribute("username");
        boolean superAdmin = com.att.common.Roles.isSuperAdmin(request);
        try {
            Map<String, Object> r = recordService.reassignImportedRecords(batch, fromAtt, toAtt, user, superAdmin);
            opLog.log(request, "RECORD_IMPORT_REASSIGN", "批次:" + r.get("batchNo"),
                "考勤号 " + r.get("fromAttNumber") + " → " + r.get("toAttNumber")
                    + "(" + r.get("toPersonName") + ") 移动:" + r.get("movedRecords")
                    + " 合并重复:" + r.get("mergedDuplicates")
                    + (Boolean.TRUE.equals(r.get("personDeleted")) ? " 清理占位人员" : ""));
            return Result.ok(r);
        } catch (SecurityException e) {
            return Result.fail(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 考勤记录页常驻的「数据同步时间说明」。
     * <p>按当前生效的同步配置动态生成，只返回面向普通用户的文案与最近成功同步时间，
     * 不暴露外部接口地址、账号或密钥；避免用户刚打卡即看到「未打卡」而误判。
     */
    @GetMapping("/syncNotice")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_VIEW)
    public Result<Map<String, Object>> syncNotice() {
        return Result.ok(com.att.util.SyncNoticeBuilder.build(configService.snapshot()));
    }

    @GetMapping("/page")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_VIEW)
    public Result<Page<Map<String, Object>>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String attNumber,
            @RequestParam(required = false) String personName,
            @RequestParam(required = false) String department,
            @RequestParam(required = false) String punchType,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(defaultValue = "false") boolean groupByDay,
            @RequestParam(defaultValue = "false") boolean showDeparted,
            @RequestParam(defaultValue = "false") boolean showExempt,
            jakarta.servlet.http.HttpServletRequest request) {
        String role = (String) request.getAttribute("role");
        if (groupByDay) {
            return Result.ok(recordService.pageWithStatusByDay(
                page, size, attNumber, personName, department, punchType, startDate, endDate, role,
                showDeparted, showExempt));
        }
        return Result.ok(recordService.pageWithStatus(
            page, size, attNumber, personName, department, punchType, startDate, endDate, role, showDeparted));
    }

    /**
     * 删除单条考勤记录（需 record.delete，默认仅超管模板持有）
     */
    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_DELETE)
    public Result<?> delete(@PathVariable Long id, jakarta.servlet.http.HttpServletRequest request) {
        AttRecord rec = recordService.getById(id);
        String user = (String) request.getAttribute("username");
        int n = recordService.deleteById(id, user, "单条删除");
        if (n > 0) {
            opLog.log(request, "RECORD_DELETE",
                (rec != null ? rec.getPersonName() + "(" + rec.getAttNumber() + ") " + rec.getPunchTime() : "记录#" + id),
                "已移入回收站，30天内可恢复");
        }
        return n > 0 ? Result.ok("删除成功，已移入回收站（30 天内可恢复）") : Result.fail("记录不存在或已删除");
    }

    /**
     * 直接修改单条打卡时间（超管专属）。
     * <p>
     * 与「异常修正」不同：不改 att_status_fix，而是改写原始 punch_time，因此考勤记录页与日汇总
     * 都看不出修改痕迹（只显示新时间）；操作审计仍留一条 RECORD_TIME_EDIT（仅 oplog.view 可见），
     * 满足等保三级对重要数据变更的可追溯要求。
     * 入参 punchTime 支持 "yyyy-MM-dd HH:mm:ss" 与 ISO "yyyy-MM-dd'T'HH:mm:ss"。
     */
    @PutMapping("/{id}/time")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_TIME_EDIT)
    public Result<?> updateTime(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                jakarta.servlet.http.HttpServletRequest request) {
        // 访问控制：@RequirePerm(RECORD_TIME_EDIT)，默认仅超管模板持有
        Object raw = body.get("punchTime");
        if (raw == null || String.valueOf(raw).isBlank()) return Result.fail(400, "新打卡时间不能为空");
        java.time.LocalDateTime newTime;
        try {
            String v = String.valueOf(raw).trim();
            try {
                newTime = java.time.LocalDateTime.parse(v,
                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            } catch (Exception e) {
                newTime = java.time.LocalDateTime.parse(v.replace(' ', 'T')); // ISO
            }
        } catch (Exception e) {
            return Result.fail(400, "时间格式应为 yyyy-MM-dd HH:mm:ss");
        }
        String reason = body.get("reason") == null ? null : String.valueOf(body.get("reason")).trim();
        try {
            Map<String, Object> r = recordService.updatePunchTime(id, newTime, reason,
                (String) request.getAttribute("username"));
            if (Boolean.TRUE.equals(r.get("changed"))) {
                opLog.log(request, "RECORD_TIME_EDIT",
                    r.get("personName") + "(" + r.get("attNumber") + ") " + r.get("oldTime") + " → " + r.get("punchTime"),
                    reason == null || reason.isBlank() ? "未填写原因" : reason);
            }
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return Result.fail(400, "该人员在此时间已有另一条打卡记录，请先处理重复记录");
        }
    }

    /**
     * 补卡（仅超管）：为缺卡人员新增一条打卡记录（外出未刷卡 / 设备漏采 / 忘带卡）。
     * 入参 attNumber、punchTime（"yyyy-MM-dd HH:mm:ss" 或 ISO）、reason（必填，留痕）。
     * 与「改时间」互补：改时间要求原记录存在，补卡用于原记录根本不存在的场景。
     */
    @PostMapping("/supplement")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_TIME_EDIT)
    public Result<?> supplement(@RequestBody Map<String, Object> body,
                                jakarta.servlet.http.HttpServletRequest request) {
        // 访问控制：@RequirePerm(RECORD_TIME_EDIT)
        String attNumber = body.get("attNumber") == null ? null : String.valueOf(body.get("attNumber")).trim();
        Object rawTime = body.get("punchTime");
        if (rawTime == null || String.valueOf(rawTime).isBlank()) return Result.fail(400, "打卡时间不能为空");
        java.time.LocalDateTime punchTime;
        try {
            String v = String.valueOf(rawTime).trim();
            try {
                punchTime = java.time.LocalDateTime.parse(v,
                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            } catch (Exception e) {
                punchTime = java.time.LocalDateTime.parse(v.replace(' ', 'T'));
            }
        } catch (Exception e) {
            return Result.fail(400, "时间格式应为 yyyy-MM-dd HH:mm:ss");
        }
        String reason = body.get("reason") == null ? null : String.valueOf(body.get("reason")).trim();
        if (reason == null || reason.isBlank()) return Result.fail(400, "补卡原因必填，请说明外出/漏刷/设备故障等具体情况");
        try {
            Map<String, Object> r = recordService.supplement(attNumber, punchTime, reason,
                (String) request.getAttribute("username"));
            opLog.log(request, "RECORD_SUPPLEMENT",
                r.get("personName") + "(" + r.get("attNumber") + ") " + r.get("punchTime"),
                "补卡判定为 " + r.get("punchType") + "，原因：" + reason);
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return Result.fail(400, "该人员在此时间已有打卡记录，请直接用「改时间」");
        }
    }

    /**
     * 按当前规则重算指定日期范围的打卡类型（需 record.time.edit）
     * 用于规则修订后修复历史记录的 punch_type 与实时判定的分叉。
     */
    @PostMapping("/recalcType")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_TIME_EDIT)
    public Result<?> recalcType(@RequestBody Map<String, Object> body,
                                jakarta.servlet.http.HttpServletRequest request) {
        // 访问控制：@RequirePerm(RECORD_TIME_EDIT)
        String startStr = body.get("startDate") == null ? null : String.valueOf(body.get("startDate")).trim();
        String endStr = body.get("endDate") == null ? null : String.valueOf(body.get("endDate")).trim();
        if (startStr == null || startStr.isBlank() || endStr == null || endStr.isBlank()) {
            return Result.fail(400, "startDate / endDate 不能为空");
        }
        java.time.LocalDate start, end;
        try {
            start = java.time.LocalDate.parse(startStr);
            end = java.time.LocalDate.parse(endStr);
        } catch (Exception e) {
            return Result.fail(400, "日期格式应为 yyyy-MM-dd");
        }
        try {
            Map<String, Object> r = recordService.recalcPunchType(start, end,
                (String) request.getAttribute("username"));
            opLog.log(request, "RECORD_TYPE_RECALC",
                startStr + " ~ " + endStr,
                "扫描 " + r.get("scanned") + " 条，变更 " + r.get("changed") + " 条，其中置空 " + r.get("cleared") + " 条");
            return Result.ok(r);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /**
     * 批量删除考勤记录（需 record.delete）
     */
    @DeleteMapping("/batch")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_DELETE)
    public Result<?> deleteBatch(@RequestBody Map<String, List<Long>> body, jakarta.servlet.http.HttpServletRequest request) {
        // 访问控制：@RequirePerm(RECORD_DELETE)
        List<Long> ids = body == null ? null : body.get("ids");
        if (ids == null || ids.isEmpty()) return Result.fail(400, "请勾选要删除的记录");
        if (ids.size() > 5000) return Result.fail(400, "单次最多删除 5000 条，请分批处理");
        // 防御：id 必须为正整数
        boolean bad = ids.stream().anyMatch(x -> x == null || x <= 0);
        if (bad) return Result.fail(400, "参数不合法");
        String user = (String) request.getAttribute("username");
        int n = recordService.deleteByIds(ids, user, "批量勾选删除");
        opLog.log(request, "RECORD_DELETE_BATCH", "批量删除",
            "请求 " + ids.size() + " 条，实际删除 " + n + " 条，已移入回收站（30 天内可恢复）");
        return Result.ok("已删除 " + n + " 条，已移入回收站（30 天内可恢复）");
    }

    /** 按当前筛选条件统计记录数——删除前先让用户看到影响范围，故与删除同权（record.delete） */
    @GetMapping("/count")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_DELETE)
    public Result<Long> countByFilter(@RequestParam(required = false) String attNumber,
                                      @RequestParam(required = false) String personName,
                                      @RequestParam(required = false) String department,
                                      @RequestParam(required = false) String punchType,
                                      @RequestParam(required = false) String startDate,
                                      @RequestParam(required = false) String endDate,
                                      jakarta.servlet.http.HttpServletRequest request) {
        return Result.ok(recordService.countByFilter(attNumber, personName, department, punchType, startDate, endDate));
    }

    /**
     * 按当前筛选条件删除全部（需 record.delete）。
     * 必须显式 confirmAll=true 且至少带一个筛选条件，防止误操作清空整张表。
     */
    @DeleteMapping("/byFilter")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_DELETE)
    public Result<?> deleteByFilter(@RequestParam(required = false) String attNumber,
                                    @RequestParam(required = false) String personName,
                                    @RequestParam(required = false) String department,
                                    @RequestParam(required = false) String punchType,
                                    @RequestParam(required = false) String startDate,
                                    @RequestParam(required = false) String endDate,
                                    @RequestParam(defaultValue = "false") boolean confirmAll,
                                    jakarta.servlet.http.HttpServletRequest request) {
        // 访问控制：@RequirePerm(RECORD_DELETE)
        if (!confirmAll) return Result.fail(400, "请确认删除范围");
        boolean blank = java.util.stream.Stream.of(attNumber, personName, department, punchType, startDate, endDate)
            .allMatch(s -> s == null || s.isBlank());
        if (blank) return Result.fail(400, "请先设置筛选条件，禁止无条件清空全部记录");

        String desc = "条件删除 姓名=" + personName + " 考勤号=" + attNumber + " 部门=" + department
            + " 动作=" + punchType + " 日期=" + startDate + "~" + endDate;
        String user = (String) request.getAttribute("username");
        int n = recordService.deleteByFilter(attNumber, personName, department, punchType, startDate, endDate,
            user, "按条件批量删除");
        opLog.log(request, "RECORD_DELETE_FILTER", desc, "实际删除 " + n + " 条，已移入回收站（30 天内可恢复）");
        return Result.ok("已删除 " + n + " 条，已移入回收站（30 天内可恢复）");
    }

    /** 按筛选条件删除前的影响范围预览：按来源/涉及人数/日期范围/样例，供危险操作确认 */
    @GetMapping("/deletePreview")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_DELETE)
    public Result<?> deletePreview(@RequestParam(required = false) String attNumber,
                                   @RequestParam(required = false) String personName,
                                   @RequestParam(required = false) String department,
                                   @RequestParam(required = false) String punchType,
                                   @RequestParam(required = false) String startDate,
                                   @RequestParam(required = false) String endDate) {
        return Result.ok(recordService.deletePreview(attNumber, personName, department, punchType, startDate, endDate));
    }

    /** 回收站列表（考勤记录删除后 30 天内可恢复；恢复权限与删除分离） */
    @GetMapping("/recycle")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_RESTORE)
    public Result<?> recycle(@RequestParam(required = false, defaultValue = "") String keyword,
                             @RequestParam(required = false, defaultValue = "1") int page,
                             @RequestParam(required = false, defaultValue = "50") int size) {
        return Result.ok(recordService.listRecycle(keyword, page, size));
    }

    /** 从回收站恢复记录（需独立 record.restore 权限，默认仅超管） */
    @PostMapping("/recycle/restore")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_RESTORE)
    public Result<?> restoreRecycle(@RequestBody Map<String, Object> body, jakarta.servlet.http.HttpServletRequest request) {
        List<Long> ids = new ArrayList<>();
        Object raw = body == null ? null : body.get("ids");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                try {
                    if (o != null) ids.add(Long.valueOf(String.valueOf(o)));
                } catch (NumberFormatException ignore) { /* 跳过非法 id */ }
            }
        }
        if (ids.isEmpty()) return Result.fail(400, "请选择要恢复的记录");
        Map<String, Object> r = recordService.restoreRecycle(ids);
        opLog.log(request, "RECORD_RESTORE", "回收站恢复",
            "请求 " + ids.size() + " 条，恢复 " + r.get("restored") + " 条，跳过 " + r.get("skipped") + " 条");
        return Result.ok(r);
    }

    /** 操作审计动作码：按需查看单条记录的精确打卡时刻（每次查看留痕，可追溯到人） */
    public static final String ACTION_TIME_VIEW = "RECORD_TIME_VIEW";

    /**
     * 精确打卡时刻「单点按需查看」——非超管查看打卡时刻的唯一入口。
     * <p>
     * 批量接口（记录列表 / 按天视图 / 日汇总 / 导出）对非超管恒定为 null，本接口是唯一的口子：
     * <ol>
     *   <li>开关 {@code record.punch.time.visible} 关闭时，考勤管理员也被拒绝（403）；</li>
     *   <li>只有 ADMIN 与 MANAGER 可用；VIEWER、EMPLOYEE 一律 403（与开关无关）；</li>
     *   <li>只回该条记录的时刻与最小定位字段，不带原状态/设备号/来源/比对方式等内部字段；</li>
     *   <li>每次成功查看写操作审计（RECORD_TIME_VIEW），detail 只记考勤号/日期/记录 id，
     *       不把时刻本身写进审计（审计可见面比记录页更大，写进去等于绕开开关）。</li>
     * </ol>
     * 记录不存在（已被删除/在回收站）返回 404，避免用不存在的 id 探测。
     */
    @GetMapping("/punchTime")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_VIEW)
    public Result<Map<String, Object>> punchTime(@RequestParam Long id,
                                                 jakarta.servlet.http.HttpServletRequest request) {
        if (id == null || id <= 0) return Result.fail(400, "缺少记录标识");
        // 角色以拦截器写入 request 的数据库快照为准（非 Token 内的旧角色）
        Object roleAttr = request == null ? null : request.getAttribute("role");
        String role = roleAttr == null ? null : String.valueOf(roleAttr);
        boolean superAdmin = com.att.common.Roles.isSuperAdmin(role);
        if (!superAdmin) {
            if (!com.att.common.Roles.MANAGER.equals(role)) {
                // VIEWER / EMPLOYEE：恒定拒绝，开关开了也不放行
                return Result.fail(403, "无权查看打卡时刻");
            }
            if (configService == null || !configService.punchTimeVisible()) {
                return Result.fail(403, "打卡时刻查看功能未开启，请联系系统管理员");
            }
        }
        AttRecord rec = recordService.getById(id);
        if (rec == null || rec.getPunchTime() == null) {
            return Result.fail(404, "记录不存在或已删除");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", rec.getId());
        // 只给日期（不含时刻）用于前端核对，与列表页既有的 day 字段口径一致
        data.put("day", rec.getPunchTime().toLocalDate().toString());
        data.put("punchType", rec.getPunchType());
        data.put("punchTime", rec.getPunchTime());
        // 审计留痕：考勤号 + 日期 + 记录 id（不写时刻本身）
        opLog.log(request, ACTION_TIME_VIEW, rec.getAttNumber() == null ? "-" : rec.getAttNumber(),
            "查看打卡时刻 记录ID:" + rec.getId() + " 日期:" + rec.getPunchTime().toLocalDate());
        return Result.ok(data);
    }

    @GetMapping("/byDate")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_VIEW)
    public Result<List<AttRecord>> byDate(@RequestParam String date, jakarta.servlet.http.HttpServletRequest request) {
        List<AttRecord> list = recordService.listByDate(date);
        // 数据来源对所有角色可见（视同出勤需可辨识）；设备原始状态与导入批次属内部技术字段，仅超管可见（数据分级，非功能开关）
        if (!com.att.common.Roles.isSuperAdmin(request)) {
            list.forEach(r -> {
                r.setRawStatus(null);
                r.setImportBatch(null);
                // 精确打卡时刻同样仅超管可见（与列表/按天/日汇总/导出同一口径）：
                // 此接口曾无差别下发 punchTime，非超管 F12 即可拿到，属既有防御缺口，一并封堵。
                r.setPunchTime(null);
            });
        }
        return Result.ok(list);
    }

    @GetMapping("/dates")
    @com.att.common.RequirePerm(com.att.common.Perms.RECORD_VIEW)
    public Result<List<String>> dates() {
        return Result.ok(recordService.listDistinctDates());
    }
}

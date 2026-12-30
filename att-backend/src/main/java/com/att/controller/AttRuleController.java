package com.att.controller;

import com.att.common.Result;
import com.att.dto.RuleSandboxDTO;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.service.AttRuleService;
import com.att.service.OpLogService;
import com.att.service.RuleCoverageService;
import com.att.service.RuleSandboxService;
import com.att.service.RuleSuggestionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rule")
public class AttRuleController {

    private final AttRuleService ruleService;
    private final RuleCoverageService coverageService;
    private final RuleSandboxService sandboxService;
    private final RuleSuggestionService suggestionService;
    private final OpLogService opLog;

    public AttRuleController(AttRuleService ruleService, RuleCoverageService coverageService,
                             RuleSandboxService sandboxService, RuleSuggestionService suggestionService,
                             OpLogService opLog) {
        this.ruleService = ruleService;
        this.coverageService = coverageService;
        this.sandboxService = sandboxService;
        this.suggestionService = suggestionService;
        this.opLog = opLog;
    }

    /** 规则与异常智能建议：只读统计最近 N 天打卡分布，给出可执行的核查建议 */
    @GetMapping("/suggestions")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<?> suggestions(@RequestParam(required = false, defaultValue = "90") int days) {
        return Result.ok(suggestionService.suggestions(days));
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<List<AttRule>> list() {
        return Result.ok(ruleService.listAll());
    }

    @GetMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<AttRule> getById(@PathVariable Long id) {
        return Result.ok(ruleService.getById(id));
    }

    @GetMapping("/{id}/periods")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<List<AttRulePeriod>> getPeriods(@PathVariable Long id) {
        return Result.ok(ruleService.getPeriods(id));
    }

    /** 规则覆盖面：直接范围人数、真正以本规则生效的人数、被更高优先级规则接管的人数 */
    @GetMapping("/{id}/coverage")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<Map<String, Object>> coverage(@PathVariable Long id) {
        return Result.ok(coverageService.coverage(id));
    }

    /** 全局覆盖概览：无人兜底的人员名单（这些人的考勤会全部判缺卡） */
    @GetMapping("/overview")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<Map<String, Object>> overview() {
        return Result.ok(coverageService.overview());
    }

    /** 规则范围选择器：按考勤号回显或按关键字搜索人员（只暴露姓名/考勤号/部门） */
    @GetMapping("/scope/persons")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<List<Map<String, Object>>> scopePersons(
            @RequestParam(required = false) String attNumbers,
            @RequestParam(required = false) String keyword) {
        return Result.ok(coverageService.scopePersons(attNumbers, keyword));
    }

    /** 保存前的影响面预览：近 30 个工作日有多少判定会变化（不落库） */
    @PostMapping("/impact")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<Map<String, Object>> impact(@RequestBody RuleSaveDTO dto) {
        return Result.ok(coverageService.previewImpact(dto.getRule(), dto.getPeriods()));
    }

    /** I6 规则沙盘：载入某人某天的生效规则与真实打卡（只读，用于预填试算表单） */
    @GetMapping("/sandbox/context")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<Map<String, Object>> sandboxContext(@RequestParam String attNumber,
                                                      @RequestParam String date) {
        return Result.ok(sandboxService.context(attNumber, date));
    }

    /** I6 规则沙盘：按假设打卡与候选规则试算，不落库、不写审计 */
    @PostMapping("/sandbox/simulate")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_VIEW)
    public Result<Map<String, Object>> sandboxSimulate(@RequestBody RuleSandboxDTO dto) {
        return Result.ok(sandboxService.simulate(dto));
    }

    /** 启用/停用；停用唯一全局规则会被拒绝（兜底人群将全部缺卡） */
    @PutMapping("/{id}/enabled")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_EDIT)
    public Result<?> setEnabled(@PathVariable Long id, @RequestParam boolean enabled,
                               HttpServletRequest request) {
        boolean ok = ruleService.setEnabled(id, enabled);
        if (ok) opLog.log(request, enabled ? "RULE_ENABLE" : "RULE_DISABLE", "规则#" + id, null);
        return Result.ok(ok);
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_EDIT)
    public Result<?> save(@RequestBody RuleSaveDTO dto, HttpServletRequest request) {
        boolean created = dto.getRule() != null && dto.getRule().getId() == null;
        boolean ok = ruleService.saveRuleWithPeriods(dto.getRule(), dto.getPeriods());
        if (ok && dto.getRule() != null) {
            opLog.log(request, created ? "RULE_CREATE" : "RULE_UPDATE",
                "规则#" + dto.getRule().getId() + " " + dto.getRule().getRuleName(),
                "范围:" + dto.getRule().getScopeType()
                    + (dto.getRule().getScopeValue() != null ? "/" + dto.getRule().getScopeValue() : "")
                    + " 时段数:" + (dto.getPeriods() == null ? 0 : dto.getPeriods().size()));
        }
        return Result.ok(ok);
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.RULE_EDIT)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        boolean ok = ruleService.delete(id);
        if (ok) opLog.log(request, "RULE_DELETE", "规则#" + id, null);
        return Result.ok(ok);
    }

    @lombok.Data
    public static class RuleSaveDTO {
        private AttRule rule;
        private List<AttRulePeriod> periods;
    }
}

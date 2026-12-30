package com.att.controller;

import com.alibaba.excel.EasyExcel;
import com.att.common.Result;
import com.att.common.Roles;
import com.att.entity.AttOpLog;
import com.att.entity.AttUser;
import com.att.mapper.AttOpLogMapper;
import com.att.mapper.AttUserMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 操作审计查询与导出。
 * <p>
 * 两条硬约束：
 * <ul>
 *   <li>非超管看不到超管账号与后台系统任务的操作记录——不暴露「有超管账号」这件事；
 *       按记录时的角色快照过滤，而不是按当前角色，账号被删/改角色后密级不丢。
 *       超管本人查询/导出不受影响；</li>
 *   <li>审计必须可查询、可留存：支持时间区间、操作人、动作类型筛选，并能导出 Excel
 *       （等保三级对审计记录的要求，只靠翻页看是不满足的）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/oplog")
public class AttOpLogController {

    /** 导出上限：超过这个量说明区间选得太大，让管理员收窄而不是把内存打满 */
    private static final int EXPORT_LIMIT = 50_000;

    private final AttOpLogMapper opLogMapper;
    private final AttUserMapper userMapper;

    public AttOpLogController(AttOpLogMapper opLogMapper, AttUserMapper userMapper) {
        this.opLogMapper = opLogMapper;
        this.userMapper = userMapper;
    }

    @GetMapping("/page")
    @com.att.common.RequirePerm(com.att.common.Perms.OPLOG_VIEW)
    public Result<Page<AttOpLog>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String username,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            HttpServletRequest request) {
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 200);
        Page<AttOpLog> result = opLogMapper.selectPage(new Page<>(p, s),
            buildWrapper(keyword, action, username, startDate, endDate, request));
        // 非超管视角统一脱敏：审计详情/对象里不得出现「白名单」字样（白名单功能仅超管可见，
        // 普通账号的审计页如果出现该词会反向暴露功能存在；2026-12-25 用户要求）
        if (!Roles.isSuperAdmin(request)) {
            result.getRecords().forEach(AttOpLogController::maskWhitelist);
        }
        return Result.ok(result);
    }

    /**
     * 导出审计日志（Excel）。筛选条件与列表页完全一致，避免"页面看到的和导出的不是一回事"。
     */
    @GetMapping("/export")
    @com.att.common.RequirePerm(com.att.common.Perms.OPLOG_VIEW)
    public void export(@RequestParam(required = false) String keyword,
                       @RequestParam(required = false) String action,
                       @RequestParam(required = false) String username,
                       @RequestParam(required = false) String startDate,
                       @RequestParam(required = false) String endDate,
                       HttpServletRequest request,
                       HttpServletResponse response) throws IOException {
        LambdaQueryWrapper<AttOpLog> wrapper =
            buildWrapper(keyword, action, username, startDate, endDate, request);
        wrapper.last("LIMIT " + (EXPORT_LIMIT + 1));
        List<AttOpLog> rows = opLogMapper.selectList(wrapper);
        if (rows.size() > EXPORT_LIMIT) {
            throw new IllegalArgumentException("符合条件的记录超过 " + EXPORT_LIMIT
                + " 条，请缩小时间区间后再导出");
        }

        List<List<String>> head = new ArrayList<>();
        for (String h : List.of("时间", "操作人", "角色", "操作类型", "对象", "详情", "IP")) {
            head.add(List.of(h));
        }
        List<List<Object>> lines = new ArrayList<>(rows.size());
        boolean superAdmin = Roles.isSuperAdmin(request);
        for (AttOpLog l : rows) {
            if (!superAdmin) maskWhitelist(l);
            lines.add(java.util.Arrays.asList(
                l.getCreateTime() == null ? "" : l.getCreateTime().toString().replace('T', ' '),
                l.getUsername() == null ? "" : l.getUsername(),
                roleText(l.getOperatorRole()),
                l.getAction() == null ? "" : l.getAction(),
                l.getTarget() == null ? "" : l.getTarget(),
                l.getDetail() == null ? "" : l.getDetail(),
                l.getIp() == null ? "" : l.getIp()
            ));
        }

        String name = "操作审计_" + LocalDate.now() + ".xlsx";
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename="
            + URLEncoder.encode(name, StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 EasyExcel.write(response.getOutputStream()).head(head).build()) {
            writer.write(lines, EasyExcel.writerSheet(0, "操作审计").build());
        }
    }

    /**
     * 统一构造查询条件（列表与导出共用）。
     */
    private LambdaQueryWrapper<AttOpLog> buildWrapper(String keyword, String action, String username,
                                                      String startDate, String endDate,
                                                      HttpServletRequest request) {
        LambdaQueryWrapper<AttOpLog> wrapper = new LambdaQueryWrapper<>();
        // 默认按 id 倒序：审计页第一页必须是"最近发生的事"。
        // 之前没有显式排序，SQLite 按 rowid 升序返回，第一页是最老的记录，
        // 查"刚刚谁改了什么"要一路翻到最后一页（审计日志上万条后基本不可用）。
        wrapper.orderByDesc(AttOpLog::getId);
        // 非超管查看/导出审计时隐藏两类记录，避免其他角色知道有超管账号：
        //   1) 超管账号的操作（operatorRole 快照=ADMIN，或历史登录失败 operatorRole 为空但用户名属于超管账号）；
        //   2) 后台系统任务（operatorRole=SYSTEM，用户名 system），其内容常涉及同步/系统设置等超管功能。
        // 普通账号自己的登录失败（operatorRole 为空、用户名非超管）保留——排查是否被爆破仍需这条线索。
        if (!Roles.isSuperAdmin(request)) {
            List<String> hiddenUsers = new ArrayList<>(List.of("admin", "system"));
            List<AttUser> admins = userMapper.selectList(
                new LambdaQueryWrapper<AttUser>().eq(AttUser::getRole, Roles.SUPER_ADMIN));
            for (AttUser u : admins) {
                if (u.getUsername() != null && !u.getUsername().isBlank()) hiddenUsers.add(u.getUsername());
            }
            wrapper.and(w -> w
                .isNull(AttOpLog::getOperatorRole).notIn(AttOpLog::getUsername, hiddenUsers)
                .or()
                .notIn(AttOpLog::getOperatorRole, List.of(Roles.SUPER_ADMIN, "SYSTEM")));
        }
        if (keyword != null && !keyword.isBlank()) {
            wrapper.and(w -> w.like(AttOpLog::getUsername, keyword)
                .or().like(AttOpLog::getTarget, keyword)
                .or().like(AttOpLog::getDetail, keyword));
        }
        if (action != null && !action.isBlank()) {
            wrapper.eq(AttOpLog::getAction, action);
        }
        if (username != null && !username.isBlank()) {
            wrapper.eq(AttOpLog::getUsername, username.trim());
        }
        // 日期区间按"整天"解释：审计日志带时分秒，只按日期比较会把当天的记录全漏掉
        if (startDate != null && !startDate.isBlank()) {
            wrapper.ge(AttOpLog::getCreateTime, LocalDate.parse(startDate).atStartOfDay());
        }
        if (endDate != null && !endDate.isBlank()) {
            wrapper.le(AttOpLog::getCreateTime, LocalDate.parse(endDate).atTime(23, 59, 59));
        }
        return wrapper;
    }

    private static String roleText(String role) {
        if (role == null) return "";
        return switch (role) {
            case "ADMIN" -> "超级管理员";
            case "MANAGER" -> "考勤管理员";
            case "VIEWER" -> "查看员";
            case "EMPLOYEE" -> "员工";
            default -> role;
        };
    }

    /** 非超管视角脱敏：审计文本中的「白名单」统一改写为「关联配置」（仅改返回内容，不落库改写） */
    private static void maskWhitelist(AttOpLog l) {
        if (l == null) return;
        if (l.getTarget() != null && l.getTarget().contains("白名单")) {
            l.setTarget(l.getTarget().replace("白名单", "关联配置"));
        }
        if (l.getDetail() != null && l.getDetail().contains("白名单")) {
            l.setDetail(l.getDetail().replace("白名单", "关联配置"));
        }
    }
}

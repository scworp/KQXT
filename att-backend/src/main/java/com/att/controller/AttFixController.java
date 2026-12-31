package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttPerson;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttStatusFix;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.service.AttStatusService;
import com.att.service.LeaveWriteOffMatcher;
import com.att.service.OutingStatsService;
import com.att.util.LeaveTableParser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 考勤状态修正（需 exception.fix 权限，默认仅超管模板持有）：把异常状态修正为正常，可撤销
 * 修正粒度为「时段 × 方向」（periodNo + kind），兼容旧的 morning/afternoon 全时段修正
 * <p>
 * 修正必须填写原因（remark）与类型（fixType：外出/开会/请假/出差/其他），
 * 支持上传外出/请假统计表批量解析 → 预览 → 管理员确认后批量生效（/parse + /batch），
 * 精确到「开始时间/结束时间」时间点，按正常上下班时间逐点核销（mode=SMART）。
 * <p>
 * 访问控制统一由各端点上的 {@code @RequirePerm(Perms.EXCEPTION_FIX)} 判定，
 * 不再叠加角色硬编码——超管固定拥有全部权限点，故仍是超管天然可用。
 */
@RestController
@RequestMapping("/api/fix")
public class AttFixController {

    /** 修正类型白名单（存中文，前端展示与导出可直接使用） */
    private static final Set<String> FIX_TYPES = Set.of("外出", "开会", "请假", "出差", "其他");

    private final AttStatusFixMapper fixMapper;
    private final AttStatusService statusService;
    private final com.att.service.OpLogService opLog;
    private final AttPersonMapper personMapper;
    private final com.att.mapper.AttRecordMapper recordMapper;
    private final com.att.service.AttRuleEngine ruleEngine;
    private final com.att.mapper.AttHolidayMapper holidayMapper;
    private final com.att.service.AttRecordService recordService;
    private final com.att.service.WhitelistCardRestoreService whitelistCardRestoreService;
    private final com.att.mapper.AttUserMapper userMapper;
    private final com.att.service.FixMarkVisibilityService fixVisibility;
    private final OutingStatsService outingStatsService;

    public AttFixController(AttStatusFixMapper fixMapper, AttStatusService statusService,
                            com.att.service.OpLogService opLog, AttPersonMapper personMapper,
                            com.att.mapper.AttRecordMapper recordMapper,
                            com.att.service.AttRuleEngine ruleEngine,
                            com.att.mapper.AttHolidayMapper holidayMapper,
                            com.att.service.AttRecordService recordService,
                            com.att.service.WhitelistCardRestoreService whitelistCardRestoreService,
                            com.att.mapper.AttUserMapper userMapper,
                            com.att.service.FixMarkVisibilityService fixVisibility,
                            OutingStatsService outingStatsService) {
        this.fixMapper = fixMapper;
        this.statusService = statusService;
        this.opLog = opLog;
        this.personMapper = personMapper;
        this.recordMapper = recordMapper;
        this.ruleEngine = ruleEngine;
        this.holidayMapper = holidayMapper;
        this.recordService = recordService;
        this.whitelistCardRestoreService = whitelistCardRestoreService;
        this.userMapper = userMapper;
        this.fixVisibility = fixVisibility;
        this.outingStatsService = outingStatsService;
    }

    /**
     * 单条修正：将某人某天的某个统计点（时段×签到/签退）标记为正常
     * 参数：attNumber、date、periodNo、kind(IN/OUT)、fixType(类型)、remark(原因，必填)；
     * 旧调用可传 period=morning/afternoon（等价该时段全部方向）
     */
    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> fix(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        // 访问控制统一由 @RequirePerm(EXCEPTION_FIX) 判定（默认仅超管模板持有该权限点）
        String attNumber = str(body.get("attNumber"));
        String date = str(body.get("date"));
        if (attNumber == null || date == null) return Result.fail("参数不完整");

        String remark = str(body.get("remark"));
        if (remark == null || remark.isBlank()) {
            return Result.fail(400, "修正原因必填，请说明外出/请假/补卡等具体情况");
        }
        String fixType = str(body.get("fixType"));
        if (fixType == null || fixType.isBlank()) fixType = "其他";
        if (!FIX_TYPES.contains(fixType)) return Result.fail(400, "修正类型只能是：外出/开会/请假/出差/其他");

        Integer periodNo = null;
        String kind = null;
        if (body.get("periodNo") != null) {
            try { periodNo = Integer.valueOf(str(body.get("periodNo"))); } catch (Exception e) { return Result.fail("periodNo 不合法"); }
        }
        if (body.get("kind") != null) {
            kind = str(body.get("kind")).toUpperCase();
            if (!"IN".equals(kind) && !"OUT".equals(kind) && !"*".equals(kind)) {
                return Result.fail(400, "kind 必须为 IN 或 OUT");
            }
        }
        String period = str(body.get("period")); // 兼容旧调用
        if (periodNo == null) {
            if ("morning".equals(period)) { periodNo = 1; kind = "*"; }
            else if ("afternoon".equals(period)) { periodNo = 2; kind = "*"; }
        }
        if (periodNo == null || periodNo <= 0) return Result.fail(400, "缺少 periodNo");
        if (kind == null) kind = "*";
        // 时段号白名单：必须在当前启用的统计点中
        final int pn = periodNo;
        boolean valid = statusService.pointColumns().stream()
            .anyMatch(m -> ((Integer) m.get("periodNo")) == pn);
        if (!valid) return Result.fail(400, "时段号不在当前规则内: " + periodNo);

        String periodKey = periodNo + "_" + kind;
        // 已存在则幂等返回
        AttStatusFix existing = fixMapper.selectOne(new LambdaQueryWrapper<AttStatusFix>()
            .eq(AttStatusFix::getAttNumber, attNumber)
            .eq(AttStatusFix::getDate, date)
            .eq(AttStatusFix::getPeriod, periodKey));
        if (existing != null) return Result.ok("已修正过");

        AttStatusFix fix = new AttStatusFix();
        fix.setAttNumber(attNumber);
        fix.setDate(date);
        fix.setPeriod(periodKey);
        fix.setPeriodNo(periodNo);
        fix.setKind(kind);
        fix.setFixType(fixType);
        fix.setFixUser((String) request.getAttribute("username"));
        fix.setRemark(remark);
        fix.setOrigin(AttStatusFix.ORIGIN_RECORD_FIX);
        try {
            fixMapper.insert(fix);
        } catch (DuplicateKeyException e) {
            return Result.ok("已修正过");
        }
        opLog.log(request, "STATUS_FIX", attNumber + " " + date + " " + periodKey, fixType + "：" + remark);
        return Result.ok("修正成功");
    }

    /**
     * 批量修正（外出/请假表确认后调用）：
     * <ul>
     *   <li>{@code mode=ONLY_ABNORMAL}（默认）：行格式 attNumber/date/periodNo/kind/fixType/remark，
     *       只把「当天确实异常」的统计点改为正常——正常点/休息日自动跳过；</li>
     *   <li>{@code mode=FORCE}（以请假/外出为准）：不管该点有无打卡、判定正常与否，一律修正——
     *       仅休息日(REST)跳过（修正无意义）；</li>
     *   <li>{@code mode=SMART}（推荐，分类精确核销）：行格式 attNumber/date/endDate(可选)/startTime/endTime/
     *       slot(可选)/fixType/remark，按 {@link LeaveWriteOffMatcher} 分两套口径：
     *       请假按上午/下午/全天整段免责、不追究迟到；外出/出差/开会等按起止时刻逐点求交，
     *       返回时刻仍在正常上下班时间内的不核销（应正常打卡）。两者均不核销已有正常打卡的点。</li>
     * </ul>
     * 已修正过的行幂等跳过。返回 {created, skipped, skippedNormal, skippedShouldPunch, errors, message}
     */
    @PostMapping("/batch")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> batch(@RequestBody List<Map<String, Object>> rows,
                           @RequestParam(defaultValue = "ONLY_ABNORMAL") String mode,
                           HttpServletRequest request) {
        // 访问控制：@RequirePerm(EXCEPTION_FIX)
        if (rows == null || rows.isEmpty()) return Result.fail(400, "没有待提交的修正行");
        if (rows.size() > 5000) return Result.fail(400, "单次最多 5000 行，请分批提交");
        String modeNorm = mode == null ? "ONLY_ABNORMAL" : mode.toUpperCase();
        if (!"ONLY_ABNORMAL".equals(modeNorm) && !"FORCE".equals(modeNorm) && !"SMART".equals(modeNorm)) {
            return Result.fail(400, "mode 只能是 ONLY_ABNORMAL / FORCE / SMART");
        }

        String user = (String) request.getAttribute("username");
        int created = 0, skipped = 0, skippedNormal = 0, skippedShouldPunch = 0;
        List<String> errors = new ArrayList<>();
        // SMART 两阶段：先只读计算计划，全部算完再统一写入（计算中途失败不留半截核销）
        List<PlanRow> plans = new ArrayList<>();

        // 按人天缓存实时判定结果，避免逐行重复计算
        Map<String, Map<String, Object>> pdCache = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            // SMART：按外出/请假的起止时刻与该人当日生效规则逐点求交，只核销确实缺卡/迟到的点
            if ("SMART".equals(modeNorm)) {
                String sAttNumber = str(row.get("attNumber"));
                String sDate = str(row.get("date"));
                String sFixType = str(row.get("fixType"));
                String sRemark = str(row.get("remark"));
                if (sAttNumber == null || sDate == null || sRemark == null || sRemark.isBlank()) {
                    errors.add("第 " + (i + 1) + " 行参数不完整，已跳过");
                    continue;
                }
                if (sFixType == null || sFixType.isBlank()) sFixType = "其他";
                if (!FIX_TYPES.contains(sFixType)) sFixType = "其他";
                LocalDate d1, d2;
                try {
                    d1 = LocalDate.parse(sDate);
                    String endDt = str(row.get("endDate"));
                    d2 = endDt == null || endDt.isBlank() ? d1 : LocalDate.parse(endDt);
                } catch (Exception e) {
                    errors.add("第 " + (i + 1) + " 行日期格式不合法，已跳过");
                    continue;
                }
                if (d2.isBefore(d1)) {
                    errors.add("第 " + (i + 1) + " 行结束日期早于开始日期，已跳过");
                    continue;
                }
                if (d1.plusDays(366).isBefore(d2)) {
                    errors.add("第 " + (i + 1) + " 行跨度超过 366 天，已跳过");
                    continue;
                }
                boolean isLeave = "请假".equals(sFixType);
                String sSlot = normalizeSlot(str(row.get("slot")));
                LocalTime st = parseTime(str(row.get("startTime")));
                LocalTime et = parseTime(str(row.get("endTime")));
                if (st == null) st = LeaveWriteOffMatcher.defaultStart(sSlot);
                if (et == null) et = LeaveWriteOffMatcher.defaultEnd(sSlot);
                if (d1.equals(d2) && !et.isAfter(st)) {
                    errors.add("第 " + (i + 1) + " 行结束时间不晚于开始时间，已跳过");
                    continue;
                }
                String spanText = String.format("%02d:%02d-%02d:%02d",
                    st.getHour(), st.getMinute(), et.getHour(), et.getMinute());
                for (LocalDate day = d1; !day.isAfter(d2); day = day.plusDays(1)) {
                    final LocalDate curDay = day;
                    if (ruleEngine.isHoliday(curDay, holidayMapper)) { skippedNormal++; continue; }
                    Map<String, Object> pd = pdCache.computeIfAbsent(sAttNumber + "|" + curDay,
                        k -> computePersonDay(sAttNumber, curDay.toString()));
                    if (pd == null) {
                        errors.add("第 " + (i + 1) + " 行（" + sAttNumber + " " + day + "）人员不存在，已跳过");
                        break;
                    }
                    List<AttRulePeriod> periods = resolvePersonPeriods(sAttNumber, day);
                    LeaveWriteOffMatcher.Span span = LeaveWriteOffMatcher.daySpan(day, d1, d2, st, et);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> points = (List<Map<String, Object>>) pd.get("points");
                    Set<LeaveWriteOffMatcher.PointKey> targets;
                    String fullRemark;
                    if (isLeave) {
                        // 请假：按半天/全天整段免责、不追究迟到；时段未填时按起止时刻推断
                        String slotRaw = str(row.get("slotInput"));
                        if (slotRaw == null || slotRaw.isBlank()) slotRaw = str(row.get("slot"));
                        String slot = (slotRaw == null || slotRaw.isBlank())
                            ? LeaveWriteOffMatcher.inferLeaveSlot(periods, span)
                            : LeaveWriteOffMatcher.normalizeSlot(slotRaw);
                        targets = LeaveWriteOffMatcher.matchLeave(periods, slot, points);
                        // 请假时段之外仍应正常打卡的异常点，计数回报给管理员（同日已修正的点不重复计）
                        Set<String> donePeriods = existingFixPeriods(sAttNumber, day.toString());
                        for (Map<String, Object> pt : points) {
                            if (!LeaveWriteOffMatcher.isAbnormal(pt)) continue;
                            Object pnObj = pt.get("periodNo"), kindObj = pt.get("kind");
                            if (pnObj == null || kindObj == null) continue;
                            int pn;
                            try { pn = Integer.parseInt(String.valueOf(pnObj)); } catch (Exception e) { continue; }
                            LeaveWriteOffMatcher.PointKey pk = new LeaveWriteOffMatcher.PointKey(pn, String.valueOf(kindObj));
                            if (targets.contains(pk)) continue;
                            if (donePeriods.contains(pk.periodNo() + "_" + pk.kind())) continue;
                            skippedShouldPunch++;
                        }
                        fullRemark = "[" + slot + "请假] " + spanText + " " + sRemark;
                    } else {
                        // 外出/出差/开会/其他：精确到时间点，返回仍在上下班范围内应正常打卡
                        targets = LeaveWriteOffMatcher.match(periods, span, points);
                        Set<String> donePeriods = existingFixPeriods(sAttNumber, day.toString());
                        skippedShouldPunch += LeaveWriteOffMatcher.countShouldPunch(periods, span, points,
                            pk -> donePeriods.contains(pk.periodNo() + "_" + pk.kind()));
                        fullRemark = spanText + " " + sRemark;
                    }
                    for (LeaveWriteOffMatcher.PointKey pk : targets) {
                        plans.add(new PlanRow(sAttNumber, day.toString(), pk.periodNo(), pk.kind(),
                            sFixType, fullRemark));
                    }
                }
                continue;
            }
            String attNumber = str(row.get("attNumber"));
            String date = str(row.get("date"));
            String fixType = str(row.get("fixType"));
            String remark = str(row.get("remark"));
            String kind = str(row.get("kind"));
            Integer periodNo;
            try { periodNo = Integer.valueOf(str(row.get("periodNo"))); } catch (Exception e) { periodNo = null; }
            if (attNumber == null || date == null || periodNo == null || periodNo <= 0
                || kind == null || kind.isBlank()
                || remark == null || remark.isBlank()) {
                errors.add("第 " + (i + 1) + " 行参数不完整，已跳过");
                continue;
            }
            kind = kind.toUpperCase();
            if ("*".equals(kind)) {
                errors.add("第 " + (i + 1) + " 行方向不明确（*），批量修正需具体到签到/签退");
                continue;
            }
            if (fixType == null || fixType.isBlank()) fixType = "其他";
            if (!FIX_TYPES.contains(fixType)) fixType = "其他";

            // 实时判定该人当天各统计点状态（缓存）
            String pdKey = attNumber + "|" + date;
            Map<String, Object> pd = pdCache.computeIfAbsent(pdKey, k -> computePersonDay(attNumber, date));
            if (pd == null) {
                errors.add("第 " + (i + 1) + " 行（" + attNumber + " " + date + "）人员不存在，已跳过");
                continue;
            }
            String pointStatus = findPointStatus(pd, periodNo, kind);
            boolean force = "FORCE".equals(modeNorm);
            if (!force && !"LATE".equals(pointStatus) && !"EARLY".equals(pointStatus) && !"MISSING".equals(pointStatus)) {
                skippedNormal++;   // 该点本来就正常（或休息日/待打卡），无需修正
                continue;
            }
            if (force && "REST".equals(pointStatus)) {
                skippedNormal++;   // 以请假/外出为准模式下休息日也无需修正
                continue;
            }

            String periodKey = periodNo + "_" + kind;
            boolean exists = fixMapper.selectOne(new LambdaQueryWrapper<AttStatusFix>()
                .eq(AttStatusFix::getAttNumber, attNumber)
                .eq(AttStatusFix::getDate, date)
                .eq(AttStatusFix::getPeriod, periodKey)) != null;
            if (exists) { skipped++; continue; }
            AttStatusFix fix = new AttStatusFix();
            fix.setAttNumber(attNumber);
            fix.setDate(date);
            fix.setPeriod(periodKey);
            fix.setPeriodNo(periodNo);
            fix.setKind(kind);
            fix.setFixType(fixType);
            fix.setFixUser(user);
            fix.setRemark(remark);
            fix.setOrigin(AttStatusFix.ORIGIN_BATCH_IMPORT);
            try {
                fixMapper.insert(fix);
                created++;
            } catch (DuplicateKeyException e) {
                skipped++;
            }
        }
        // 写入阶段：逐条幂等落库（每行按 人+日+统计点 唯一）。不包长事务：SQLite WAL 下长读快照
        // 会被并发写（后台同步/白名单任务）打成 SQLITE_BUSY_SNAPSHOT；重跑会自动跳过已存在行补齐剩余。
        for (PlanRow p : plans) {
            String periodKey = p.periodNo() + "_" + p.kind();
            if (fixExists(p.attNumber(), p.date(), periodKey)) { skipped++; continue; }
            AttStatusFix fix = new AttStatusFix();
            fix.setAttNumber(p.attNumber());
            fix.setDate(p.date());
            fix.setPeriod(periodKey);
            fix.setPeriodNo(p.periodNo());
            fix.setKind(p.kind());
            fix.setFixType(p.fixType());
            fix.setFixUser(user);
            fix.setRemark(p.remark());
            fix.setOrigin(AttStatusFix.ORIGIN_BATCH_IMPORT);
            try {
                fixMapper.insert(fix);
                created++;
            } catch (DuplicateKeyException e) {
                skipped++;
            }
        }
        opLog.log(request, "STATUS_FIX_BATCH", "batch=" + rows.size() + " mode=" + modeNorm,
            "新增 " + created + "，跳过(已修正) " + skipped + "，跳过(非异常) " + skippedNormal
                + "，应正常打卡未核销 " + skippedShouldPunch);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("created", created);
        r.put("skipped", skipped);
        r.put("skippedNormal", skippedNormal);
        r.put("skippedShouldPunch", skippedShouldPunch);
        r.put("errors", errors);
        r.put("message", "批量修正完成：新增 " + created + " 条"
            + (skippedNormal > 0 ? "，本来就正常自动跳过 " + skippedNormal + " 条" : "")
            + (skippedShouldPunch > 0 ? "，应正常打卡未核销 " + skippedShouldPunch + " 点" : "")
            + (skipped > 0 ? "，已修正过跳过 " + skipped + " 条" : ""));
        return Result.ok(r);
    }

    /**
     * 集体外出登记（仅超管）：一次为多人多天登记「外出」，一步完成三件事。
     * <ol>
     *   <li>每个考核时段插一条 fix（kind=*，类型=外出，事由统一）→ 判定时视同出勤；</li>
     *   <li>删除当天该人的白名单自动卡（source=EXEMPT）→ 避免"别人都外出、白名单却在岗"的假数据；</li>
     *   <li>白名单定时任务此后跳过已登记人员（{@code AttWhitelistService.autoPunchForDate}）。</li>
     * </ol>
     * 入参：attNumbers[]、startDate、endDate、reason（必填）、deleteWhitelistPunch（默认 true）。
     * 休息日自动跳过；已存在同粒度修正幂等跳过。
     */
    @PostMapping("/outgoing")
    @org.springframework.transaction.annotation.Transactional
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> outgoing(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        // 访问控制：@RequirePerm(EXCEPTION_FIX)
        List<String> attNumbers = new ArrayList<>();
        Object rawList = body.get("attNumbers");
        if (rawList instanceof List<?> l) {
            for (Object o : l) {
                if (o != null && !String.valueOf(o).isBlank()) attNumbers.add(String.valueOf(o).trim());
            }
        }
        if (attNumbers.isEmpty()) return Result.fail(400, "请至少选择一名人员");
        if (attNumbers.size() > 500) return Result.fail(400, "单次最多 500 人，请分批登记");

        String startStr = str(body.get("startDate"));
        String endStr = str(body.get("endDate"));
        String reason = str(body.get("reason"));
        if (reason == null || reason.isBlank()) return Result.fail(400, "外出事由必填，便于事后对账");
        LocalDate start, end;
        try {
            start = LocalDate.parse(startStr);
            end = LocalDate.parse(endStr);
        } catch (Exception e) {
            return Result.fail(400, "日期格式应为 yyyy-MM-dd");
        }
        if (end.isBefore(start)) return Result.fail(400, "结束日期不能早于开始日期");
        if (start.plusDays(366).isBefore(end)) return Result.fail(400, "单次最多登记 366 天");
        boolean deleteWhitelistPunch = !"false".equalsIgnoreCase(String.valueOf(body.get("deleteWhitelistPunch")));

        // 当前启用的统计点 → 去重后的时段号（每个时段一条 kind=* 修正即可覆盖签到+签退）
        LinkedHashSet<Integer> periodNos = new LinkedHashSet<>();
        for (Map<String, Object> p : statusService.pointColumns()) {
            Object pn = p.get("periodNo");
            if (pn instanceof Integer i && i > 0) periodNos.add(i);
        }
        if (periodNos.isEmpty()) return Result.fail(400, "当前没有启用任何考勤时段，无法登记外出");

        String user = (String) request.getAttribute("username");
        int fixCreated = 0, fixSkipped = 0, restDays = 0, cardsDeleted = 0, personMissing = 0;
        List<String> errors = new ArrayList<>();

        for (String attNumber : attNumbers) {
            AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber));
            if (person == null) {
                personMissing++;
                errors.add(attNumber + " 人员不存在，已跳过");
                continue;
            }
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                if (ruleEngine.isHoliday(d, holidayMapper)) { restDays++; continue; }
                // 1) 清掉白名单假卡（只删 EXEMPT，真实设备卡保留）
                //    删前先存快照：撤销核销时可原样恢复，避免"撤销后凭空少卡"且不留恢复痕迹
                if (deleteWhitelistPunch) {
                    whitelistCardRestoreService.snapshot(attNumber, d.toString());
                    cardsDeleted += recordMapper.delete(new LambdaQueryWrapper<com.att.entity.AttRecord>()
                        .eq(com.att.entity.AttRecord::getAttNumber, attNumber)
                        .eq(com.att.entity.AttRecord::getSource, "EXEMPT")
                        .ge(com.att.entity.AttRecord::getPunchTime, d.atStartOfDay())
                        .lt(com.att.entity.AttRecord::getPunchTime, d.plusDays(1).atStartOfDay()));
                }
                // 2) 每个时段一条 fix（kind=* 覆盖签到与签退）
                for (Integer pn : periodNos) {
                    String periodKey = pn + "_*";
                    boolean exists = fixMapper.selectOne(new LambdaQueryWrapper<AttStatusFix>()
                        .eq(AttStatusFix::getAttNumber, attNumber)
                        .eq(AttStatusFix::getDate, d.toString())
                        .eq(AttStatusFix::getPeriod, periodKey)) != null;
                    if (exists) { fixSkipped++; continue; }
                    AttStatusFix fix = new AttStatusFix();
                    fix.setAttNumber(attNumber);
                    fix.setDate(d.toString());
                    fix.setPeriod(periodKey);
                    fix.setPeriodNo(pn);
                    fix.setKind("*");
                    fix.setFixType("外出");
                    fix.setFixUser(user);
                    fix.setRemark(reason);
                    fix.setOrigin(AttStatusFix.ORIGIN_OUTGOING);
                    try {
                        fixMapper.insert(fix);
                        fixCreated++;
                    } catch (DuplicateKeyException e) {
                        fixSkipped++;
                    }
                }
            }
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("persons", attNumbers.size() - personMissing);
        r.put("fixCreated", fixCreated);
        r.put("fixSkipped", fixSkipped);
        r.put("restDays", restDays);
        r.put("cardsDeleted", cardsDeleted);
        r.put("personMissing", personMissing);
        r.put("errors", errors);
        r.put("message", "集体外出登记完成：" + (attNumbers.size() - personMissing) + " 人 × " + start + "~" + end
            + "，新增视同出勤 " + fixCreated + " 条"
            + (fixSkipped > 0 ? "，已登记跳过 " + fixSkipped + " 条" : "")
            + (restDays > 0 ? "，休息日跳过 " + restDays + " 人天" : "")
            + (cardsDeleted > 0 ? "，清理白名单自动卡 " + cardsDeleted + " 条" : ""));
        opLog.log(request, "OUTGOING_BATCH", attNumbers.size() + " 人 " + start + "~" + end,
            "新增修正 " + fixCreated + "，跳过已存在 " + fixSkipped + "，休息日跳过 " + restDays
                + "，清理白名单卡 " + cardsDeleted + "；事由：" + reason);
        return Result.ok(r);
    }

    /**
     * 超管「直接编辑」（与考勤管理员的「修正」区分）：一次提交可同时改打卡时间与考勤状态。
     * <ul>
     *   <li><b>时间</b>：该统计点已有记录 → 改写时刻；没有记录 → 自动补卡（source=SUPPLEMENT）；</li>
     *   <li><b>状态</b>：正常/外出/开会/请假/出差 → 写修正记录（判定视同出勤）；
     *       缺卡 → 删除该点记录并撤销修正，恢复为真实的缺卡；</li>
     * </ul>
     * 入参：attNumber、date、periodNo、kind(IN/OUT)、punchTime（可选）、status（可选）、reason（必填）。
     * 审计动作 RECORD_ADMIN_EDIT，含改前/改后，满足等保可追溯。
     */
    @PostMapping("/adminEdit")
    @org.springframework.transaction.annotation.Transactional
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> adminEdit(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        // 访问控制：@RequirePerm(EXCEPTION_FIX)
        String attNumber = str(body.get("attNumber"));
        String date = str(body.get("date"));
        Integer periodNo;
        try { periodNo = Integer.valueOf(str(body.get("periodNo"))); } catch (Exception e) { periodNo = null; }
        String kind = str(body.get("kind"));
        String reason = str(body.get("reason"));
        if (attNumber == null || date == null || periodNo == null || kind == null) {
            return Result.fail(400, "人员、日期、时段、方向不能为空");
        }
        kind = kind.toUpperCase();
        if (!"IN".equals(kind) && !"OUT".equals(kind)) return Result.fail(400, "kind 必须为 IN 或 OUT");
        if (reason == null || reason.isBlank()) return Result.fail(400, "编辑原因必填");
        final int pn = periodNo;
        final String kd = kind;
        boolean validPoint = statusService.pointColumns().stream()
            .anyMatch(m -> ((Integer) m.get("periodNo")) == pn && kd.equals(m.get("kind")));
        if (!validPoint) return Result.fail(400, "该统计点不在当前规则内");

        String punchTimeRaw = str(body.get("punchTime"));
        String status = str(body.get("status"));
        if ((punchTimeRaw == null || punchTimeRaw.isBlank()) && (status == null || status.isBlank())) {
            return Result.fail(400, "请至少修改时间或状态");
        }
        // 所有参数必须在首次写库之前校验完：@Transactional 下「先写、后校验失败再正常 return」
        // 不会自动回滚，实测会出现接口返回 400 但打卡时间已被修改的半成功状态。
        String statusNorm = (status == null || status.isBlank()) ? null : status.trim();
        if (statusNorm != null && !"MISSING".equals(statusNorm) && !"NORMAL".equals(statusNorm)
            && !FIX_TYPES.contains(statusNorm)) {
            return Result.fail(400, "状态只能是：正常/外出/开会/请假/出差/缺卡");
        }
        LocalDate d;
        try { d = LocalDate.parse(date); } catch (Exception e) { return Result.fail(400, "日期格式应为 yyyy-MM-dd"); }

        java.time.LocalDateTime newTime = null;
        if (punchTimeRaw != null && !punchTimeRaw.isBlank()) {
            try {
                String v = punchTimeRaw.trim();
                try {
                    newTime = java.time.LocalDateTime.parse(v,
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                } catch (Exception e) { newTime = java.time.LocalDateTime.parse(v.replace(' ', 'T')); }
            } catch (Exception e) {
                return Result.fail(400, "时间格式应为 yyyy-MM-dd HH:mm:ss");
            }
        }

        String punchType = pn == 1 ? (kind.equals("IN") ? "MORNING_IN" : "MORNING_OUT")
            : (kind.equals("IN") ? "AFTERNOON_IN" : "AFTERNOON_OUT");
        String user = (String) request.getAttribute("username");
        List<String> actions = new ArrayList<>();

        try {
            // 1) 时间：有记录则改，无记录则补
            if (newTime != null) {
                com.att.entity.AttRecord rec = recordMapper.selectOne(
                    new LambdaQueryWrapper<com.att.entity.AttRecord>()
                        .eq(com.att.entity.AttRecord::getAttNumber, attNumber)
                        .eq(com.att.entity.AttRecord::getPunchType, punchType)
                        .ge(com.att.entity.AttRecord::getPunchTime, d.atStartOfDay())
                        .lt(com.att.entity.AttRecord::getPunchTime, d.plusDays(1).atStartOfDay())
                        .orderByAsc(com.att.entity.AttRecord::getPunchTime)
                        .last("LIMIT 1"));
                if (rec != null) {
                    recordService.updatePunchTime(rec.getId(), newTime, reason, user);
                    actions.add("改时间 " + newTime);
                } else {
                    recordService.supplement(attNumber, newTime, reason, user);
                    actions.add("补卡 " + newTime);
                }
            }

            // 2) 状态
            if (statusNorm != null) {
                String periodKey = pn + "_" + kind;
                if ("MISSING".equals(statusNorm)) {
                    // 恢复缺卡：删该点记录 + 撤销修正
                    int del = recordMapper.delete(new LambdaQueryWrapper<com.att.entity.AttRecord>()
                        .eq(com.att.entity.AttRecord::getAttNumber, attNumber)
                        .eq(com.att.entity.AttRecord::getPunchType, punchType)
                        .ge(com.att.entity.AttRecord::getPunchTime, d.atStartOfDay())
                        .lt(com.att.entity.AttRecord::getPunchTime, d.plusDays(1).atStartOfDay()));
                    fixMapper.delete(new LambdaQueryWrapper<AttStatusFix>()
                        .eq(AttStatusFix::getAttNumber, attNumber)
                        .eq(AttStatusFix::getDate, date)
                        .eq(AttStatusFix::getPeriod, periodKey));
                    fixMapper.delete(new LambdaQueryWrapper<AttStatusFix>()
                        .eq(AttStatusFix::getAttNumber, attNumber)
                        .eq(AttStatusFix::getDate, date)
                        .eq(AttStatusFix::getPeriod, pn + "_*"));
                    actions.add("设为缺卡（删除记录 " + del + " 条）");
                } else {
                    String fixType = "NORMAL".equals(statusNorm) ? "其他" : statusNorm;
                    AttStatusFix existing = fixMapper.selectOne(new LambdaQueryWrapper<AttStatusFix>()
                        .eq(AttStatusFix::getAttNumber, attNumber)
                        .eq(AttStatusFix::getDate, date)
                        .eq(AttStatusFix::getPeriod, periodKey));
                    if (existing != null) {
                        existing.setFixType(fixType);
                        existing.setRemark(reason);
                        existing.setFixUser(user);
                        existing.setOrigin(AttStatusFix.ORIGIN_ADMIN_EDIT);
                        fixMapper.updateById(existing);
                    } else {
                        AttStatusFix fix = new AttStatusFix();
                        fix.setAttNumber(attNumber);
                        fix.setDate(date);
                        fix.setPeriod(periodKey);
                        fix.setPeriodNo(pn);
                        fix.setKind(kind);
                        fix.setFixType(fixType);
                        fix.setFixUser(user);
                        fix.setRemark(reason);
                        fix.setOrigin(AttStatusFix.ORIGIN_ADMIN_EDIT);
                        try { fixMapper.insert(fix); } catch (DuplicateKeyException e) { /* 并发幂等 */ }
                    }
                    actions.add("状态=" + ("NORMAL".equals(statusNorm) ? "正常" : fixType));
                }
            }
        } catch (IllegalArgumentException e) {
            markRollbackOnly();
            return Result.fail(400, e.getMessage());
        } catch (org.springframework.dao.DuplicateKeyException e) {
            markRollbackOnly();
            return Result.fail(400, "该时间已有另一条打卡记录，请换一个时刻");
        }

        opLog.log(request, "RECORD_ADMIN_EDIT", attNumber + " " + date + " " + periodKeyOf(pn, kind),
            String.join("；", actions) + "；原因：" + reason);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("actions", actions);
        r.put("message", "已保存：" + String.join("，", actions));
        return Result.ok(r);
    }

    /** 捕获业务异常后仍需整体回滚：标记当前事务 rollback-only（避免半成功状态落库） */
    private static void markRollbackOnly() {
        try {
            org.springframework.transaction.interceptor.TransactionAspectSupport
                .currentTransactionStatus().setRollbackOnly();
        } catch (Exception ignore) { /* 无事务上下文时无操作 */ }
    }

    private static String periodKeyOf(int periodNo, String kind) {
        return periodNo + "_" + kind;
    }

    /** 取某人某日生效规则下的统计点时段（PERSON > DEPT > GLOBAL，与判定引擎同口径） */
    private List<AttRulePeriod> resolvePersonPeriods(String attNumber, LocalDate date) {
        AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getAttNumber, attNumber));
        if (person == null) return Collections.emptyList();
        com.att.entity.AttRule rule = ruleEngine.resolveRule(person.getDepartment(), attNumber, date);
        return rule == null ? Collections.emptyList() : ruleEngine.getRulePeriods(rule.getId());
    }

    /** 实时判定单人单日状态点；人员不存在返回 null */
    private Map<String, Object> computePersonDay(String attNumber, String date) {
        try {
            AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber));
            if (person == null) return null;
            List<com.att.entity.AttRecord> recs = recordMapper.selectByDateRange(
                java.time.LocalDate.parse(date).atStartOfDay(),
                java.time.LocalDate.parse(date).atTime(23, 59, 59)).stream()
                .filter(r -> attNumber.equals(r.getAttNumber()))
                .toList();
            return statusService.computePersonDay(attNumber, person.getName(), person.getDepartment(),
                java.time.LocalDate.parse(date), recs);
        } catch (Exception e) {
            return null;
        }
    }

    /** 从 person-day 结果中取指定统计点状态 */
    private String findPointStatus(Map<String, Object> pd, Integer periodNo, String kind) {
        Object pts = pd.get("points");
        if (!(pts instanceof List<?> list)) return null;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> pt)) continue;
            if (String.valueOf(pt.get("periodNo")).equals(String.valueOf(periodNo))
                && String.valueOf(pt.get("kind")).equals(kind)) {
                return String.valueOf(pt.get("status"));
            }
        }
        return null;
    }

    /**
     * 下载外出/请假表标准模板（xlsx）。表头与 {@link #mapHeader(List)} 的识别口径一致，
     * 避免各科室上报格式五花八门导致解析匹配失败。含两行示例（取自真实在职人员），
     * 部门列用于重名消歧；列顺序上「日期」在「结束日期」之前，与解析器按序映射的约定保持一致。
     */
    @GetMapping("/template")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public void template(HttpServletResponse response) throws IOException {
        List<List<String>> head = new ArrayList<>();
        for (String h : List.of("姓名", "考勤号码", "部门", "日期", "结束日期", "开始时间", "结束时间",
            "时段(上午/下午/全天)", "类型", "事由")) {
            head.add(List.of(h));
        }
        // 示例行取真实在职人员，下载后直接解析即可匹配，部门也是重名消歧的关键列
        List<AttPerson> samples = personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getDeleted, 0)
            .eq(AttPerson::getStatus, 1)
            .isNotNull(AttPerson::getName)
            .isNotNull(AttPerson::getAttNumber)
            .ne(AttPerson::getAttNumber, "")
            .orderByAsc(AttPerson::getId)
            .last("LIMIT 2"));
        LocalDate today = LocalDate.now();
        List<List<Object>> lines = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            AttPerson p = i < samples.size() ? samples.get(i) : null;
            lines.add(Arrays.asList(
                p == null ? "张三" : p.getName(),
                p == null ? "JG0012" : p.getAttNumber(),
                p == null ? "" : (p.getDepartment() == null ? "" : p.getDepartment()),
                today.toString(),
                i == 0 ? "" : today.plusDays(1).toString(),
                i == 0 ? "08:30" : "14:00",
                i == 0 ? "11:30" : "16:00",
                i == 0 ? "上午" : "下午",
                i == 0 ? "请假" : "外出",
                i == 0 ? "病假半天（示例行，请删除；上午请假整段免责不追究迟到，下午应正常签到/签退）"
                       : "外出办事（示例行，请删除；返回时间早于17:00，应正常打卡签退）"));
        }

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename="
            + URLEncoder.encode("外出请假导入模板.xlsx", StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 com.alibaba.excel.EasyExcel.write(response.getOutputStream()).head(head).build()) {
            com.alibaba.excel.write.metadata.WriteSheet sh =
                com.alibaba.excel.EasyExcel.writerSheet(0, "外出请假表").build();
            writer.write(lines, sh);
        }
    }

    /**
     * 上传外出/请假统计表，解析为待确认的修正预览行（不落库，由管理员在前端确认后调 /batch）。
     * 表头按名称模糊识别：姓名 / 考勤号码(工号) / 部门(可选，重名消歧) / 日期 / 结束日期(可选) /
     * 开始时间、结束时间(可选，HH:mm) / 时段或请假时长(可选：上午/下午/全天，请假据此整段免责，
     * 外出按时间点核销) / 类型(可选) / 事由或原因。
     */
    @PostMapping("/parse")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> parse(@RequestParam("file") MultipartFile file, HttpServletRequest request) {
        // 访问控制：@RequirePerm(EXCEPTION_FIX)
        byte[] data;
        try {
            data = file.getBytes();
        } catch (Exception e) {
            return Result.fail(400, "文件读取失败");
        }
        if (data.length == 0) return Result.fail(400, "文件为空");
        if (data.length > 20 * 1024 * 1024) return Result.fail(400, "文件超过 20MB");

        List<List<String>> grid;
        try {
            grid = LeaveTableParser.parse(data, file.getOriginalFilename());
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        } catch (Exception e) {
            return Result.fail(400, "文件解析失败：" + (e.getMessage() == null ? "格式无法识别" : e.getMessage()));
        }
        if (grid.size() < 2) return Result.fail(400, "表格没有数据行（仅表头或空表）");

        // 表头行定位 + 列映射（模糊匹配，最多跳过 5 行说明文字）
        int headerIdx = -1;
        Map<String, Integer> col = null;
        int scan = Math.min(grid.size(), 6);
        for (int i = 0; i < scan; i++) {
            Map<String, Integer> m = mapHeader(grid.get(i));
            if (m.containsKey("attNumber") && (m.containsKey("date") || m.containsKey("name"))) {
                headerIdx = i; col = m; break;
            }
        }
        if (col == null) {
            return Result.fail(400, "未识别到表头：需包含「姓名」或「考勤号码/工号」，以及「日期」列。"
                + "支持列：姓名、考勤号码(工号)、部门(可选，重名消歧)、日期、结束日期(可选)、"
                + "开始时间/结束时间(可选，HH:mm)、时段/请假时长(可选：上午/下午/全天，请假区分半天与全天、整段免责；"
                + "外出按时间点精确到分)、类型(可选)、事由/原因(可选)");
        }

        // 人员索引：考勤号精确匹配优先，姓名兜底（重名不猜，标未匹配）
        Map<String, AttPerson> byNumber = new HashMap<>();
        Map<String, List<AttPerson>> byName = new HashMap<>();
        for (AttPerson p : personMapper.selectList(null)) {
            if (p.getAttNumber() != null) byNumber.put(p.getAttNumber().trim(), p);
            if (p.getName() != null) byName.computeIfAbsent(p.getName().trim(), k -> new ArrayList<>()).add(p);
        }

        List<Map<String, Object>> preview = new ArrayList<>();
        Map<String, List<AttRulePeriod>> periodCache = new HashMap<>();
        int ok = 0, bad = 0;
        int limit = Math.min(grid.size(), 5001); // 预览上限 5000 行
        for (int i = headerIdx + 1; i < limit; i++) {
            List<String> cells = grid.get(i);
            String name = cell(cells, col.get("name"));
            String attNo = cell(cells, col.get("attNumber"));
            String deptInput = col.containsKey("department") ? cell(cells, col.get("department")) : "";
            String dateText = cell(cells, col.get("date"));
            String endDateText = col.containsKey("endDate") ? cell(cells, col.get("endDate")) : "";
            String startTimeText = col.containsKey("startTime") ? cell(cells, col.get("startTime")) : "";
            String endTimeText = col.containsKey("endTime") ? cell(cells, col.get("endTime")) : "";
            String slot = col.containsKey("slot") ? cell(cells, col.get("slot")) : "";
            String type = col.containsKey("type") ? cell(cells, col.get("type")) : "";
            String reason = col.containsKey("reason") ? cell(cells, col.get("reason")) : "";
            if (name.isEmpty() && attNo.isEmpty() && dateText.isEmpty()) continue; // 空行

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("attNumberInput", attNo);
            row.put("deptInput", deptInput);
            row.put("dateInput", dateText);
            row.put("endDateInput", endDateText);
            row.put("startTimeInput", startTimeText);
            row.put("endTimeInput", endTimeText);
            String typeNorm = normalizeType(type);
            row.put("fixType", typeNorm);
            row.put("slotInput", slot);
            row.put("remark", reason.isEmpty() ? typeNorm : reason);

            AttPerson p = null;
            if (!attNo.isEmpty()) {
                // 填了考勤号就以考勤号为准，找不到直接标未匹配，不静默退回姓名猜人
                p = byNumber.get(attNo);
            } else if (!name.isEmpty()) {
                List<AttPerson> cands = byName.get(name);
                if (cands != null && !cands.isEmpty()) {
                    if (!deptInput.isEmpty()) {
                        // 部门列的用途：重名时按姓名+部门精确消歧，仍不唯一则不猜
                        List<AttPerson> deptCands = new ArrayList<>();
                        for (AttPerson c : cands) {
                            String cd = c.getDepartment() == null ? "" : c.getDepartment().trim();
                            if (deptInput.equals(cd)) deptCands.add(c);
                        }
                        if (deptCands.size() == 1) p = deptCands.get(0);
                    } else if (cands.size() == 1) {
                        p = cands.get(0);
                    }
                }
            }
            LocalDate d = parseDate(dateText);
            LocalDate dEnd = endDateText.isEmpty() ? d : parseDate(endDateText);

            if (p == null) {
                row.put("status", !attNo.isEmpty() ? "考勤号码未匹配到人员"
                    : (!deptInput.isEmpty() ? "姓名+部门未匹配到唯一人员" : "无考勤号码且姓名未匹配到唯一人员"));
                row.put("statusOk", false);
                bad++;
            } else if (d == null) {
                row.put("status", "日期无法解析：" + dateText);
                row.put("statusOk", false);
                bad++;
            } else {
                row.put("statusOk", true);
                row.put("attNumber", p.getAttNumber());
                row.put("personName", p.getName());
                row.put("department", p.getDepartment());
                LocalDate finalEnd = dEnd != null ? dEnd : d;
                // 兼容旧表把日期填在「返回时间」列的情况
                LocalTime parsedEnd = parseTime(endTimeText);
                if (parsedEnd == null && !endTimeText.isEmpty()) {
                    LocalDate altEnd = parseDate(endTimeText);
                    if (altEnd != null) finalEnd = altEnd;
                }
                String slotNorm = normalizeSlot(slot);
                LocalTime parsedStart = parseTime(startTimeText);
                if (parsedStart == null) parsedStart = parseTime(dateText); // 日期列自带时刻时顺带提取
                LocalTime effStart = parsedStart != null ? parsedStart : LeaveWriteOffMatcher.defaultStart(slotNorm);
                LocalTime effEnd = parsedEnd != null ? parsedEnd : LeaveWriteOffMatcher.defaultEnd(slotNorm);
                // 请假未填时段列时按起止时刻推断上午/下午/全天，预览直接展示推断结果供管理员核对
                if ("请假".equals(typeNorm) && slot.trim().isEmpty()) {
                    final LocalDate leaveDay = d;
                    final String leaveAttNo = p.getAttNumber();
                    List<AttRulePeriod> periods = periodCache.computeIfAbsent(leaveAttNo + "|" + leaveDay,
                        k -> resolvePersonPeriods(leaveAttNo, leaveDay));
                    slotNorm = LeaveWriteOffMatcher.inferLeaveSlot(periods, new LeaveWriteOffMatcher.Span(
                        leaveDay.atTime(effStart), leaveDay.atTime(effEnd)));
                }
                row.put("date", d.toString());
                row.put("endDate", finalEnd.toString());
                row.put("slot", slotNorm);
                row.put("startTime", String.format("%02d:%02d", effStart.getHour(), effStart.getMinute()));
                row.put("endTime", String.format("%02d:%02d", effEnd.getHour(), effEnd.getMinute()));
                ok++;
            }
            preview.add(row);
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("total", preview.size());
        r.put("matched", ok);
        r.put("unmatched", bad);
        r.put("rows", preview);
        r.put("message", "解析完成：可修正 " + ok + " 行，未匹配 " + bad + " 行"
            + (grid.size() > limit ? "（超过 5000 行已截断）" : ""));
        return Result.ok(r);
    }

    /** 撤销修正：按同一粒度删除 */
    @DeleteMapping
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_FIX)
    public Result<?> cancel(@RequestParam String attNumber, @RequestParam String date,
                            @RequestParam(required = false) Integer periodNo,
                            @RequestParam(required = false) String kind,
                            @RequestParam(required = false) String period,
                            HttpServletRequest request) {
        // 访问控制：@RequirePerm(EXCEPTION_FIX)
        if (periodNo == null) {
            if ("morning".equals(period)) periodNo = 1;
            else if ("afternoon".equals(period)) periodNo = 2;
        }
        if (periodNo == null) return Result.fail(400, "缺少 periodNo");
        if (kind == null || kind.isBlank()) kind = "*";
        String periodKey = periodNo + "_" + kind;
        fixMapper.delete(new LambdaQueryWrapper<AttStatusFix>()
            .eq(AttStatusFix::getAttNumber, attNumber)
            .eq(AttStatusFix::getDate, date)
            .eq(AttStatusFix::getPeriod, periodKey));

        // 若该人该日的「外出/出差」修正已全部撤销，且存在集体外出删卡快照，
        // 则把当时删掉的白名单 EXEMPT 卡原样恢复（时间/类型与删除前一致，无恢复标记、不新增审计）。
        // 集体外出一个人一天会生成多个时段的修正，必须全部撤销后才能恢复，否则仍按"外出中"不应有在岗卡。
        int restoredCards = 0;
        if (whitelistCardRestoreService.hasSnapshot(attNumber, date)) {
            Long remainingOutgoing = fixMapper.selectCount(new LambdaQueryWrapper<AttStatusFix>()
                .eq(AttStatusFix::getAttNumber, attNumber)
                .eq(AttStatusFix::getDate, date)
                .in(AttStatusFix::getFixType, "外出", "出差"));
            if (remainingOutgoing == null || remainingOutgoing == 0) {
                restoredCards = whitelistCardRestoreService.restore(attNumber, date);
            }
        }
        opLog.log(request, "STATUS_FIX_CANCEL", attNumber + " " + date + " " + periodKey, null);
        return Result.ok(restoredCards > 0
            ? "已撤销，并恢复白名单自动卡 " + restoredCards + " 条" : "已撤销");
    }

    /** 查询修正记录（按日期范围） */
    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_VIEW)
    public Result<List<AttStatusFix>> list(@RequestParam(required = false) String startDate,
                                           @RequestParam(required = false) String endDate,
                                           HttpServletRequest request) {
        LambdaQueryWrapper<AttStatusFix> wrapper = new LambdaQueryWrapper<>();
        if (startDate != null && !startDate.isBlank()) wrapper.ge(AttStatusFix::getDate, startDate);
        if (endDate != null && !endDate.isBlank()) wrapper.le(AttStatusFix::getDate, endDate);
        wrapper.orderByDesc(AttStatusFix::getFixTime);
        List<AttStatusFix> rows = fixMapper.selectList(wrapper);
        // 与「已修正」标签、/api/fix/outingStats 汇总同口径：隐藏授权账号的手工修正痕迹，
        // 以及超管经办的修正（含 ADMIN_EDIT），防止从核销明细下钻反推隐藏数据与汇总对不上
        boolean viewerCanSee = fixVisibility.canSeeHidden();
        Map<String, Boolean> hideCache = new HashMap<>();
        rows.removeIf(f -> fixVisibility.shouldHide(f, viewerCanSee, hideCache));
        // 兜底：超管经办的明细已在上面统一隐藏；此处仅防其它路径残留超管账号（避免暴露超管账号），
        // 非超管统一显示「系统管理员」；超管本人看原始值。
        if (!com.att.common.Roles.isSuperAdmin(request)) {
            Map<String, Boolean> roleCache = new HashMap<>();
            for (AttStatusFix f : rows) {
                String u = f.getFixUser();
                if (u == null || u.isBlank()) continue;
                boolean superFixer = roleCache.computeIfAbsent(u, name -> {
                    com.att.entity.AttUser usr = userMapper.selectOne(
                        new LambdaQueryWrapper<com.att.entity.AttUser>()
                            .eq(com.att.entity.AttUser::getUsername, name));
                    return usr != null && com.att.common.Roles.isSuperAdmin(usr.getRole());
                });
                if (superFixer) f.setFixUser("系统管理员");
            }
        }
        return Result.ok(rows);
    }

    /**
     * 外出频率统计：按「人 + 日期 + 半天/时段」去重计数，含部门汇总、个人排行与按日趋势。
     * <p>
     * 权限：查看页权限 {@code exception.view}；个人排行仅 {@code fix.mark.hide} 持有者可看，
     * 由服务端按 {@link com.att.service.FixMarkVisibilityService} 统一过滤，与核销明细同口径。
     */
    @GetMapping("/outingStats")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_VIEW)
    public Result<?> outingStats(@RequestParam(required = false) String startDate,
                                 @RequestParam(required = false) String endDate,
                                 @RequestParam(required = false) String types,
                                 @RequestParam(defaultValue = "false") boolean includeLeave,
                                 @RequestParam(required = false) String department,
                                 @RequestParam(defaultValue = "3") int threshold,
                                 HttpServletRequest request) {
        try {
            LocalDate end = endDate == null || endDate.isBlank() ? LocalDate.now() : LocalDate.parse(endDate);
            LocalDate start = startDate == null || startDate.isBlank() ? end.minusDays(29) : LocalDate.parse(startDate);
            return Result.ok(outingStatsService.compute(start, end, types, includeLeave, department,
                threshold, fixVisibility.canSeeHidden()));
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    /** 外出频率统计导出：部门汇总 + 个人排行（无个人排行权限时第二页仅写权限说明） */
    @GetMapping("/outingStats/export")
    @com.att.common.RequirePerm(com.att.common.Perms.EXCEPTION_VIEW)
    public void exportOutingStats(@RequestParam(required = false) String startDate,
                                  @RequestParam(required = false) String endDate,
                                  @RequestParam(required = false) String types,
                                  @RequestParam(defaultValue = "false") boolean includeLeave,
                                  @RequestParam(required = false) String department,
                                  @RequestParam(defaultValue = "3") int threshold,
                                  HttpServletResponse response) throws IOException {
        LocalDate end = endDate == null || endDate.isBlank() ? LocalDate.now() : LocalDate.parse(endDate);
        LocalDate start = startDate == null || startDate.isBlank() ? end.minusDays(29) : LocalDate.parse(startDate);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = outingStatsService.compute(start, end, types, includeLeave, department,
            threshold, fixVisibility.canSeeHidden());
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) data.get("meta");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> depts = (List<Map<String, Object>>) data.get("departments");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> persons = (List<Map<String, Object>>) data.get("persons");
        @SuppressWarnings("unchecked")
        Map<String, Object> perm = (Map<String, Object>) data.get("permission");

        List<List<String>> headDept = new ArrayList<>();
        for (String h : List.of("部门", "在职人数", "涉及外出人数", "外出时段数(半天)", "外出人天",
            "人均时段数", "月均时段数", "外出率", "高频人数", "占比")) headDept.add(List.of(h));
        List<List<Object>> deptBody = new ArrayList<>();
        for (Map<String, Object> m : depts) {
            deptBody.add(Arrays.asList(
                String.valueOf(m.get("department")),
                m.get("personCount"), m.get("outingPersons"), m.get("outingSlots"),
                m.get("outingPersonDays"), m.get("avgPerPerson"), m.get("monthlyAvg"),
                pct(m.get("rate")), m.get("highFreqCount"), pct(m.get("share"))));
        }

        List<List<String>> headPerson = new ArrayList<>();
        for (String h : List.of("姓名", "考勤号", "部门", "外出时段数(半天)", "外出人天",
            "月均时段数", "外出率", "是否高频", "最近外出日期", "主要事由")) headPerson.add(List.of(h));
        List<List<Object>> personBody = new ArrayList<>();
        boolean canSee = Boolean.TRUE.equals(perm.get("canSeePersons"));
        if (canSee) {
            for (Map<String, Object> m : persons) {
                personBody.add(Arrays.asList(
                    String.valueOf(m.get("name")), String.valueOf(m.get("attNumber")),
                    String.valueOf(m.get("department")), m.get("outingSlots"), m.get("outingPersonDays"),
                    m.get("monthlyAvg"), pct(m.get("rate")),
                    Boolean.TRUE.equals(m.get("highFreq")) ? "是" : "否",
                    String.valueOf(m.get("lastDate")), String.valueOf(m.get("mainReasons"))));
            }
        } else {
            personBody.add(List.of("个人排行仅对持有「修正痕可见」权限的账号开放"));
        }

        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment;filename="
            + URLEncoder.encode("外出频率统计_" + meta.get("startDate") + "_" + meta.get("endDate") + ".xlsx",
            StandardCharsets.UTF_8));
        try (com.alibaba.excel.ExcelWriter writer =
                 com.alibaba.excel.EasyExcel.write(response.getOutputStream()).build()) {
            writer.write(deptBody, com.alibaba.excel.EasyExcel.writerSheet("部门外出统计").head(headDept).build());
            writer.write(personBody, com.alibaba.excel.EasyExcel.writerSheet("个人外出排行").head(headPerson).build());
            writer.finish();
        }
    }

    private static String pct(Object v) {
        if (v == null) return "0.00%";
        try { return String.format("%.2f%%", Double.parseDouble(String.valueOf(v)) * 100); }
        catch (Exception e) { return "0.00%"; }
    }

    // ==================== 解析辅助 ====================

    /** 表头模糊映射：返回 语义名 -> 列号 */
    private Map<String, Integer> mapHeader(List<String> header) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < header.size(); i++) {
            String h = header.get(i) == null ? "" : header.get(i).trim().replace(" ", "");
            if (h.isEmpty()) continue;
            if (!m.containsKey("attNumber") && (h.contains("考勤号") || h.contains("工号") || h.contains("编号"))) m.put("attNumber", i);
            if (!m.containsKey("name") && h.contains("姓名")) m.put("name", i);
            if (!m.containsKey("department") && (h.contains("部门") || h.contains("科室"))) m.put("department", i);
            if (!m.containsKey("startTime") && (h.contains("开始时间") || h.contains("出发时间")
                || h.contains("外出开始") || h.contains("请假开始") || h.equals("开始"))) m.put("startTime", i);
            if (!m.containsKey("endTime") && (h.contains("结束时间") || h.contains("返回时间")
                || h.contains("外出结束") || h.contains("请假结束") || h.equals("返回"))) m.put("endTime", i);
            if (!m.containsKey("endDate") && !m.containsValue(i)
                && (h.contains("结束日期") || h.contains("返回日期") || h.endsWith("止"))) m.put("endDate", i);
            if (!m.containsKey("date") && !m.containsValue(i)
                && (h.contains("日期") || h.contains("时间"))) m.put("date", i);
            if (!m.containsKey("slot") && (h.contains("时段") || h.contains("请假时长") || h.contains("半天"))) m.put("slot", i);
            if (!m.containsKey("type") && h.contains("类型")) m.put("type", i);
            if (!m.containsKey("reason") && (h.contains("事由") || h.contains("原因") || h.contains("说明") || h.contains("备注"))) m.put("reason", i);
        }
        return m;
    }

    /** 非常规修正类型归一到白名单 */
    private String normalizeType(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) return "外出";
        if (t.contains("请")) return "请假";
        if (t.contains("差")) return "出差";
        if (t.contains("会") || t.contains("培训")) return "开会";
        if (t.contains("外")) return "外出";
        return "其他";
    }

    /** 时段归一：上午/下午/全天 */
    private String normalizeSlot(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "全天";
        if (s.contains("上") || s.equalsIgnoreCase("AM")) return "上午";
        if (s.contains("下") || s.equalsIgnoreCase("PM")) return "下午";
        return "全天";
    }

    /**
     * 日期解析：yyyy-MM-dd / yyyy/M/d / yyyy.M.d / yyyy年M月d日 / 含时间部分 / Excel 序列号
     */
    private LocalDate parseDate(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int sp = s.indexOf(' ');
        if (sp > 0) s = s.substring(0, sp).trim();
        s = s.replace('年', '-').replace('月', '-').replace('日', ' ')
             .replace('/', '-').replace('.', '-').trim();
        if (s.endsWith("-")) s = s.substring(0, s.length() - 1);
        // Excel 数字序列号（1900 系统）
        if (s.matches("\\d{4,6}")) {
            try {
                long n = Long.parseLong(s);
                if (n >= 20000 && n <= 80000) { // 约 1954-2088 年，避免把工号等误判为日期
                    return LocalDate.of(1899, 12, 30).plusDays(n);
                }
            } catch (Exception ignored) { }
        }
        try {
            return LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyy-M-d"));
        } catch (Exception ignored) { }
        try {
            return LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyy-M-dd"));
        } catch (Exception ignored) { }
        return null;
    }

    /**
     * 时刻解析：HH:mm / HH:mm:ss / yyyy-MM-dd HH:mm:ss（取时刻部分）/ Excel 小数时间。
     * 无法识别返回 null，由调用方按时段回退默认起止。
     */
    private LocalTime parseTime(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        // 含日期部分：优先取空格或 T 之后的时刻
        int sp = s.lastIndexOf(' ');
        int t = s.indexOf('T');
        if (sp > 0 || t > 0) {
            s = s.substring(Math.max(sp, t) + 1).trim();
            if (s.equals("00:00:00") || s.equals("00:00")) return null; // Excel 日期默认零点，视为未填时刻
        }
        s = s.replace('：', ':').replace("点", ":").replace("分", "");
        try {
            String[] parts = s.split(":");
            if (parts.length == 2) {
                int h = Integer.parseInt(parts[0].trim());
                int m = Integer.parseInt(parts[1].trim());
                if (h >= 0 && h <= 23 && m >= 0 && m <= 59) return LocalTime.of(h, m);
            } else if (parts.length == 3) {
                int h = Integer.parseInt(parts[0].trim());
                int m = Integer.parseInt(parts[1].trim());
                int sec = Integer.parseInt(parts[2].trim());
                if (h >= 0 && h <= 23 && m >= 0 && m <= 59 && sec >= 0 && sec <= 59) {
                    return LocalTime.of(h, m, sec);
                }
            }
        } catch (Exception ignored) { }
        // Excel 小数时间，如 0.375 → 09:00
        try {
            double v = Double.parseDouble(s);
            if (v >= 0 && v < 1) {
                int sec = (int) Math.round(v * 86400);
                if (sec < 86400) return LocalTime.ofSecondOfDay(sec);
            }
        } catch (Exception ignored) { }
        return null;
    }

    private String cell(List<String> cells, Integer idx) {
        if (idx == null || idx >= cells.size()) return "";
        String v = cells.get(idx);
        return v == null ? "" : v.trim();
    }

    private String str(Object o) {
        return o == null ? null : o.toString().trim();
    }

    /** SMART 批量核销的待写入项（人 + 日 + 统计点 + 类型 + 备注） */
    private record PlanRow(String attNumber, String date, int periodNo, String kind,
                           String fixType, String remark) { }

    /** 该人该日该统计点是否已有修正记录（批量核销幂等判定） */
    private boolean fixExists(String attNumber, String date, String periodKey) {
        return fixMapper.selectCount(new LambdaQueryWrapper<AttStatusFix>()
            .eq(AttStatusFix::getAttNumber, attNumber)
            .eq(AttStatusFix::getDate, date)
            .eq(AttStatusFix::getPeriod, periodKey)) > 0;
    }

    /** 该人该日全部已修正的 period 键（用于跳过「应正常打卡未核销」的重复回报） */
    private Set<String> existingFixPeriods(String attNumber, String date) {
        Set<String> out = new HashSet<>();
        for (AttStatusFix f : fixMapper.selectList(new LambdaQueryWrapper<AttStatusFix>()
                .eq(AttStatusFix::getAttNumber, attNumber)
                .eq(AttStatusFix::getDate, date))) {
            if (f.getPeriod() != null) out.add(f.getPeriod());
        }
        return out;
    }
}

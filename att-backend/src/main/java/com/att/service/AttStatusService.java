package com.att.service;

import com.att.entity.AttDaily;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttStatusFix;
import com.att.entity.AttWhitelist;
import com.att.mapper.AttDailyMapper;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttWhitelistMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 统一考勤状态计算服务（实时）
 * <p>
 * 以「规则时段 × 签到/签退」为最小统计单元，逐点给出状态与打卡时间，
 * 不再依赖 att_daily 预生成。日汇总、异常处置、仪表盘、员工自助、导出统一复用本服务，
 * 保证各处判定口径完全一致。
 * <p>
 * 统计点规则：仅 no_judge=0 且窗口已配置（签到需 in_start/in_end，签退需 out_start/out_end）才产生。
 */
@Service
public class AttStatusService {

    /** 前端下拉中"没有部门"的虚拟选项名（与日汇总/部门汇总页的归一命名一致） */
    public static final String UNASSIGNED_DEPT = "未分配部门";

    /**
     * 系统固定档案部门：不可编辑、停用或删除；人员转入即自动登记离职（status=0 + 离职日期），
     * 不再纳入打卡考勤统计范围，离职日期之前的历史考勤照常保留。
     */
    public static final String ARCHIVE_DEPT = "数据保留人员";

    private final AttRecordMapper recordMapper;
    private final AttPersonMapper personMapper;
    private final AttRuleEngine ruleEngine;
    private final AttRuleMapper ruleMapper;
    private final AttHolidayMapper holidayMapper;
    private final AttStatusFixMapper fixMapper;
    private final AttDailyMapper dailyMapper;
    private final com.att.mapper.AttUserMapper userMapper;

    /** 可选注入：二级部门筛选展开（单测直接 new 时为 null，退化为精确匹配） */
    @Autowired(required = false)
    private AttDepartmentService departmentService;

    /** 可选注入：「已修正」标记可见性统一口径（单测直接 new 时退化为原有超管隐藏逻辑） */
    @Autowired(required = false)
    private FixMarkVisibilityService fixVisibility;

    /** 可选注入：异常模式提示排除启用白名单人员（单测直接 new 时退化为不排除） */
    @Autowired(required = false)
    private AttWhitelistMapper whitelistMapper;

    public void setFixVisibility(FixMarkVisibilityService fixVisibility) {
        this.fixVisibility = fixVisibility;
    }

    public AttStatusService(AttRecordMapper recordMapper, AttPersonMapper personMapper,
                            AttRuleEngine ruleEngine, AttRuleMapper ruleMapper,
                            AttHolidayMapper holidayMapper, AttStatusFixMapper fixMapper,
                            AttDailyMapper dailyMapper, com.att.mapper.AttUserMapper userMapper) {
        this.recordMapper = recordMapper;
        this.personMapper = personMapper;
        this.ruleEngine = ruleEngine;
        this.ruleMapper = ruleMapper;
        this.holidayMapper = holidayMapper;
        this.fixMapper = fixMapper;
        this.dailyMapper = dailyMapper;
        this.userMapper = userMapper;
    }

    /**
     * 当前请求的登录角色（无请求上下文——定时任务/启动阶段——返回 null）。
     * 用于"超管修正痕迹仅超管可见"的角色过滤。
     */
    private String currentRole() {
        try {
            return (String) org.springframework.web.context.request.RequestContextHolder
                .currentRequestAttributes().getAttribute("role",
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        } catch (Exception e) {
            return null;
        }
    }

    /** 修正操作者是否超管角色（修正块低频命中，直接查库，量小无需缓存） */
    private boolean isAdminFixUser(String username) {
        if (username == null || username.isBlank()) return false;
        com.att.entity.AttUser u = userMapper.selectOne(
            new LambdaQueryWrapper<com.att.entity.AttUser>().eq(com.att.entity.AttUser::getUsername, username));
        return u != null && com.att.common.Roles.isSuperAdmin(u.getRole());
    }

    /** 单人天内的「已修正」可见性上下文：请求者看穿权限算一次，经办人判定按账号缓存 */
    private record FixHideContext(boolean viewerCanSee, Map<String, Boolean> cache) { }

    private FixHideContext fixHideContext() {
        boolean viewerCanSee = fixVisibility != null
            ? fixVisibility.canSeeHidden()
            : com.att.common.Roles.isSuperAdmin(currentRole());
        return new FixHideContext(viewerCanSee, new HashMap<>());
    }

    private boolean hideFixMark(AttStatusFix fix, FixHideContext ctx) {
        if (fixVisibility != null) return fixVisibility.shouldHide(fix, ctx.viewerCanSee(), ctx.cache());
        // 单测未注入可见性服务时保留原有超管隐藏口径
        return isAdminFixUser(fix.getFixUser()) && !ctx.viewerCanSee();
    }

    // ======================= 统计点列模型 =======================

    /**
     * 统计点列模型：取所有启用规则时段的并集（按 periodNo + 签到/签退 去重），供前端动态生成状态列
     */
    public List<Map<String, Object>> pointColumns() {
        List<AttRule> rules = ruleMapper.selectList(new LambdaQueryWrapper<AttRule>()
            .eq(AttRule::getEnabled, 1).eq(AttRule::getDeleted, 0));
        Map<String, Map<String, Object>> distinct = new LinkedHashMap<>();
        for (AttRule rule : rules) {
            for (AttRulePeriod p : ruleEngine.getRulePeriods(rule.getId())) {
                if (Integer.valueOf(1).equals(p.getNoJudge())) continue;
                if (p.getInStart() != null && p.getInEnd() != null) {
                    distinct.putIfAbsent(pointKey(p.getPeriodNo(), "IN"),
                        pointMeta(p, "IN"));
                }
                if (p.getOutStart() != null && p.getOutEnd() != null) {
                    distinct.putIfAbsent(pointKey(p.getPeriodNo(), "OUT"),
                        pointMeta(p, "OUT"));
                }
            }
        }
        List<Map<String, Object>> cols = new ArrayList<>(distinct.values());
        cols.sort(Comparator.comparing((Map<String, Object> m) -> (Integer) m.get("periodNo"))
            .thenComparing(m -> "IN".equals(m.get("kind")) ? 0 : 1));
        return cols;
    }

    private Map<String, Object> pointMeta(AttRulePeriod p, String kind) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("periodNo", p.getPeriodNo());
        m.put("kind", kind);
        m.put("name", pointName(p, kind));
        m.put("start", "IN".equals(kind) ? p.getInStart() : p.getOutStart());
        m.put("end", "IN".equals(kind) ? p.getInEnd() : p.getOutEnd());
        return m;
    }

    private String pointName(AttRulePeriod p, String kind) {
        String base = p.getPeriodName() != null ? p.getPeriodName() : ("时段" + p.getPeriodNo());
        return base + ("IN".equals(kind) ? "签到" : "下班");
    }

    private String pointKey(int periodNo, String kind) {
        return periodNo + "_" + kind;
    }

    // ======================= 区间计算（日汇总类） =======================

    /**
     * 指定日期是否处于「免考勤」区间（经领导批准不参与日常打卡考核）。
     * <p>
     * 口径：仅当 attendanceExempt=1 且日期落入 [exemptStart, exemptEnd]（任一端为空表示不限）时生效。
     * 区间是为了支持「借调/专项工作到某日自动恢复」：到期后无需手工取消，自动重新纳入考核。
     */
    public static boolean isExemptOn(AttPerson p, LocalDate d) {
        if (p == null || d == null) return false;
        if (!Integer.valueOf(1).equals(p.getAttendanceExempt())) return false;
        LocalDate start = p.getExemptStart();
        if (start != null && d.isBefore(start)) return false;
        LocalDate end = p.getExemptEnd();
        return end == null || !d.isAfter(end);
    }

    /** 免考勤生效区间文案（供记录页/员工自助标签悬停展示，含起止日期与说明） */
    public static String exemptRangeText(AttPerson p) {
        if (p == null) return "";
        String s = p.getExemptStart() == null ? "" : p.getExemptStart().toString();
        String e = p.getExemptEnd() == null ? "" : p.getExemptEnd().toString();
        if (s.isEmpty() && e.isEmpty()) return "长期（不限起止日期）";
        if (e.isEmpty()) return s + " 起（长期）";
        if (s.isEmpty()) return "至 " + e;
        return s + " 至 " + e;
    }

    /**
     * 人员在指定日期是否计入应出勤统计（按天判断在职）。
     * <ul>
     *   <li>处于免考勤区间：不计入（不产生缺卡/迟到/异常行，不拉低出勤率），但在职身份不变；</li>
     *   <li>在职（status=1）：计入；</li>
     *   <li>status=0 且登记了离职日期：离职当天（含）之前计入——历史月份报表完整，
     *       离职次日起新报表不再出现、也不产生"全天未打卡"缺勤行；</li>
     *   <li>status=0 且无离职日期（纯停用/长假暂停）：不计入任何日期（保持旧行为）。</li>
     * </ul>
     */
    public static boolean activeOnDay(AttPerson p, LocalDate d) {
        if (p == null || d == null) return false;
        if (isExemptOn(p, d)) return false;
        if (Integer.valueOf(1).equals(p.getStatus())) return true;
        LocalDate leave = p.getLeaveDate();
        return leave != null && !d.isAfter(leave);
    }

    /**
     * 按日期区间计算全量人员每日状态（跳过休息日；包含无打卡记录的缺卡人员）
     *
     * @param attNumber 可选，限定单个考勤号码（员工自助）
     */
    public List<Map<String, Object>> computeRange(LocalDate start, LocalDate end,
                                                  String department, String attNumber) {
        boolean singlePerson = attNumber != null && !attNumber.isBlank();
        List<AttPerson> persons;
        if (singlePerson) {
            // 员工自助（单人查询）：不看在职状态与软删标记。
            // 原实现只查 status=1 的在职人员，员工停用/离职后连自己的历史考勤都查不到，
            // 而离职结算、劳动仲裁恰恰需要这段记录。
            persons = personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber));
        } else {
            // 加载全部未删除人员（含离职/停用），具体某天是否计入统计由 activeOnDay 按天判断：
            // 离职日期之前的日期照常出报表（历史存档完整），之后的不再纳入
            persons = personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getDeleted, 0));
        }
        if (department != null && !department.isBlank()) {
            // 「未分配部门」是前端下拉里的虚拟选项：对应 department 为 null/空白的人员。
            // 精确 equals 匹配永远查不到它，必须翻译成"无部门"筛选。
            if (UNASSIGNED_DEPT.equals(department.trim())) {
                persons = persons.stream().filter(p ->
                    p.getDepartment() == null || p.getDepartment().isBlank()).collect(Collectors.toList());
            } else {
                // 选一级部门时自动包含其所有二级部门；二级/历史部门名精确匹配
                Set<String> names = new HashSet<>(AttDepartmentService.expandNames(departmentService, department));
                persons = persons.stream().filter(p -> names.contains(p.getDepartment())).collect(Collectors.toList());
            }
        }
        if (persons.isEmpty()) return new ArrayList<>();

        // 按天分批：每次只载入当天的打卡记录，处理完即丢弃。
        // 原实现一次查询整个区间（1年 × 200人 × 4次 ≈ 29 万行）全部驻留内存，在 512MB~1GB 堆下有 OOM 风险。
        Map<String, List<AttRecord>> byPersonDay = new HashMap<>();

        // 修正记录（含旧数据 morning/afternoon 语义兼容），key = attNumber|date|periodNo|kind
        Map<String, AttStatusFix> fixes = loadFixes(start, end);

        // 异常处置标记（att_daily.handled）
        Map<String, AttDaily> handledMap = new HashMap<>();
        for (AttDaily d : dailyMapper.selectByDateRange(start, end)) {
            handledMap.put(d.getAttNumber() + "|" + d.getDate(), d);
        }

        // 规则时段缓存
        Map<Long, List<AttRulePeriod>> periodCache = new HashMap<>();
        // 启用规则一次查出；按人按天择优在内存里完成（同一人不同日期可能命中不同作息版本）
        List<AttRule> activeRules = ruleEngine.listActive();

        List<Map<String, Object>> rows = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            boolean holiday = ruleEngine.isHoliday(d, holidayMapper);
            if (holiday) continue; // 休息日不计应出勤
            String day = d.toString();
            // 载入当天记录（键=人，值=该人当天全部打卡），当天处理完即被下一轮 clear 覆盖
            byPersonDay.clear();
            for (AttRecord r : recordMapper.selectByDateRange(d.atStartOfDay(), d.atTime(23, 59, 59))) {
                byPersonDay.computeIfAbsent(r.getAttNumber(), k -> new ArrayList<>()).add(r);
            }
            for (AttPerson p : persons) {
                // 按天判断在职：离职/停用人员只计入离职日期（含）之前的日期。
                // 单人自助查询不做此过滤——员工停用/离职后仍须能查到自己的全部历史（离职结算、劳动仲裁场景）
                if (!singlePerson && !activeOnDay(p, d)) continue;
                AttRule rule = ruleEngine.pick(activeRules, p.getDepartment(), p.getAttNumber(), d);
                List<AttRulePeriod> periods = rule == null ? Collections.emptyList()
                    : periodCache.computeIfAbsent(rule.getId(), ruleEngine::getRulePeriods);

                List<AttRecord> recs = byPersonDay.getOrDefault(p.getAttNumber(), Collections.emptyList());
                Map<String, Object> row = buildDayRow(p, d, rule, periods, recs, fixes,
                    handledMap.get(p.getAttNumber() + "|" + day), holiday);
                // 让报表能直接回答"这天按哪条规则判的"，免得排查异常时只能靠猜
                row.put("ruleName", rule == null ? null : rule.getRuleName());
                row.put("ruleId", rule == null ? null : rule.getId());
                row.put("ruleVersion", rule == null ? null : rule.getVersion());
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * 单人单日（考勤记录页用；休息日也返回 REST 状态点）
     */
    public Map<String, Object> computePersonDay(String attNumber, String personName, String department,
                                                LocalDate date, List<AttRecord> dayRecords) {
        AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getAttNumber, attNumber));
        AttRule rule = ruleEngine.resolveRule(
            person != null && person.getDepartment() != null ? person.getDepartment() : department, attNumber, date);
        List<AttRulePeriod> periods = rule == null ? Collections.emptyList()
            : ruleEngine.getRulePeriods(rule.getId());
        Map<String, AttStatusFix> fixes = loadFixes(date, date);
        AttDaily daily = dailyMapper.selectOne(new LambdaQueryWrapper<AttDaily>()
            .eq(AttDaily::getAttNumber, attNumber).eq(AttDaily::getDate, date));
        boolean holiday = ruleEngine.isHoliday(date, holidayMapper);

        Map<String, Object> row;
        if (person != null) {
            row = buildDayRow(person, date, rule, periods, dayRecords, fixes, daily, holiday);
        } else {
            // 人员表缺失时按记录数据兜底
            Map<String, Object> fallback = buildPoints(null, attNumber, personName, department, date,
                rule, periods, dayRecords, fixes, holiday);
            fallback.put("handled", daily != null && Integer.valueOf(1).equals(daily.getHandled()) ? 1 : 0);
            fallback.put("handleType", daily != null ? daily.getHandleType() : null);
            fallback.put("handleRemark", daily != null ? daily.getHandleRemark() : null);
            fallback.put("handleTime", daily != null ? daily.getHandleTime() : null);
            fallback.put("id", daily != null ? daily.getId() : null);
            row = fallback;
        }
        row.put("holiday", holiday);
        row.put("ruleName", rule == null ? null : rule.getRuleName());
        row.put("ruleVersion", rule == null ? null : rule.getVersion());
        return row;
    }

    // ======================= 核心：单人单日状态点 =======================

    private Map<String, Object> buildDayRow(AttPerson p, LocalDate date, AttRule rule, List<AttRulePeriod> periods,
                                            List<AttRecord> recs, Map<String, AttStatusFix> fixes, AttDaily daily,
                                            boolean holiday) {
        Map<String, Object> row = buildPoints(p, p.getAttNumber(), p.getName(), p.getDepartment(),
            date, rule, periods, recs, fixes, holiday);
        int handled = daily != null && Integer.valueOf(1).equals(daily.getHandled()) ? 1 : 0;
        row.put("id", daily != null ? daily.getId() : null);
        row.put("handled", handled);
        row.put("handleType", daily != null ? daily.getHandleType() : null);
        row.put("handleRemark", daily != null ? daily.getHandleRemark() : null);
        row.put("handleTime", daily != null ? daily.getHandleTime() : null);
        return row;
    }

    private Map<String, Object> buildPoints(AttPerson p, String attNumber, String personName, String department,
                                            LocalDate date, AttRule rule, List<AttRulePeriod> periods,
                                            List<AttRecord> recs, Map<String, AttStatusFix> fixes, boolean holiday) {
        return buildPoints(p, attNumber, personName, department, date, rule, periods, recs, fixes, holiday, true,
            isExemptOn(p, date));
    }

    /**
     * clockAware=false 供规则沙盘（I6）使用：沙盘对同一天反复试算，
     * "当前时刻还没到"这种实时语义会让同一组假设打卡在不同时间得到不同结果，必须关掉。
     */
    private Map<String, Object> buildPoints(AttPerson p, String attNumber, String personName, String department,
                                            LocalDate date, AttRule rule, List<AttRulePeriod> periods,
                                            List<AttRecord> recs, Map<String, AttStatusFix> fixes, boolean holiday,
                                            boolean clockAware) {
        return buildPoints(p, attNumber, personName, department, date, rule, periods, recs, fixes, holiday,
            clockAware, isExemptOn(p, date));
    }

    /** exempt=true：免考勤生效日，时段状态统一记 EXEMPT，不产生迟到/早退/缺卡 */
    private Map<String, Object> buildPoints(AttPerson p, String attNumber, String personName, String department,
                                            LocalDate date, AttRule rule, List<AttRulePeriod> periods,
                                            List<AttRecord> recs, Map<String, AttStatusFix> fixes, boolean holiday,
                                            boolean clockAware, boolean exempt) {
        FixHideContext hideCtx = fixHideContext();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("personId", p != null ? p.getId() : null);
        row.put("personName", personName);
        row.put("attNumber", attNumber);
        row.put("department", department);
        row.put("date", date);
        row.put("exemptOnDay", exempt);
        row.put("exemptRange", exempt ? exemptRangeText(p) : null);
        String exemptReason = exempt && p != null && p.getExemptReason() != null
            ? p.getExemptReason().trim() : null;
        row.put("exemptReason", exemptReason == null || exemptReason.isEmpty() ? null : exemptReason);

        // 统计点匹配必须用「实时判定」而不是入库固化的 punch_type：
        // punch_type 在打卡入库时写死，规则修订（换作息/改补匹配上限）后历史记录不会自动更新，
        // 若按固化值匹配，会把窗口外的卡（如 12 点的旧"MORNING_IN"）收进上午统计点并冤枉迟到 210 分钟。
        // 这里按 judgePunchType（与判定引擎同一口径）实时归类：同类型取最早一笔，窗口外(null)不进任何统计点。
        Map<String, AttRecord> firstByType = new HashMap<>();
        if (recs != null) {
            for (AttRecord r : recs) {
                String t = ruleEngine.judgePunchType(r.getPunchTime(), rule, periods);
                if (t == null) continue; // 窗口外/无规则可依的打卡不参与判定
                AttRecord cur = firstByType.get(t);
                if (cur == null || r.getPunchTime().isBefore(cur.getPunchTime())) firstByType.put(t, r);
            }
        }

        List<Map<String, Object>> points = new ArrayList<>();
        int late = 0, early = 0, missing = 0;
        int lateMinutes = 0, workMinutes = 0;
        List<String> statuses = new ArrayList<>();
        Map<Integer, LocalDateTime> inPunch = new HashMap<>();
        Map<Integer, LocalDateTime> outPunch = new HashMap<>();

        for (AttRulePeriod period : periods) {
            if (Integer.valueOf(1).equals(period.getNoJudge())) continue; // 免打时段不统计
            if (period.getInStart() != null && period.getInEnd() != null) {
                Map<String, Object> pt = buildPoint(attNumber, date, period, "IN", firstByType, fixes, holiday, clockAware, hideCtx, exempt);
                String s = (String) pt.get("status");
                if ("LATE".equals(s)) late++;
                else if ("EARLY".equals(s)) early++;
                else if ("MISSING".equals(s)) missing++;
                lateMinutes += pt.get("lateMinutes") == null ? 0 : ((Number) pt.get("lateMinutes")).intValue();
                if (pt.get("punchTime") != null) inPunch.put(period.getPeriodNo(), (LocalDateTime) pt.get("punchTime"));
                statuses.add((Integer) pt.get("periodNo") + "_IN|" + s);
                points.add(pt);
            }
            if (period.getOutStart() != null && period.getOutEnd() != null) {
                Map<String, Object> pt = buildPoint(attNumber, date, period, "OUT", firstByType, fixes, holiday, clockAware, hideCtx, exempt);
                String s = (String) pt.get("status");
                if ("LATE".equals(s)) late++;
                else if ("EARLY".equals(s)) early++;
                else if ("MISSING".equals(s)) missing++;
                if (pt.get("punchTime") != null) outPunch.put(period.getPeriodNo(), (LocalDateTime) pt.get("punchTime"));
                statuses.add((Integer) pt.get("periodNo") + "_OUT|" + s);
                points.add(pt);
            }
        }

        // 在岗时长：仅统计同一时段内签到与签退都齐全的部分（缺签退的时段不计，避免虚高）
        for (Map.Entry<Integer, LocalDateTime> e : inPunch.entrySet()) {
            LocalDateTime out = outPunch.get(e.getKey());
            if (out != null && e.getValue() != null && out.isAfter(e.getValue())) {
                workMinutes += (int) java.time.Duration.between(e.getValue(), out).toMinutes();
            }
        }

        // 兼容字段（聚合视图）：上午=第1时段，下午=第2时段及以后
        String morning = aggregate(statuses, 1);
        String afternoon = aggregate(statuses, 2);

        row.put("points", points);
        row.put("lateCount", late);
        row.put("earlyCount", early);
        row.put("missingCount", missing);
        row.put("lateMinutes", lateMinutes);
        row.put("workMinutes", workMinutes);
        row.put("morningStatus", morning);
        row.put("afternoonStatus", afternoon);
        row.put("abnormal", late + early + missing > 0);
        return row;
    }

    /**
     * 规则沙盘（I6）：按给定规则与假设打卡计算单人单日状态，只读、不查修正也不查处置。
     * <p>
     * 必须走与日汇总/异常页同一个 {@code buildPoints}，否则沙盘会变成"另一套判定口径"，
     * 用户按试算结果改规则后反而与报表对不上。唯一差别是关掉时钟语义（见 clockAware）。
     */
    public Map<String, Object> simulatePersonDay(AttPerson p, LocalDate date, AttRule rule,
                                                 List<AttRulePeriod> periods, List<AttRecord> recs,
                                                 boolean holiday) {
        // 规则沙盘只看规则本身：不套用人员免考勤状态，否则试算结果会被豁免身份掩盖
        Map<String, Object> row = buildPoints(p, p.getAttNumber(), p.getName(), p.getDepartment(),
            date, rule, periods, recs, null, holiday, false, false);
        row.put("ruleName", rule == null ? null : rule.getRuleName());
        row.put("ruleId", rule == null ? null : rule.getId());
        row.put("ruleVersion", rule == null ? null : rule.getVersion());
        row.put("holiday", holiday);
        return row;
    }

    private Map<String, Object> buildPoint(String attNumber, LocalDate date, AttRulePeriod period, String kind,
                                           Map<String, AttRecord> firstByType, Map<String, AttStatusFix> fixes,
                                           boolean holiday, boolean clockAware, FixHideContext hideCtx,
                                           boolean exempt) {
        Map<String, Object> pt = pointMeta(period, kind);
        String type = punchTypeName(period.getPeriodNo(), "IN".equals(kind));

        LocalDateTime punch = null;
        // 取该统计点类型下最早一笔有效打卡（员工在窗口内重复刷卡时以首次为准）；
        // firstByType 已按实时判定归类，窗口外打卡不在其中
        AttRecord first = firstByType.get(type);
        if (first != null) punch = first.getPunchTime();

        String status;
        if (exempt && !holiday) {
            // 免考勤生效日：不参与考核，统一记「免考勤」；偶有真实打卡仍保留时刻供查验，但不判迟到/早退/缺卡
            status = "EXEMPT";
        } else if (holiday) {
            status = "REST";
        } else if (punch != null) {
            status = ruleEngine.judgeStatus(punch, period, "OUT".equals(kind));
        } else {
            // 无有效打卡一律记缺卡。窗口外的打卡不参与判定，
            // 拿它推断"提前下班"既无依据又与"窗口外不采集"的口径自相矛盾。
            status = "MISSING";
        }

        // 当天尚未到达的时段：记为待打卡（不纳入迟到/缺卡/待处置）
        if (!exempt && clockAware && !holiday && punch == null && date.equals(LocalDate.now())) {
            LocalTime winEnd = "IN".equals(kind) ? period.getInEnd() : period.getOutEnd();
            if (winEnd != null && LocalTime.now().toSecondOfDay() <= winEnd.toSecondOfDay()) {
                status = "PENDING";
            }
        }

        // 人工修正：精确到 时段+方向；兼容旧 morning/afternoon 全方向修正（kind='*'）
        // 修正点携带类型（外出/开会/请假/出差/其他）与原因，前端 tooltip 展示。
        // 修正优先于打卡与判定（有请假/外出记录时以修正为准）；REST 是节假日本身无需修正，
        // PENDING（当天未到的时段）允许修正：如上午已确认下午外出，立即修正下午时段；
        // EXEMPT（免考勤生效日）无需修正，避免修正痕迹混淆豁免身份
        boolean fixed = false;
        if (!exempt && !"REST".equals(status) && fixes != null) {
            String base = attNumber + "|" + date + "|" + period.getPeriodNo() + "|";
            AttStatusFix fix = fixes.get(base + kind);
            if (fix == null) fix = fixes.get(base + "*");
            if (fix != null) {
                status = "NORMAL";
                fixed = true;
                pt.put("fixType", fix.getFixType());
                pt.put("fixRemark", fix.getRemark());
                pt.put("fixUser", fix.getFixUser());
                pt.put("fixTime", fix.getFixTime());
                // 「已修正」标记可见性统一走 FixMarkVisibilityService：
                // ① 超管经办的修正在非超管视图隐藏；② 持 fix.mark.hide 账号的记录页手工修正
                //    对未获授权的所有查看者（含 VIEWER/EMPLOYEE/无授权 MANAGER）隐藏。
                // 修正状态保持生效 NORMAL，只隐藏标记与详情；撤销接口本就仅限超管。
                if (hideFixMark(fix, hideCtx)) {
                    pt.remove("fixType");
                    pt.remove("fixRemark");
                    pt.remove("fixUser");
                    pt.remove("fixTime");
                    fixed = false;
                }
            }
        }

        // 迟到分钟数：以「签到截止 + 迟到宽限」为基线，超出多少分钟。判为 LATE 时必然大于 0。
        // 有了分钟数才能支撑「迟到 5 分钟内不扣、超过 30 分钟算半天」这类制度，光有次数做不到。
        int lateMin = 0;
        if ("LATE".equals(status) && punch != null && period.getInEnd() != null) {
            LocalTime lateLine = period.getInEnd().plusMinutes(AttRuleEngine.grace(period, true));
            long diff = java.time.Duration.between(lateLine, punch.toLocalTime()).toMinutes();
            // 判定用秒级 isAfter、分钟数用整数截断：截止后 30 秒会判 LATE 却记 0 分钟，
            // 报表出现"迟到但 0 分钟"。既然已判 LATE，分钟数至少记 1，与状态口径一致。
            lateMin = diff > 0 ? (int) diff : 1;
        }
        pt.put("status", status);
        pt.put("punchTime", punch);
        // 「是否真实打卡」布尔：非超管返回时 punchTime 会被隐去（隐私口径），
        // 出勤判断改用这个不含时刻的标记，避免前端/统计把遮蔽后的点误判成无打卡。
        pt.put("punched", punch != null);
        pt.put("fixed", fixed);
        pt.put("lateMinutes", lateMin);
        return pt;
    }

    private String aggregate(List<String> statuses, int minPeriodNo) {
        String result = null;
        for (String item : statuses) {
            String[] parts = item.split("\\|");
            int periodNo = Integer.parseInt(parts[0].split("_")[0]);
            if (periodNo < minPeriodNo || (minPeriodNo == 1 && periodNo != 1)) continue;
            String s = parts[1];
            if ("REST".equals(s)) { result = "REST"; continue; }
            if ("PENDING".equals(s)) { if (result == null) result = "PENDING"; continue; }
            if (isAbnormal(s)) {
                if (result == null || !isAbnormal(result)) result = s;
            } else if (result == null) {
                result = s;
            }
        }
        return result;
    }

    private boolean isAbnormal(String s) {
        return "LATE".equals(s) || "EARLY".equals(s) || "MISSING".equals(s);
    }

    private String punchTypeName(int periodNo, boolean isIn) {
        if (periodNo == 1) return isIn ? "MORNING_IN" : "MORNING_OUT";
        return isIn ? "AFTERNOON_IN" : "AFTERNOON_OUT";
    }

    // ======================= 修正键集合 =======================

    /**
     * 修正记录：key = attNumber|date|periodNo|kind；旧数据 period=morning → (1,*)，afternoon → (2,*)
     * 返回 Map 以便状态点携带修正类型与原因（前端 tooltip 展示）
     */
    private Map<String, AttStatusFix> loadFixes(LocalDate start, LocalDate end) {
        List<String> dates = new ArrayList<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) dates.add(d.toString());
        Map<String, AttStatusFix> map = new HashMap<>();
        for (AttStatusFix f : fixMapper.selectByDates(dates)) {
            int periodNo = f.getPeriodNo() != null ? f.getPeriodNo()
                : ("afternoon".equals(f.getPeriod()) ? 2 : 1);
            String kind = f.getKind() != null && !f.getKind().isBlank() ? f.getKind()
                : ("morning".equals(f.getPeriod()) || "afternoon".equals(f.getPeriod()) ? "*" : "*");
            map.put(f.getAttNumber() + "|" + f.getDate() + "|" + periodNo + "|" + kind, f);
        }
        return map;
    }

    // ======================= 汇总统计（仪表盘） =======================

    public Map<String, Object> dashboardStats(LocalDate date) {
        List<Map<String, Object>> rows = computeRange(date, date, null, null);
        int total = rows.size(), late = 0, early = 0, missing = 0, normal = 0, pending = 0, attended = 0;
        for (Map<String, Object> r : rows) {
            if (((Number) r.get("lateCount")).intValue() > 0) late++;
            if (((Number) r.get("earlyCount")).intValue() > 0) early++;
            if (((Number) r.get("missingCount")).intValue() > 0) missing++;
            boolean abnormal = Boolean.TRUE.equals(r.get("abnormal"));
            if (!abnormal) normal++;
            if (abnormal && !Integer.valueOf(1).equals(r.get("handled"))) pending++;
            if (hasAnyPunch(r)) attended++;
        }
        int absent = Math.max(0, total - attended);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("date", date.toString());
        stats.put("pendingExceptions", pending);
        stats.put("total", total);
        stats.put("attended", attended);
        stats.put("absent", absent);
        stats.put("normal", normal);
        stats.put("late", late);
        stats.put("early", early);
        stats.put("missing", missing);
        // 出勤率 = 当天有任意打卡的人数 / 应出勤人数。
        // 原实现是 (总数-有缺卡人数)/总数，等于"无缺卡率"：缺 1 个卡与全天没来同等计为缺勤，会明显偏低。
        // 迟到仍属"出勤"，只是异常。
        stats.put("attendanceRate", total > 0
            ? String.format("%.1f%%", (double) attended / total * 100) : "0%");
        // 全勤率 = 无任何异常的人数 / 应出勤人数，供管理者参考
        stats.put("fullAttendanceRate", total > 0
            ? String.format("%.1f%%", (double) normal / total * 100) : "0%");
        return stats;
    }

    /**
     * 当天是否至少有一条真实打卡（任一统计点带 punchTime）。
     * <p>
     * 这是「出勤」的<b>唯一</b>判定口径，日汇总、看板、部门汇总都必须调它。
     * 曾经部门汇总另写了一套 {@code (total-missing)/total}（"无缺卡率"），
     * 结果同一批数据两处数字对不上、最多差 71 个百分点 —— 口径不允许有第二份实现。
     */
    public boolean hasAnyPunch(Map<String, Object> row) {
        Object pts = row.get("points");
        if (!(pts instanceof List<?> list)) return false;
        for (Object o : list) {
            if (o instanceof Map<?, ?> pm && pm.get("punchTime") != null) return true;
        }
        return false;
    }

    /**
     * 隐私裁剪（非超管视图）：统计点不下发精确打卡时刻。
     * <p>
     * 与考勤记录页「打卡明细仅超管可见」同一口径，日汇总/异常/看板/接口导出一并隐藏，
     * 避免从日汇总接口 F12 或导出文件拿到打卡时刻反推白名单随机时段。
     * <b>只做展示层裁剪</b>：必须在 hasAnyPunch、部门汇总等统计完成之后再调用，
     * 否则 punchTime 为 null 会把出勤判定带偏；点的状态、迟到分钟数、修正标记保持原样，
     * 是否真实打卡改看 {@code punched} 布尔。
     */
    @SuppressWarnings("unchecked")
    public static List<Object> maskPoints(Object points) {
        if (!(points instanceof List<?> list)) return new ArrayList<>();
        List<Object> copy = new ArrayList<>(list.size());
        for (Object o : list) {
            if (o instanceof Map<?, ?> pm) {
                Map<String, Object> np = new LinkedHashMap<>((Map<String, Object>) pm);
                np.put("punchTime", null);
                copy.add(np);
            } else {
                copy.add(o);
            }
        }
        return copy;
    }

    /** 隐私裁剪（非超管视图）：把行列表里每个统计点的 punchTime 置空（不改原行结构以外的判定字段） */
    public static void maskPunchTimes(List<Map<String, Object>> rows) {
        if (rows == null) return;
        for (Map<String, Object> row : rows) {
            if (row == null) continue;
            row.put("points", maskPoints(row.get("points")));
        }
    }

    /**
     * 异常模式分析（近 30 天）：个人连续迟到/频繁缺卡 + 部门聚集 + 固定周几 + 规则健康度 + 设备漏采。
     * <p>
     * 判定口径与阈值集中在 {@link AttPatternAnalyzer}（纯函数，可单测）；
     * 这里只负责取数：区间行复用 computeRange（与日汇总/异常页同一份实时判定），
     * 设备侧只取「日期×机器」聚合（不把 30 天原始记录全读进内存）。
     * 启用白名单人员视同出勤，在交给分析器前剔除，避免其因白名单卡片未补齐而被误报为个人/部门异常。
     */
    public List<Map<String, Object>> analyzePatterns(LocalDate endDate) {
        LocalDate start = endDate.minusDays(29);
        List<Map<String, Object>> rows = computeRange(start, endDate, null, null);
        Set<LocalDate> workdays = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            if (r.get("date") instanceof LocalDate d) workdays.add(d);
        }
        List<Map<String, Object>> machineStats = Collections.emptyList();
        if (!workdays.isEmpty()) {
            machineStats = recordMapper.selectMachineDayStats(
                start.atStartOfDay().format(DB_TS), endDate.atTime(23, 59, 59).format(DB_TS));
        }
        Set<String> whitelist = new HashSet<>();
        if (whitelistMapper != null) {
            for (AttWhitelist w : whitelistMapper.selectList(new LambdaQueryWrapper<AttWhitelist>()
                    .eq(AttWhitelist::getEnabled, 1))) {
                if (w.getAttNumber() != null && !w.getAttNumber().isBlank()) {
                    whitelist.add(w.getAttNumber().trim());
                }
            }
        }
        return AttPatternAnalyzer.analyze(rows, machineStats, workdays, whitelist);
    }

    /** 库内时间列的文本格式（att_record.punch_time 为 "yyyy-MM-dd HH:mm:ss"） */
    private static final java.time.format.DateTimeFormatter DB_TS =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
}

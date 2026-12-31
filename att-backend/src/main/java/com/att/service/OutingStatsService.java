package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttStatusFix;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttStatusFixMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 外出频率统计服务：复用 {@link OutingStatsCalculator} 纯函数，
 * 负责装载核销明细、应用「修正痕隐藏」口径、计算工作日与在职人数分母。
 */
@Service
public class OutingStatsService {

    /** 默认统计类型：请假单列，不混入外出频率 */
    public static final Set<String> DEFAULT_TYPES = Set.of("外出", "出差", "开会");

    private final AttStatusFixMapper fixMapper;
    private final AttPersonMapper personMapper;
    private final AttHolidayMapper holidayMapper;
    private final AttRuleEngine ruleEngine;
    private final AttStatusService statusService;
    private final FixMarkVisibilityService fixVisibility;
    private final AttDepartmentService departmentService;

    public OutingStatsService(AttStatusFixMapper fixMapper, AttPersonMapper personMapper,
                              AttHolidayMapper holidayMapper, AttRuleEngine ruleEngine,
                              AttStatusService statusService, FixMarkVisibilityService fixVisibility,
                              AttDepartmentService departmentService) {
        this.fixMapper = fixMapper;
        this.personMapper = personMapper;
        this.holidayMapper = holidayMapper;
        this.ruleEngine = ruleEngine;
        this.statusService = statusService;
        this.fixVisibility = fixVisibility;
        this.departmentService = departmentService;
    }

    /**
     * 计算外出统计。
     *
     * @param viewerCanSee 由 {@link FixMarkVisibilityService#canSeeHidden()} 判定，决定个人排行是否可见
     */
    public Map<String, Object> compute(LocalDate start, LocalDate end, String typesParam,
                                       boolean includeLeave, String department, int threshold,
                                       boolean viewerCanSee) {
        if (start == null) start = end.minusDays(29);
        if (end == null) end = LocalDate.now();
        if (end.isBefore(start)) {
            LocalDate t = start; start = end; end = t;
        }
        if (ChronoUnit.DAYS.between(start, end) > 366) {
            throw new IllegalArgumentException("统计区间不能超过 366 天");
        }
        if (threshold < 1) threshold = 3;

        Set<String> types;
        if (typesParam != null && !typesParam.isBlank()) {
            types = Arrays.stream(typesParam.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
        } else {
            types = new LinkedHashSet<>(DEFAULT_TYPES);
            if (includeLeave) types.add("请假");
        }

        // 1) 核销明细：按业务日期过滤，应用与 /api/fix/list 完全一致的隐藏规则。
        //    按 id 升序保证确定性顺序：OutingStatsCalculator 用 putIfAbsent 按
        //    (人, 日期, 时段) 去重，同槽多条不同 fixType 时「最早写入的一条生效」稳定可复现。
        List<AttStatusFix> raw = fixMapper.selectList(
            new LambdaQueryWrapper<AttStatusFix>()
                .ge(AttStatusFix::getDate, start.toString())
                .le(AttStatusFix::getDate, end.toString())
                .in(AttStatusFix::getFixType, types)
                .ne(AttStatusFix::getOrigin, AttStatusFix.ORIGIN_EXCEPTION_HANDLE)
                .orderByAsc(AttStatusFix::getId));
        Map<String, Boolean> hideCache = new HashMap<>();
        List<OutingStatsCalculator.FixRow> rows = new ArrayList<>();
        for (AttStatusFix f : raw) {
            if (fixVisibility.shouldHide(f, viewerCanSee, hideCache)) continue;
            rows.add(new OutingStatsCalculator.FixRow(f.getAttNumber(), f.getDate(), f.getPeriodNo(),
                f.getPeriod(), f.getFixType(), f.getRemark()));
        }

        // 2) 人员姓名/部门映射（含已删除/离职，保证历史外出可归属）
        Map<String, String> nameByAtt = new HashMap<>();
        Map<String, String> deptByAtt = new HashMap<>();
        Map<String, Integer> activeCountByDept = new LinkedHashMap<>();
        Set<String> activeAtt = new HashSet<>();
        for (AttPerson p : personMapper.selectList(null)) {
            if (p.getAttNumber() == null || p.getAttNumber().isBlank()) continue;
            nameByAtt.put(p.getAttNumber(), p.getName() == null ? "" : p.getName());
            deptByAtt.put(p.getAttNumber(), OutingStatsCalculator.normalizeDept(p.getDepartment()));
            if (!Integer.valueOf(1).equals(p.getDeleted()) && Integer.valueOf(1).equals(p.getStatus())) {
                String dept = OutingStatsCalculator.normalizeDept(p.getDepartment());
                activeCountByDept.merge(dept, 1, Integer::sum);
                activeAtt.add(p.getAttNumber());
            }
        }

        // 3) 部门筛选展开（选一级部门含其下二级）
        String deptFilter = null;
        if (department != null && !department.isBlank()) {
            deptFilter = String.join(",", AttDepartmentService.expandNames(departmentService, department.trim()));
        }

        // 4) 工作日集合（排除周末与节假日，纳入调休补班）
        Set<LocalDate> workdays = new HashSet<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (!ruleEngine.isHoliday(d, holidayMapper)) workdays.add(d);
        }

        // 5) 每日时段数（当前启用统计点去重）
        Set<Integer> periodNos = new HashSet<>();
        for (Map<String, Object> p : statusService.pointColumns()) {
            Object pn = p.get("periodNo");
            if (pn instanceof Integer i && i > 0) periodNos.add(i);
        }
        int periodsPerDay = Math.max(1, periodNos.size());

        return OutingStatsCalculator.compute(rows, nameByAtt, deptByAtt, activeCountByDept, activeAtt,
            workdays, periodsPerDay, start, end, types, deptFilter, threshold, viewerCanSee);
    }
}

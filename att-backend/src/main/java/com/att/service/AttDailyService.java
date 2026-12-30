package com.att.service;

import com.att.dto.HandleDTO;
import com.att.entity.AttDaily;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttStatusFix;
import com.att.mapper.AttDailyMapper;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 考勤日汇总：改为实时计算（att_status_fix 修正 + att_daily 仅保留异常处置标记）
 * 状态口径统一由 AttStatusService 提供，与考勤记录页完全一致。
 */
@Service
public class AttDailyService {

    private static final Logger log = LoggerFactory.getLogger(AttDailyService.class);

    private final AttDailyMapper dailyMapper;
    private final AttRecordMapper recordMapper;
    private final AttPersonMapper personMapper;
    private final AttRuleEngine ruleEngine;
    private final AttRuleMapper ruleMapper;
    private final AttRulePeriodMapper periodMapper;
    private final AttHolidayMapper holidayMapper;
    private final AttStatusFixMapper statusFixMapper;
    private final AttStatusService statusService;

    /** 可选注入：二级部门筛选展开（单测直接 new 时为 null，退化为精确匹配） */
    @Autowired(required = false)
    private AttDepartmentService departmentService;

    public AttDailyService(AttDailyMapper dailyMapper, AttRecordMapper recordMapper,
                           AttPersonMapper personMapper, AttRuleEngine ruleEngine,
                           AttRuleMapper ruleMapper, AttRulePeriodMapper periodMapper,
                           AttHolidayMapper holidayMapper, AttStatusFixMapper statusFixMapper,
                           AttStatusService statusService) {
        this.dailyMapper = dailyMapper;
        this.recordMapper = recordMapper;
        this.personMapper = personMapper;
        this.ruleEngine = ruleEngine;
        this.ruleMapper = ruleMapper;
        this.periodMapper = periodMapper;
        this.holidayMapper = holidayMapper;
        this.statusFixMapper = statusFixMapper;
        this.statusService = statusService;
    }

    // ======================= 实时查询 =======================

    public List<Map<String, Object>> listByDate(LocalDate date, String department) {
        return statusService.computeRange(date, date, department, null);
    }

    public List<Map<String, Object>> listByDateRange(LocalDate start, LocalDate end, String department) {
        return statusService.computeRange(start, end, department, null);
    }

    public List<Map<String, Object>> listByPerson(String attNumber, LocalDate start, LocalDate end) {
        return statusService.computeRange(start, end, null, attNumber);
    }

    public Map<String, Object> dashboard(LocalDate date) {
        return statusService.dashboardStats(date);
    }

    public List<Map<String, Object>> analyzePatterns(LocalDate endDate) {
        return statusService.analyzePatterns(endDate);
    }

    /**
     * 分页查询（实时计算后在内存分页；单日行数≈在职人数，量级很小）
     */
    public Page<Map<String, Object>> page(int pageNum, int size, String date, String department,
                                          String status, Integer handled) {
        int p = Math.max(pageNum, 1);
        int s = Math.min(Math.max(size, 1), 500);
        LocalDate d = date != null && !date.isBlank() ? LocalDate.parse(date) : LocalDate.now();
        List<Map<String, Object>> rows = statusService.computeRange(d, d, department, null);

        // 异常类型筛选：任意统计点命中即为异常行
        if (status != null && !status.isBlank()) {
            rows.removeIf(r -> !hasPointStatus(r, status));
        }
        if (handled != null) {
            rows.removeIf(r -> {
                boolean isHandled = Integer.valueOf(1).equals(r.get("handled"));
                return handled == 1 ? !isHandled : isHandled;
            });
            // 未处置视图只应出现真正异常的行（abnormal）：不选异常类型时，
            // 正常考勤的人员也会被"未处置"条件放进来，异常考勤页就混入了正常行
            if (handled == 0 && (status == null || status.isBlank())) {
                rows.removeIf(r -> !Boolean.TRUE.equals(r.get("abnormal")));
            }
        }

        int total = rows.size();
        int from = Math.max(0, (p - 1) * s);
        int to = Math.min(total, from + s);
        List<Map<String, Object>> pageRows = from >= total ? new ArrayList<>() : rows.subList(from, to);

        Page<Map<String, Object>> result = new Page<>(p, s, total);
        result.setRecords(new ArrayList<>(pageRows));
        return result;
    }

    private boolean hasPointStatus(Map<String, Object> row, String status) {
        List<?> points = (List<?>) row.get("points");
        if (points == null) return false;
        for (Object o : points) {
            @SuppressWarnings("unchecked")
            Map<String, Object> pt = (Map<String, Object>) o;
            // 忽略大小写：前端路由参数可能传 late/LATE 两种形式，精确比较会导致筛选恒为空
            if (status.equalsIgnoreCase(String.valueOf(pt.get("status")))) return true;
        }
        return false;
    }

    /**
     * 部门维度的实时汇总
     */
    public List<Map<String, Object>> summaryByDepartment(LocalDate start, LocalDate end, String department) {
        // department 传给 computeRange 能减少计算量；但「未分配部门」需在归一后的名字上过滤，
        // 统一在聚合阶段按归一部门过滤（archivedOnly 两个固定组名也会被自然排除）。
        boolean filterUnassigned = department != null && !department.isBlank()
            && AttStatusService.UNASSIGNED_DEPT.equals(department.trim());
        boolean hasDeptFilter = department != null && !department.isBlank();
        Set<String> deptNames = hasDeptFilter
            ? new HashSet<>(AttDepartmentService.expandNames(departmentService, department)) : Set.of();
        List<Map<String, Object>> rows = statusService.computeRange(start, end,
            hasDeptFilter && !filterUnassigned ? department : null, null);
        Map<String, int[]> agg = new LinkedHashMap<>(); // dept -> {total, late, early, missing, attended}
        for (Map<String, Object> r : rows) {
            // 部门为空串/空白与 null 同为「没有部门」：不归一化会在报表里出现一个名字为空的行，
            // 用户看不懂、也没法点筛选。历史数据里有 department='' 的人员，属于真实场景。
            String dept = r.get("department") == null ? "" : String.valueOf(r.get("department")).trim();
            if (dept.isEmpty()) dept = "未分配部门";
            // 部门筛选：按归一后的部门名过滤（覆盖"未分配部门"虚拟名；选一级时含其下二级）
            if (hasDeptFilter && !deptNames.contains(dept)) continue;
            int[] v = agg.computeIfAbsent(dept, k -> new int[5]);
            v[0]++;
            if (((Number) r.get("lateCount")).intValue() > 0) v[1]++;
            if (((Number) r.get("earlyCount")).intValue() > 0) v[2]++;
            if (((Number) r.get("missingCount")).intValue() > 0) v[3]++;
            if (statusService.hasAnyPunch(r)) v[4]++;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, int[]> e : agg.entrySet()) {
            int[] v = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("department", e.getKey());
            m.put("total", v[0]);
            m.put("attended", v[4]);
            m.put("late", v[1]);
            m.put("early", v[2]);
            m.put("missing", v[3]);
            // 出勤率必须与日汇总同口径：当天有任意打卡的人天 / 应出勤人天。
            // 原实现是 (total-missing)/total，等于"无缺卡率"：缺 1 次卡与全天没来同等计为缺勤，
            // 与小计、看板都对不上（实测 14/31 个部门不一致，最大差 71.4pp）。
            // 迟到仍属出勤，只是异常 —— 异常严重程度看 late/missing 列，不混进出勤率。
            m.put("attendanceRate", v[0] > 0 ? String.format("%.1f%%", (double) v[4] / v[0] * 100) : "0%");
            m.put("archivedOnly", false);
            out.add(m);
        }

        // ===== 已删除人员的历史打卡 =====
        // 记录页保留已删人员的打卡（历史存档不该被删），但他们已不在 att_person.deleted=0 的统计口径里，
        // 部门汇总自然不含 —— 于是"记录页有 N 条、汇总里 0 人天"，看起来像数据错了。
        // 这里把差额单列一组并标明不计入出勤率：矛盾变成可解释的说明，历史出勤率也不会因为删了人而变。
        Set<String> deletedNums = new HashSet<>();
        for (AttPerson p : personMapper.selectList(
                new LambdaQueryWrapper<AttPerson>().eq(AttPerson::getDeleted, 1))) {
            if (p.getAttNumber() != null) deletedNums.add(p.getAttNumber());
        }
        Set<String> deletedKeys = new HashSet<>();
        Set<String> unarchivedKeys = new HashSet<>();
        for (Map<String, Object> x : recordMapper.selectUnarchivedPersonDays(
                start.atStartOfDay(), end.atTime(23, 59, 59))) {
            Object numObj = x.get("attNumber"), dayObj = x.get("day");
            if (numObj == null || dayObj == null) continue;
            LocalDate d;
            try {
                d = LocalDate.parse(String.valueOf(dayObj).substring(0, 10));
            } catch (RuntimeException ignore) {
                continue; // 日期格式异常的行不计入，不影响其余统计
            }
            if (ruleEngine.isHoliday(d, holidayMapper)) continue; // 休息日不计应出勤
            String key = numObj + "|" + d;
            if (deletedNums.contains(String.valueOf(numObj))) deletedKeys.add(key);
            else unarchivedKeys.add(key);
        }
        // 存档组不属于任何具体部门：按部门筛选时跳过（选了某部门却看到"已删除人员"会读不懂）
        if (!hasDeptFilter) {
            appendArchivedGroup(out, "已删除人员", deletedKeys,
                "人员档案已删除，历史打卡保留；不计入出勤率");
            appendArchivedGroup(out, "无档案遗留打卡", unarchivedKeys,
                "考勤号已无任何人员档案（历史遗留），不计入出勤率");
        }
        return out;
    }

    /**
     * 追加"仅历史存档"分组：只有实际打卡的人天数，不臆造迟到/缺卡，出勤率留空由前端显示为「—」。
     * 这类人员已无档案，也就没有规则可依，推算迟到/缺卡只会造出假数字。
     */
    private void appendArchivedGroup(List<Map<String, Object>> out, String name, Set<String> keys, String note) {
        if (keys.isEmpty()) return;
        Set<String> persons = new HashSet<>();
        for (String k : keys) persons.add(k.substring(0, k.lastIndexOf('|')));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("department", name);
        m.put("total", keys.size());
        m.put("late", 0);
        m.put("early", 0);
        m.put("missing", 0);
        m.put("attendanceRate", null);
        m.put("archivedOnly", true);
        m.put("personCount", persons.size());
        m.put("note", note);
        out.add(m);
    }

    // ======================= 异常处置 =======================

    /**
     * 异常处置：补卡/免责 → 按统计点写入修正记录；确认异常 → 仅标记已处置
     */
    @Transactional
    public boolean handleDaily(HandleDTO dto, String fixUser) {
        String attNumber = dto.getAttNumber();
        String date = dto.getDate();
        AttDaily daily = null;
        if (dto.getId() != null) {
            daily = dailyMapper.selectById(dto.getId());
            if (daily != null) {
                attNumber = daily.getAttNumber();
                date = daily.getDate() != null ? daily.getDate().toString() : date;
            }
        }
        if (attNumber == null || date == null) return false;

        String type = dto.getType() == null ? "CONFIRM" : dto.getType();
        // 本次处置的引用号：写进每条修正记录与处置标记，撤销时按它精确回滚
        // （不能用「该人该天的全部修正」回滚——请假/外出的手工修正也落同一张表，会被误删）
        String handleRef = newHandleRef();
        if ("CORRECT".equals(type) || "EXEMPT".equals(type)) {
            List<HandleDTO.Point> points = new ArrayList<>();
            if (dto.getPoints() != null) {
                points.addAll(dto.getPoints());
            } else {
                // 兼容旧调用：fixMorning → 时段1全部方向；fixAfternoon → 时段2及以后全部方向
                if (Boolean.TRUE.equals(dto.getFixMorning())) {
                    HandleDTO.Point p = new HandleDTO.Point();
                    p.setPeriodNo(1); p.setKind("*");
                    points.add(p);
                }
                if (Boolean.TRUE.equals(dto.getFixAfternoon())) {
                    AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                        .eq(AttPerson::getAttNumber, attNumber));
                    AttRule rule = ruleEngine.resolveRule(person != null ? person.getDepartment() : null, attNumber,
                        java.time.LocalDate.parse(date));
                    List<AttRulePeriod> periods = rule == null ? Collections.emptyList()
                        : ruleEngine.getRulePeriods(rule.getId());
                    Set<Integer> nos = new TreeSet<>();
                    for (AttRulePeriod p : periods) {
                        if (Integer.valueOf(1).equals(p.getNoJudge())) continue;
                        if (p.getPeriodNo() != null && p.getPeriodNo() > 1) nos.add(p.getPeriodNo());
                    }
                    if (nos.isEmpty()) nos.add(2);
                    for (Integer no : nos) {
                        HandleDTO.Point p = new HandleDTO.Point();
                        p.setPeriodNo(no); p.setKind("*");
                        points.add(p);
                    }
                }
            }
            for (HandleDTO.Point p : points) {
                if (p.getPeriodNo() == null || p.getPeriodNo() <= 0) continue;
                final int pn = p.getPeriodNo();
                boolean validPoint = statusService.pointColumns().stream()
                    .anyMatch(m -> ((Integer) m.get("periodNo")) == pn);
                if (!validPoint) continue; // 时段号不在当前规则内，跳过
                String kind = p.getKind() == null || p.getKind().isBlank() ? "*" : p.getKind().toUpperCase();
                String periodKey = p.getPeriodNo() + "_" + kind;
                AttStatusFix existing = statusFixMapper.selectOne(new LambdaQueryWrapper<AttStatusFix>()
                    .eq(AttStatusFix::getAttNumber, attNumber)
                    .eq(AttStatusFix::getDate, date)
                    .eq(AttStatusFix::getPeriod, periodKey));
                if (existing != null) continue;
                AttStatusFix fix = new AttStatusFix();
                fix.setAttNumber(attNumber);
                fix.setDate(date);
                fix.setPeriod(periodKey);
                fix.setPeriodNo(p.getPeriodNo());
                fix.setKind(kind);
                fix.setFixUser(fixUser);
                fix.setRemark(dto.getRemark());
                fix.setHandleRef(handleRef);
                fix.setOrigin(AttStatusFix.ORIGIN_EXCEPTION_HANDLE);
                try { statusFixMapper.insert(fix); } catch (Exception ignored) { /* 并发重复 */ }
            }
        }

        // 标记已处置（att_daily 仅作处置标记载体）
        AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getAttNumber, attNumber));
        if (daily == null) {
            daily = dailyMapper.selectOne(new LambdaQueryWrapper<AttDaily>()
                .eq(AttDaily::getAttNumber, attNumber).eq(AttDaily::getDate, date));
        }
        if (daily == null) {
            daily = new AttDaily();
            daily.setPersonId(person != null ? person.getId() : 0L);
            daily.setPersonName(person != null ? person.getName() : attNumber);
            daily.setAttNumber(attNumber);
            daily.setDepartment(person != null ? person.getDepartment() : null);
            daily.setDate(LocalDate.parse(date));
            daily.setCreateTime(LocalDateTime.now());
            daily.setHandled(1);
            daily.setHandleType(type);
            daily.setHandleRemark(dto.getRemark());
            daily.setHandleTime(LocalDateTime.now());
            daily.setHandleRef(handleRef);
            try { dailyMapper.insert(daily); } catch (Exception e) {
                log.warn("处置标记写入冲突: {}", e.getMessage());
                return true;
            }
            return true;
        }
        daily.setHandled(1);
        daily.setHandleType(type);
        daily.setHandleRemark(dto.getRemark());
        daily.setHandleTime(LocalDateTime.now());
        daily.setHandleRef(handleRef);
        dailyMapper.updateById(daily);
        return true;
    }

    /**
     * 撤销处置：恢复为待处置，并按引用号回滚本次处置写入的修正记录。
     * <p>
     * 为什么不能只清 {@code handled}：补卡/免责是靠 att_status_fix 生效的，
     * 只清标记会出现"显示待处置但状态已经是正常"的自相矛盾。也不能按「该人该天」整片删除——
     * 请假/外出的手工修正落在同一张表，会连带删掉真实业务数据，故用 handle_ref 精确对应。
     * <p>
     * 升级前写入的旧处置没有引用号：只能清标记，返回 legacy=true 由前端提示
     * "修正记录需在考勤记录页撤销"，不做危险的模糊删除。
     */
    @Transactional
    public Map<String, Object> unhandleDaily(Long id, String attNumber, String date, String reason) {
        AttDaily daily = null;
        if (id != null) daily = dailyMapper.selectById(id);
        if (daily == null && attNumber != null && date != null && !date.isBlank()) {
            daily = dailyMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttDaily>()
                .eq(AttDaily::getAttNumber, attNumber)
                .eq(AttDaily::getDate, LocalDate.parse(date)));
        }
        if (daily == null) return unhandleResult(false, "该记录不存在或从未处置", 0, false, null, null, null);
        if (!Integer.valueOf(1).equals(daily.getHandled())) {
            return unhandleResult(false, "该记录当前不是已处置状态", 0, false, null, null, null);
        }

        String type = daily.getHandleType();
        String ref = daily.getHandleRef();
        int reverted = 0;
        boolean legacy = false;
        if ("CORRECT".equals(type) || "EXEMPT".equals(type)) {
            if (ref == null || ref.isBlank()) {
                legacy = true;
            } else {
                reverted = statusFixMapper.delete(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttStatusFix>()
                        .eq(AttStatusFix::getHandleRef, ref));
            }
        }

        // 必须显式 set null：updateById 会跳过 null，handle_type/remark/time 会残留上一次处置
        dailyMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttDaily>()
            .eq(AttDaily::getId, daily.getId())
            .set(AttDaily::getHandled, 0)
            .set(AttDaily::getHandleType, null)
            .set(AttDaily::getHandleRemark, null)
            .set(AttDaily::getHandleTime, null)
            .set(AttDaily::getHandleRef, null));

        log.info("撤销异常处置: {} {} 原方式={} 回滚修正={} 原因={}",
            daily.getAttNumber(), daily.getDate(), type, reverted, reason);
        Map<String, Object> r = unhandleResult(true, "已撤销处置", reverted, legacy,
            daily.getAttNumber(), daily.getDate() != null ? daily.getDate().toString() : date, type);
        r.put("previousRemark", daily.getHandleRemark());
        r.put("previousTime", daily.getHandleTime());
        return r;
    }

    private static String newHandleRef() {
        return "H" + System.currentTimeMillis() + "-"
            + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextInt(0x10000));
    }

    private static Map<String, Object> unhandleResult(boolean ok, String message, int reverted,
                                                      boolean legacy, String attNumber, String date, String type) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", ok);
        r.put("message", message);
        r.put("revertedFixes", reverted);
        r.put("legacy", legacy);
        r.put("attNumber", attNumber);
        r.put("date", date);
        r.put("previousType", type);
        return r;
    }

    // ======================= 旧版快照生成（保留兼容，仅写处置标记载体） =======================

    /**
     * 历史快照生成（兼容旧接口，不再参与状态展示；状态一律实时计算）
     *
     * @return 本次写入/更新的日汇总行数（节假日返回 0）
     */
    @Transactional
    public int generateDailySummary(LocalDate date) {
        if (ruleEngine.isHoliday(date, holidayMapper)) return 0;
        List<AttRecord> records = recordMapper.selectByDateRange(date.atStartOfDay(), date.atTime(23, 59, 59));
        Map<String, List<AttRecord>> byPerson = new HashMap<>();
        for (AttRecord r : records) {
            byPerson.computeIfAbsent(r.getAttNumber(), k -> new ArrayList<>()).add(r);
        }
        int written = 0;
        for (Map.Entry<String, List<AttRecord>> entry : byPerson.entrySet()) {
            String attNumber = entry.getKey();
            AttPerson person = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber));
            if (person == null) continue;
            AttDaily existing = dailyMapper.selectOne(new LambdaQueryWrapper<AttDaily>()
                .eq(AttDaily::getPersonId, person.getId()).eq(AttDaily::getDate, date));
            if (existing != null && Integer.valueOf(1).equals(existing.getHandled())) continue;

            Map<String, Object> row = statusService.computePersonDay(attNumber, person.getName(),
                person.getDepartment(), date, entry.getValue());
            AttDaily daily = existing != null ? existing : new AttDaily();
            if (existing == null) {
                daily.setPersonId(person.getId());
                daily.setPersonName(person.getName());
                daily.setAttNumber(attNumber);
                daily.setDepartment(person.getDepartment());
                daily.setDate(date);
                daily.setCreateTime(LocalDateTime.now());
            }
            daily.setMorningStatus((String) row.get("morningStatus"));
            daily.setAfternoonStatus((String) row.get("afternoonStatus"));
            daily.setLateCount((Integer) row.get("lateCount"));
            daily.setEarlyCount((Integer) row.get("earlyCount"));
            daily.setMissingCount((Integer) row.get("missingCount"));
            if (daily.getId() == null) dailyMapper.insert(daily);
            else dailyMapper.updateById(daily);
            written++;
        }
        return written;
    }

    /**
     * 启动补偿：找出最近 days 天（不含今天）中「有打卡记录但没有日汇总快照」的非节假日并补算。
     *
     * <p>背景：日终汇总只在每日 00:05 触发一次，若那一刻服务未启动/正在重启/异常退出，
     * 该日期的汇总会一直缺失且页面无感知（汇总页按实时口径计算，但快照与处置标记依赖该表）。
     * 启动时自动补算，幂等：已有快照的日期跳过，generateDailySummary 自身也会跳过已处置行。
     * 上限 29 天：启动时数据库初始化会清理 30 天前未处置快照，更早的补算没有意义。
     *
     * @return 本次补算的日期列表（升序）
     */
    public List<LocalDate> catchUpMissingDaily(int days) {
        List<LocalDate> fixed = new ArrayList<>();
        if (days <= 0) return fixed;
        LocalDate today = LocalDate.now();
        int window = Math.min(days, 29);
        for (int i = window; i >= 1; i--) {
            LocalDate d = today.minusDays(i);
            try {
                if (ruleEngine.isHoliday(d, holidayMapper)) continue;
                List<AttRecord> recs = recordMapper.selectByDateRange(d.atStartOfDay(), d.atTime(23, 59, 59));
                if (recs == null || recs.isEmpty()) continue;
                Long existing = dailyMapper.selectCount(new LambdaQueryWrapper<AttDaily>().eq(AttDaily::getDate, d));
                if (existing != null && existing > 0) continue;
                generateDailySummary(d);
                fixed.add(d);
            } catch (Exception e) {
                log.error("启动补算日汇总失败 {}: {}", d, e.getMessage());
            }
        }
        if (!fixed.isEmpty()) log.info("启动补算日汇总完成: 共 {} 天 {}", fixed.size(), fixed);
        return fixed;
    }
}
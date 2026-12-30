package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttWhitelist;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttWhitelistMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class AttWhitelistService {

    /** 视同出勤的数据来源标识（与 DEVICE / MANUAL 并列，报表可辨识） */
    public static final String SOURCE_EXEMPT = "EXEMPT";

    /**
     * 白名单卡的「设备原始状态」文案：按 punchType 取与真实同步卡一致的显示值。
     * <p>rawStatus 不参与任何判定（AttRuleEngine 无引用），仅用于超管视图的展示列。
     * 旧版本写死「视同出勤（白名单免打卡）」，超管一眼就能认出白名单人员；
     * 改为与真实 ZK_API 同步卡相同的文案后，该列与其他人员完全一致，无法从展示层反推白名单身份。
     */
    static String rawStatusForPunchType(String punchType) {
        if (punchType == null) return null;
        return switch (punchType) {
            case "MORNING_IN" -> "正常 · 上午上班";
            case "MORNING_OUT" -> "正常 · 上午下班";
            case "AFTERNOON_IN" -> "正常 · 下午上班";
            case "AFTERNOON_OUT" -> "正常 · 下午下班";
            default -> "正常";
        };
    }

    private final AttWhitelistMapper whitelistMapper;
    private final AttRecordMapper recordMapper;
    private final AttPersonMapper personMapper;
    private final AttRuleEngine ruleEngine;
    private final AttHolidayMapper holidayMapper;
    private final OpLogService opLogService;
    private final com.att.mapper.AttStatusFixMapper statusFixMapper;
    private final WhitelistWindowService windowService;

    /** 保留 7 参构造器供单测使用；生产由 Spring 注入含 WhitelistWindowService 的 8 参构造器 */
    public AttWhitelistService(AttWhitelistMapper whitelistMapper, AttRecordMapper recordMapper,
                               AttPersonMapper personMapper, AttRuleEngine ruleEngine,
                               AttHolidayMapper holidayMapper, OpLogService opLogService,
                               com.att.mapper.AttStatusFixMapper statusFixMapper) {
        this(whitelistMapper, recordMapper, personMapper, ruleEngine, holidayMapper, opLogService,
            statusFixMapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AttWhitelistService(AttWhitelistMapper whitelistMapper, AttRecordMapper recordMapper,
                               AttPersonMapper personMapper, AttRuleEngine ruleEngine,
                               AttHolidayMapper holidayMapper, OpLogService opLogService,
                               com.att.mapper.AttStatusFixMapper statusFixMapper,
                               WhitelistWindowService windowService) {
        this.whitelistMapper = whitelistMapper;
        this.recordMapper = recordMapper;
        this.personMapper = personMapper;
        this.ruleEngine = ruleEngine;
        this.holidayMapper = holidayMapper;
        this.opLogService = opLogService;
        this.statusFixMapper = statusFixMapper;
        this.windowService = windowService;
    }

    public List<AttWhitelist> listAll() {
        return whitelistMapper.selectList(
            new LambdaQueryWrapper<AttWhitelist>()
                .eq(AttWhitelist::getEnabled, 1)
                .orderByAsc(AttWhitelist::getPersonName)
        );
    }

    public List<AttWhitelist> listAllIncludingDisabled() {
        return whitelistMapper.selectList(
            new LambdaQueryWrapper<AttWhitelist>().orderByAsc(AttWhitelist::getPersonName)
        );
    }

    public boolean save(AttWhitelist w) {
        return whitelistMapper.insert(w) > 0;
    }

    public boolean update(AttWhitelist w) {
        return whitelistMapper.updateById(w) > 0;
    }

    public boolean delete(Long id) {
        return whitelistMapper.deleteById(id) > 0;
    }

    public boolean toggleEnabled(Long id, int enabled) {
        if (enabled == 1) {
            // 免考勤人员与白名单互斥：已批准免考勤的人不应再生成视同出勤假卡
            AttWhitelist cur = whitelistMapper.selectById(id);
            if (cur != null && cur.getAttNumber() != null && !cur.getAttNumber().isBlank()) {
                AttPerson p = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                    .eq(AttPerson::getAttNumber, cur.getAttNumber()));
                if (p != null && AttStatusService.isExemptOn(p, LocalDate.now())) {
                    throw new IllegalArgumentException("「" + p.getName()
                        + "」已设置免考勤，无需启用白名单（免考勤人员不参与打卡考核）");
                }
            }
        }
        AttWhitelist w = new AttWhitelist();
        w.setId(id);
        w.setEnabled(enabled);
        return whitelistMapper.updateById(w) > 0;
    }

    public List<AttWhitelist> listEnabled() {
        return whitelistMapper.selectList(
            new LambdaQueryWrapper<AttWhitelist>().eq(AttWhitelist::getEnabled, 1)
        );
    }

    /**
     * 为日期范围（含起止）批量生成白名单自动打卡
     * 逐日调用单日逻辑：休息日跳过、已有打卡的时段幂等跳过、今天未结束的时段跳过并计入pending，可安全重复执行
     * 说明：范围应保证 end 不晚于今天（由调用方截断）
     *
     * @return {startDate, endDate, days, holidayDays, workdays, created, skipped, pending}
     */
    @Transactional
    public Map<String, Object> autoPunchForRange(LocalDate start, LocalDate end, Long whitelistId) {
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusDays(366).isBefore(end)) throw new IllegalArgumentException("单次生成范围不能超过一年");

        int created = 0, skipped = 0, pending = 0, holidayDays = 0, days = 0, overwritten = 0;
        int noOutWindow = 0, inactive = 0, exempt = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            Map<String, Object> r = autoPunchForDate(d, whitelistId, true);
            days++;
            if (Boolean.TRUE.equals(r.get("holiday"))) holidayDays++;
            created += (Integer) r.getOrDefault("created", 0);
            skipped += (Integer) r.getOrDefault("skipped", 0);
            pending += (Integer) r.getOrDefault("pending", 0);
            overwritten += (Integer) r.getOrDefault("overwritten", 0);
            // 同一条规则每天都一样，取最大值即可（跨日累加会把 1 个时段算成 N 个）
            noOutWindow = Math.max(noOutWindow, (Integer) r.getOrDefault("noOutWindow", 0));
            inactive = Math.max(inactive, (Integer) r.getOrDefault("inactive", 0));
            exempt = Math.max(exempt, (Integer) r.getOrDefault("exempt", 0));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("startDate", start.toString());
        result.put("endDate", end.toString());
        result.put("days", days);
        result.put("holidayDays", holidayDays);
        result.put("workdays", days - holidayDays);
        result.put("created", created);
        result.put("skipped", skipped);
        result.put("pending", pending);
        result.put("overwritten", overwritten);
        result.put("noOutWindow", noOutWindow);
        result.put("inactive", inactive);
        result.put("exempt", exempt);
        return result;
    }

    /**
     * 为指定日期生成白名单自动打卡（可只处理一条，id为null时处理全部启用的白名单）
     * 幂等：该人当天该时段已有打卡（任意来源）则跳过
     *
     * @param onlyClosedWindows true=只生成"签到窗已结束"的时段（定时任务与手动触发均用此模式，避免产生未到时间的未来卡）；
     *                          false=全天预生成（含尚未开始的时段，会产生未来时间卡，仅特殊补数场景使用）
     * @return {created: 生成条数, skipped: 已有打卡跳过条数, pending: 窗口未到跳过条数, holiday: 是否休息日}
     */
    public Map<String, Object> autoPunchForDate(LocalDate date, Long whitelistId, boolean onlyClosedWindows) {
        return autoPunchForDate(date, whitelistId, onlyClosedWindows, null);
    }

    /**
     * 日终兜底（23:30）：仅当当天已有真实同步打卡时才补白名单卡。
     * <p>同步全天失效时全员都没有真实数据，白名单若仍单独生成就会一眼暴露身份；
     * 此时宁可全员一起缺卡，也不让白名单冒头。
     */
    public Map<String, Object> autoPunchDailyFallback(LocalDate date) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("holiday", false);
        result.put("created", 0);
        result.put("skipped", 0);
        result.put("pending", 0);
        if (recordMapper.countRealByDate(date.toString()) <= 0) {
            result.put("noRealData", true);
            return result;
        }
        return autoPunchForDate(date, null, true);
    }

    /**
     * 带批次完成时刻的上限闸门：只生成「窗口结束时刻 ≤ notAfter」的时段。
     * <p>同步在窗口关闭前到达、防抖执行时窗口已关闭的场景，不能用实际执行时刻判定，
     * 否则白名单卡会先于该时段的真实同步批次出现（冒头）。notAfter 为 null 时退化为当前时刻。
     */
    @Transactional
    public Map<String, Object> autoPunchForDate(LocalDate date, Long whitelistId,
                                                boolean onlyClosedWindows, LocalDateTime notAfter) {
        Map<String, Object> result = new LinkedHashMap<>();
        // 休息日不生成 —— 统一走 RuleEngine 口径（holiday 表优先，缺省周六周日休息），
        // 避免与日汇总/异常统计的「休息日」判断不一致（历史版本只查表导致周末照常生成）
        if (ruleEngine.isHoliday(date, holidayMapper)) {
            result.put("holiday", true);
            result.put("created", 0);
            result.put("skipped", 0);
            result.put("pending", 0);
            return result;
        }
        List<AttWhitelist> list;
        if (whitelistId != null) {
            AttWhitelist w = whitelistMapper.selectById(whitelistId);
            list = (w == null || w.getEnabled() == null || w.getEnabled() != 1)
                ? Collections.emptyList() : List.of(w);
        } else {
            list = listEnabled();
        }

        // 当天已登记「外出/出差/请假」的统计点：按统计点跳过对应白名单卡，而不是整天跳过。
        // 外出按时间点、请假按半天/全天免责后，未覆盖的点仍应正常打卡，白名单也要照常生成在岗卡；
        // 只有全天外出/请假（覆盖所有统计点）才整天跳过，保持原有语义。
        Map<String, Set<String>> outgoingPoints = new HashMap<>();
        if (statusFixMapper != null) {
            for (com.att.entity.AttStatusFix f : statusFixMapper.selectList(
                new LambdaQueryWrapper<com.att.entity.AttStatusFix>()
                    .eq(com.att.entity.AttStatusFix::getDate, date.toString())
                    .in(com.att.entity.AttStatusFix::getFixType, "外出", "出差", "请假"))) {
                if (f.getAttNumber() == null) continue;
                addOutgoingPoints(outgoingPoints, f);
            }
        }

        // 规则时段缓存（按规则id，人员专属 > 部门 > 全局）
        Map<Long, List<AttRulePeriod>> periodCache = new HashMap<>();

        // 当天全部记录（一次查询，按人分组）
        Map<String, List<AttRecord>> dayByPerson = new HashMap<>();
        for (AttRecord x : recordMapper.selectByDateRange(date.atStartOfDay(), date.atTime(23, 59, 59))) {
            dayByPerson.computeIfAbsent(x.getAttNumber(), k -> new ArrayList<>()).add(x);
        }

        // 仅"窗口已结束"模式：今天需要比较当前时刻；历史日期所有窗口都已结束
        // 批次触发时以「本批同步完成时刻」为上限，防止防抖跨过窗口关闭时刻导致白名单抢跑
        LocalDate today = LocalDate.now();
        int nowSec = LocalTime.now().toSecondOfDay();
        if (onlyClosedWindows && notAfter != null && date.equals(today)
            && notAfter.toLocalDate().equals(today)) {
            nowSec = Math.min(nowSec, notAfter.toLocalTime().toSecondOfDay());
        }

        int created = 0, skipped = 0, pending = 0, overwritten = 0, inactive = 0, exempt = 0;
        // 被覆盖删除的真实打卡（source != EXEMPT）：必须留痕。
        // 否则「人实际刷过脸，被系统换成一张伪造时间的自动卡」这件事在库里完全没有痕迹，
        // 事后对账/追责时无法证明数据被动过——等保口径下这是硬伤。
        List<AttRecord> overwrittenReal = new ArrayList<>();
        // 规则里「只配签到窗、未配签退窗」的时段：判定口径不要求下班卡，
        // 白名单也不再凭空补一张（历史版本会补默认 17:00-18:00，造成同一天两次下班）。
        Set<String> noOutPeriods = new LinkedHashSet<>();
        for (AttWhitelist w : list) {
            // 人员信息（仅在职人员参与白名单生成）
            AttPerson person = personMapper.selectOne(
                new LambdaQueryWrapper<AttPerson>().eq(AttPerson::getAttNumber, w.getAttNumber()));
            if (person == null || Integer.valueOf(1).equals(person.getDeleted())
                || !Integer.valueOf(1).equals(person.getStatus())) {
                // 单独计数：条目还在、人已离职/停用 → 每天都被静默跳过。
                // 不暴露出来，管理员只会看到"这人怎么一直没生成打卡"，却不知道该删条目。
                inactive++;
                skipped++;
                continue;
            }
            // 免考勤人员（经批准不打卡）：不生成视同出勤卡，两套机制互斥
            if (AttStatusService.isExemptOn(person, date)) {
                exempt++;
                skipped++;
                continue;
            }
            List<AttRecord> personRecs = dayByPerson.getOrDefault(w.getAttNumber(), Collections.emptyList());
            Set<String> outPts = outgoingPoints.get(w.getAttNumber());
            // 按人员生效规则取时段（与记录页判定口径一致）
            AttRule rule = ruleEngine.resolveRule(person.getDepartment(), w.getAttNumber(), date);
            List<AttRulePeriod> periods = rule == null ? Collections.emptyList()
                : periodCache.computeIfAbsent(rule.getId(), ruleEngine::getRulePeriods);
            // 打卡类型 → 规则时段 映射（覆盖判定用）
            Map<String, AttRulePeriod> typePeriod = new HashMap<>();
            for (AttRulePeriod p : periods) {
                typePeriod.put(punchTypeName(p.getPeriodNo(), true), p);
                typePeriod.put(punchTypeName(p.getPeriodNo(), false), p);
                // 统计"有签到窗但没签退窗"的时段，回传给页面解释卡数（否则用户会以为少生成了卡）
                if (!Integer.valueOf(1).equals(p.getNoJudge())
                    && p.getInStart() != null && p.getInEnd() != null
                    && (p.getOutStart() == null || p.getOutEnd() == null)) {
                    noOutPeriods.add((p.getId() != null ? p.getId() : p.getPeriodNo()) + "");
                }
            }

            // 按覆盖时段确定要生成的打卡动作
            List<PunchTarget> targets = resolveTargets(w, periods);
            // 全天外出（所有统计点都被外出/出差核销覆盖）→ 整天跳过，集体外出语义不变
            if (outPts != null && !targets.isEmpty()
                && targets.stream().allMatch(t -> isOutgoingPoint(outPts, t.punchType()))) {
                skipped++;
                continue;
            }
            for (PunchTarget target : targets) {
                // 该统计点已登记外出/出差 → 视同出勤由修正记录表达，不生成此点的在岗卡
                if (outPts != null && isOutgoingPoint(outPts, target.punchType())) {
                    skipped++;
                    continue;
                }
                // 2026-12-10 用户拍板：白名单的目的就是保证正常出勤记录——
                // 迟到卡（晚于「签到截止+宽限」）与窗口外下班痕迹卡（未归类型=punch_type 为空）
                // 一律删除并替换为窗口内正常时间的自动卡（EXEMPT 来源）。正常真实卡仍然保留、幂等跳过。
                overwritten += cleanAbnormalRecords(w, date, personRecs, target,
                    typePeriod.get(target.punchType()), overwrittenReal);

                // 幂等：该时段已有正常打卡（任意来源）则跳过
                boolean alreadyPunched = personRecs.stream()
                    .anyMatch(r -> target.punchType.equals(r.getPunchType()));
                if (alreadyPunched) {
                    skipped++;
                    continue;
                }
                // 仅生成已结束窗口：今天的时段若尚未完全结束（当前时刻 <= 窗口止），跳过并提示稍后再点
                if (onlyClosedWindows && date.equals(today) && nowSec <= target.endSec) {
                    pending++;
                    continue;
                }
                // 窗口内随机时间（已按规则时段钳制）
                long sec = ThreadLocalRandom.current().nextLong(target.startSec, target.endSec + 1);
                LocalDateTime punchTime = date.atTime(LocalTime.ofSecondOfDay(sec));

                // 极小概率与已有记录撞时间，重试一次
                if (recordMapper.findByPersonTime(w.getAttNumber(), punchTime) != null) {
                    sec = ThreadLocalRandom.current().nextLong(target.startSec, target.endSec + 1);
                    punchTime = date.atTime(LocalTime.ofSecondOfDay(sec));
                    if (recordMapper.findByPersonTime(w.getAttNumber(), punchTime) != null) {
                        skipped++;
                        continue;
                    }
                }

                AttRecord record = new AttRecord();
                record.setPersonId(person.getId());
                record.setPersonName(person.getName());
                record.setAttNumber(w.getAttNumber());
                record.setDepartment(person.getDepartment());
                record.setPunchTime(punchTime);
                record.setPunchType(target.punchType);
                record.setRawStatus(rawStatusForPunchType(target.punchType));
                // 关键：来源标记为 EXEMPT，且不写 machineNo / compareMethod，
                // 使记录在数据层面明确区别于真实设备刷脸打卡（历史版本曾伪造随机机器号+"面部"）
                record.setSource(SOURCE_EXEMPT);
                record.setMachineNo(null);
                record.setCompareMethod(null);
                try {
                    recordMapper.insert(record);
                } catch (org.springframework.dao.DuplicateKeyException e) {
                    skipped++; // 并发兜底：同人同时间已被写入
                    continue;
                }

                // 维护内存缓存
                dayByPerson.computeIfAbsent(w.getAttNumber(), k -> new ArrayList<>()).add(record);
                created++;
            }
        }

        result.put("holiday", false);
        result.put("created", created);
        result.put("skipped", skipped);
        result.put("pending", pending);
        result.put("overwritten", overwritten);
        result.put("noOutWindow", noOutPeriods.size());
        result.put("inactive", inactive);
        result.put("exempt", exempt);
        // 覆盖删除了真实打卡 → 写审计（含原时间与来源），用户才能在后面对账时查到"这张卡是被谁换掉的"
        if (!overwrittenReal.isEmpty()) {
            StringBuilder sb = new StringBuilder("覆盖删除真实打卡 ").append(overwrittenReal.size()).append(" 条：");
            int shown = 0;
            for (AttRecord r : overwrittenReal) {
                if (shown++ >= 5) { sb.append(" 等"); break; }
                sb.append(r.getAttNumber()).append("/").append(r.getPersonName()).append(" ")
                  .append(r.getPunchTime().toLocalTime()).append(" ")
                  .append(r.getPunchType() == null ? "未归类" : r.getPunchType()).append("(")
                  .append(r.getSource()).append(") ");
            }
            opLogService.logSystem("WHITELIST_OVERWRITE", "白名单自动生成 " + date, sb.toString().trim());
        }
        return result;
    }

    /**
     * 清理白名单人员的异常打卡记录（用户 2026-12-10 拍板：迟到与窗口外痕迹卡都覆盖为正常自动卡）。
     * <p>
     * 判定口径与 RuleEngine/日汇总完全一致：
     * <ul>
     *   <li><b>迟到卡</b>（仅上班方向）：punch_type 为该时段签到类型、且打卡时间晚于
     *       「签到截止 inEnd + 迟到宽限 lateGraceMin」——日汇总判 LATE 的卡；</li>
     *   <li><b>窗口外下班痕迹卡</b>：punch_type 为空（judgePunchType 无法归类）且时间落在该时段
     *       工作区间 [inStart, outStart) 内——即"打早了的下班卡"或"迟到过头未归类"的卡，
     *       这类卡游离于统计之外，属脏卡。</li>
     * </ul>
     * 痕迹卡的上界取签退窗起点，下班后的加班卡/窗口外卡（≥ outStart）不清理；
     * 正常真实卡（窗口内、不迟到）一律保留。
     *
     * @return 删除的记录条数
     */
    private int cleanAbnormalRecords(AttWhitelist w, LocalDate date, List<AttRecord> personRecs,
                                     PunchTarget target, AttRulePeriod period,
                                     List<AttRecord> realRemoved) {
        boolean isOut = target.punchType.endsWith("_OUT");
        int lateLine = -1;
        int workStart = -1, workEnd = -1;
        if (period != null) {
            if (!isOut && period.getInEnd() != null) {
                lateLine = period.getInEnd().plusMinutes(AttRuleEngine.grace(period, true)).toSecondOfDay();
            }
            if (period.getInStart() != null) workStart = period.getInStart().toSecondOfDay();
            // 工作区间上界：有签退窗用签退起，没有则退化为签到截止
            workEnd = period.getOutStart() != null ? period.getOutStart().toSecondOfDay()
                : (period.getInEnd() != null ? period.getInEnd().toSecondOfDay() : -1);
        }

        List<AttRecord> toDelete = new ArrayList<>();
        for (AttRecord r : personRecs) {
            if (!date.equals(r.getPunchTime().toLocalDate())) continue;
            int t = r.getPunchTime().toLocalTime().toSecondOfDay();
            boolean lateCard = lateLine >= 0 && target.punchType.equals(r.getPunchType()) && t > lateLine;
            boolean strayCard = workStart >= 0 && workEnd > workStart
                && (r.getPunchType() == null || r.getPunchType().isBlank())
                && t >= workStart && t < workEnd;
            if (lateCard || strayCard) toDelete.add(r);
        }
        for (AttRecord r : toDelete) {
            recordMapper.deleteById(r.getId());
            personRecs.remove(r);
            if (!SOURCE_EXEMPT.equals(r.getSource())) realRemoved.add(r);
        }
        return toDelete.size();
    }

    /**
     * 计算该白名单需要生成的打卡目标（时段 + 钳制后的随机窗口秒数区间）。
     * <p>
     * 2026-12-10 两个修正（用户拍板）：
     * <ul>
     *   <li>历史版本只生成上班卡（IN），从不生成下班卡（OUT）——白名单人员天天"缺下班卡"。
     *       现在每个时段同时生成上班卡与下班卡；</li>
     *   <li>随机时间收紧：优先用偏好窗（上午 8:20~9:00、下午 13:00~13:30、下班 17:00~18:00）与规则窗求交；
     *       <b>只有当两者完全错开（规则换成别的作息）时</b>，才按规则窗自身推导
     *       （签到取截止前 40 分钟，签退取开始后 60 分钟），保证永远打在规则窗内且看起来像正常出勤。
     *       条目级 randomStart/randomEnd 仍然优先生效（保留个性化能力）。</li>
     * </ul>
     * 窗口收敛规则（以规则窗口为基准，避免生成规则之外的卡）：
     * <pre>
     *   条目配置窗（有则优先，否则偏好窗）∩ 规则签到/签退窗；
     *   交集为空 → 条目配置窗存在时回退规则窗；未配置时按规则窗推导（后 40 分钟 / 前 60 分钟）；
     *   规则未配置签退窗 → <b>不生成该时段的下班卡</b>（判定口径同样不要求，补卡只会产生假数据）。
     * </pre>
     */
    /** 上班卡默认随机跨度：与偏好窗完全错开时，取规则签到窗靠后的 40 分钟 */
    private static final int DEFAULT_IN_SPAN_SEC = 40 * 60;
    /** 下班卡默认随机跨度：与偏好窗完全错开时，取规则签退窗开始后 60 分钟 */
    private static final int DEFAULT_OUT_SPAN_SEC = 60 * 60;
    static final LocalTime DEFAULT_AM_IN_START = LocalTime.of(8, 20);
    static final LocalTime DEFAULT_AM_IN_END = LocalTime.of(9, 0);
    static final LocalTime DEFAULT_PM_IN_START = LocalTime.of(13, 0);
    static final LocalTime DEFAULT_PM_IN_END = LocalTime.of(13, 30);
    static final LocalTime DEFAULT_OUT_START = LocalTime.of(17, 0);
    static final LocalTime DEFAULT_OUT_END = LocalTime.of(18, 0);

    List<PunchTarget> resolveTargets(AttWhitelist w, List<AttRulePeriod> periods) {
        List<PunchTarget> targets = new ArrayList<>();
        String cover = w.getCoverPeriod() == null ? "ALL" : w.getCoverPeriod();
        // 全局自定义随机窗（2026-12-22：可在白名单页设置，且已受规则窗约束）；未配置为 null → 走默认窗
        Map<String, long[]> configured = windowService == null ? Collections.emptyMap() : windowService.windows();

        for (AttRulePeriod p : periods) {
            if (p.getNoJudge() != null && p.getNoJudge() == 1) continue; // 免打时段不需要

            boolean need;
            if ("MORNING".equals(cover)) need = p.getPeriodNo() == 1;
            else if ("AFTERNOON".equals(cover)) need = p.getPeriodNo() != 1;
            else need = true; // ALL

            if (!need) continue;

            long[] custom = customWindow(w); // 条目级随机窗口（null=未配置）
            String inType = punchTypeName(p.getPeriodNo(), true);
            String outType = punchTypeName(p.getPeriodNo(), false);

            // ---- 上班卡：条目配置窗 > 全局自定义窗 > 默认偏好窗，再 ∩ 规则签到窗 ----
            if (p.getInStart() != null && p.getInEnd() != null) {
                long ws = p.getInStart().toSecondOfDay();
                long we = p.getInEnd().toSecondOfDay();
                long[] pref = p.getPeriodNo() == 1
                    ? new long[]{DEFAULT_AM_IN_START.toSecondOfDay(), DEFAULT_AM_IN_END.toSecondOfDay()}
                    : new long[]{DEFAULT_PM_IN_START.toSecondOfDay(), DEFAULT_PM_IN_END.toSecondOfDay()};
                long[] cfg = configured.get(inType);
                long[] win = custom != null ? custom : (cfg != null ? cfg : pref);
                long cs = Math.max(ws, win[0]), ce = Math.min(we, win[1]);
                if (cs <= ce) {
                    ws = cs; we = ce;
                } else if (custom == null) {
                    // 规则作息与偏好/自定义窗完全错开（如改成 9:30 上班）：取规则窗靠后的 40 分钟
                    ws = Math.max(ws, we - DEFAULT_IN_SPAN_SEC);
                }
                targets.add(new PunchTarget(inType, ws, we));
            }

            // ---- 下班卡：条目配置窗 > 全局自定义窗 > 默认偏好窗，再 ∩ 规则签退窗 ----
            long rws = p.getOutStart() != null ? p.getOutStart().toSecondOfDay() : -1;
            long rwe = p.getOutEnd() != null ? p.getOutEnd().toSecondOfDay() : -1;
            if (rws >= 0 && rwe >= rws) {
                long[] prefOut = new long[]{DEFAULT_OUT_START.toSecondOfDay(), DEFAULT_OUT_END.toSecondOfDay()};
                long[] cfgOut = configured.get(outType);
                long[] outWin = custom != null ? custom : (cfgOut != null ? cfgOut : prefOut);
                long cs = Math.max(rws, outWin[0]), ce = Math.min(rwe, outWin[1]);
                if (cs <= ce) {
                    rws = cs; rwe = ce;
                } else if (custom == null) {
                    // 签退窗与偏好窗完全错开（如 16:00 下班）：取签退开始后 60 分钟内
                    rwe = Math.min(rwe, rws + DEFAULT_OUT_SPAN_SEC);
                }
                targets.add(new PunchTarget(punchTypeName(p.getPeriodNo(), false), rws, rwe));
            }
            // 规则没配签退窗 → 不生成下班卡。
            // 2026-12-10 修正：历史版本会按默认 17:00-18:00 硬补一张，而判定口径
            // （AttStatusService#computePerson）只在 outStart 非空时才构造 OUT 考核点，
            // 所以那张卡既不影响结论、又会在记录页造出"同一天两次下班"的假数据。
            // 默认全局规则（上午仅签到 00:00-09:00、下午签退 17:00-21:00）每天都会踩到。
        }
        return targets;
    }

    /** 白名单条目上配置的随机窗口（null=未配置，走全局默认收紧窗） */
    private static long[] customWindow(AttWhitelist w) {
        if (w.getRandomStart() == null || w.getRandomEnd() == null) return null;
        long s = w.getRandomStart().toSecondOfDay();
        long e = w.getRandomEnd().toSecondOfDay();
        return s <= e ? new long[]{s, e} : null;
    }

    private String punchTypeName(int periodNo, boolean isIn) {
        if (periodNo == 1) return isIn ? "MORNING_IN" : "MORNING_OUT";
        return isIn ? "AFTERNOON_IN" : "AFTERNOON_OUT";
    }

    /** 该打卡动作是否已被「外出/出差/请假」修正覆盖（兼容旧 kind=* 与 period=morning/afternoon/2_IN） */
    private static boolean isOutgoingPoint(Set<String> pts, String punchType) {
        if (punchType == null || pts == null) return false;
        int pn = punchType.startsWith("MORNING_") ? 1 : 2;
        String kind = punchType.endsWith("_IN") ? "IN" : "OUT";
        return pts.contains(pn + "_*") || pts.contains(pn + "_" + kind);
    }

    /**
     * 把一条修正记录归一成「时段_方向」键：
     * 优先 periodNo；旧记录按 period 文本解析（morning→1、afternoon→2、2_IN→2）；
     * 无法判定时段（如旧 period="*" 整天）按覆盖全部时段处理，宁可少生成白名单卡也不错跳。
     */
    private static void addOutgoingPoints(Map<String, Set<String>> map, com.att.entity.AttStatusFix f) {
        String kind = f.getKind() != null && !f.getKind().isBlank() ? f.getKind() : "*";
        String p = f.getPeriod() == null ? "" : f.getPeriod().trim();
        Integer pn = f.getPeriodNo();
        if (pn == null || pn <= 0) {
            if (p.startsWith("morning")) pn = 1;
            else if (p.startsWith("afternoon")) pn = 2;
            else if (p.matches("^[0-9]+_.*")) {
                try { pn = Integer.parseInt(p.substring(0, p.indexOf('_'))); } catch (Exception ignored) { pn = null; }
            }
        }
        Set<String> set = map.computeIfAbsent(f.getAttNumber(), k -> new HashSet<>());
        if (pn != null && pn > 0) {
            set.add(pn + "_" + kind);
        } else {
            set.add("1_*");
            set.add("2_*");
        }
    }

    record PunchTarget(String punchType, long startSec, long endSec) {}
}

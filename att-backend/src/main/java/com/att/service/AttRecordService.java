package com.att.service;

import com.att.dto.ImportReconcileDTO;
import com.att.dto.ImportResultDTO;
import com.att.dto.ImportUnmatchedGroupDTO;
import com.att.dto.NameCandidateDTO;
import com.att.dto.ImportRowDTO;
import com.att.dto.WebhookDTO;
import com.att.entity.*;
import com.att.mapper.*;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class AttRecordService {

    private static final Logger log = LoggerFactory.getLogger(AttRecordService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int RECYCLE_KEEP_DAYS = 30;

    private final AttRecordMapper recordMapper;
    private final AttPersonService personService;
    private final AttRuleEngine ruleEngine;
    private final AttRuleMapper ruleMapper;
    private final AttRulePeriodMapper periodMapper;
    private final AttDeviceService deviceService;
    private final AttHolidayMapper holidayMapper;
    private final AttStatusFixMapper statusFixMapper;
    private final AttStatusService statusService;
    private final AttZkAttendanceMapper zkMirrorMapper;

    /** 回收站归档用；单测手工构造时为 null，自动跳过归档（不影响原删除行为） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DataSource recycleDataSource;

    /**
     * 同步数据到达触发白名单生成（2026-12-21）。
     * 单测手工构造时为 null，自动跳过；事务内会登记到提交后执行。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WhitelistTriggerService whitelistTriggerService;

    /** 可选注入：二级部门筛选展开（单测手工构造时为 null，退化为精确匹配） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AttDepartmentService departmentService;

    public AttRecordService(AttRecordMapper recordMapper, AttPersonService personService,
                            AttRuleEngine ruleEngine, AttRuleMapper ruleMapper,
                            AttRulePeriodMapper periodMapper, AttDeviceService deviceService,
                            AttHolidayMapper holidayMapper, AttStatusFixMapper statusFixMapper,
                            AttStatusService statusService, AttZkAttendanceMapper zkMirrorMapper) {
        this.recordMapper = recordMapper;
        this.personService = personService;
        this.ruleEngine = ruleEngine;
        this.ruleMapper = ruleMapper;
        this.periodMapper = periodMapper;
        this.deviceService = deviceService;
        this.holidayMapper = holidayMapper;
        this.statusFixMapper = statusFixMapper;
        this.statusService = statusService;
        this.zkMirrorMapper = zkMirrorMapper;
    }

    /**
     * 接收设备 Webhook 推送数据（单条推送场景：写入即触发白名单同步生成）
     */
    public boolean receiveWebhook(WebhookDTO dto) {
        return receiveWebhook(dto, true);
    }

    /**
     * 批量拉取设备时传 triggerWhitelist=false，待整轮拉取成功后由 {@link #notifySyncBatchFinished()}
     * 统一触发一次，避免逐条写入中途产生白名单卡（抢跑）。
     */
    @Transactional
    public boolean receiveWebhook(WebhookDTO dto, boolean triggerWhitelist) {
        // 自动创建/更新人员：以系统档案为准，只补空缺字段，不覆盖已有姓名/部门
        // （推送源自带的部门只用于全新建档时的初始值，避免覆盖人事台账）
        AttPerson person = personService.autoCreateOrUpdate(
            dto.getName(), dto.getAttNumber(), dto.getDepartment(), false);

        // 去重检查
        AttRecord existing = recordMapper.findByPersonTime(dto.getAttNumber(), dto.getPunchTime());
        if (existing != null) {
            touchDevice(dto); // 重复推送也说明设备存活
            return false; // 已存在，跳过
        }

        // 规则判定：人员专属 > 部门 > 全局
        String dept = person.getDepartment() != null ? person.getDepartment() : dto.getDepartment();
        AttRule rule = ruleEngine.resolveRule(dept, dto.getAttNumber(), dto.getPunchTime().toLocalDate());
        List<AttRulePeriod> periods = rule != null ?
            ruleEngine.getRulePeriods(rule.getId()) : Collections.emptyList();
        String punchType = ruleEngine.judgePunchType(dto.getPunchTime(), rule, periods);

        // 部门归口：以系统人员档案为准，档案为空才用推送源值兜底
        String deptSnapshot = (person.getDepartment() != null && !person.getDepartment().isBlank())
            ? person.getDepartment() : dto.getDepartment();

        AttRecord record = new AttRecord();
        record.setPersonId(person.getId());
        record.setPersonName(person.getName() != null && !person.getName().isBlank()
            ? person.getName() : dto.getName());
        record.setAttNumber(dto.getAttNumber());
        record.setDepartment(deptSnapshot);
        record.setPunchTime(dto.getPunchTime().withNano(0));
        record.setPunchType(punchType);
        record.setRawStatus(dto.getRecordStatus());
        record.setMachineNo(dto.getMachineNo());
        record.setCompareMethod(dto.getCompareMethod());
        record.setHasMask(dto.getHasMask() != null ? dto.getHasMask() : 0);
        record.setTemperature(dto.getTemperature() != null ? dto.getTemperature() : 0);
        record.setSource("DEVICE");
        record.setSerialNo(dto.getSerialNo());

        boolean ok;
        try {
            ok = recordMapper.insert(record) > 0;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            touchDevice(dto); // 并发重复推送同样视为设备存活
            return false; // 并发同人同时间重复推送，幂等跳过
        }
        // 收到推送即视为设备存活（D-13）
        touchDevice(dto);
        // 真实打卡落库 → 触发白名单视同出勤生成（事务提交后执行，水位判定无变化时跳过）
        if (ok && triggerWhitelist && whitelistTriggerService != null) whitelistTriggerService.onSyncDataArrived();
        return ok;
    }

    /** 整轮批量拉取成功后统一触发一次白名单生成，与真实卡同批出现 */
    public void notifySyncBatchFinished() {
        if (whitelistTriggerService != null) whitelistTriggerService.onSyncDataArrived();
    }

    /**
     * 推送型设备心跳刷新（D-13）：机器号与 SN 都尝试匹配，
     * 避免只上报 SN / 未传 machineNo 的设备"数据正常入库但 24h 后必被标离线"。
     */
    private void touchDevice(WebhookDTO dto) {
        if (dto == null) return;
        boolean touched = false;
        if (dto.getMachineNo() != null && !dto.getMachineNo().isBlank()) {
            touched = deviceService.touch(dto.getMachineNo());
        }
        if (!touched && dto.getSn() != null && !dto.getSn().isBlank()) {
            deviceService.touch(dto.getSn());
        }
    }

    /**
     * 手动导入 Excel 数据（兼容中控终端12列格式）
     */
    @Transactional
    public ImportResultDTO manualImport(List<ImportRowDTO> rows) {
        return manualImport(rows, null);
    }

    /**
     * 手动导入（带上传人账号）：批次归属按 import_user 记录，非超管只能查看/撤销/纠正自己上传的批次。
     */
    @Transactional
    public ImportResultDTO manualImport(List<ImportRowDTO> rows, String importUser) {
        ImportResultDTO result = new ImportResultDTO();
        result.setBatchNo("IMP-" + System.currentTimeMillis() + "-"
            + String.format("%04d", java.util.concurrent.ThreadLocalRandom.current().nextInt(10000)));
        result.setErrors(new ArrayList<>());
        result.setQualityIssues(new ArrayList<>());
        // 兼容中控导出及常见的几种时间文本格式
        java.util.List<DateTimeFormatter> timeFormats = List.of(
            // 严格两位月/日（最常见）
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"),
            // 宽松月/日
            DateTimeFormatter.ofPattern("yyyy-M-d H:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-M-d H:mm"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:mm"),
            // ISO LocalDateTime（T 分隔）
            DateTimeFormatter.ISO_LOCAL_DATE_TIME
        );
        // 纯日期格式（没有时间部分 → 补 00:00:00）
        java.util.List<DateTimeFormatter> dateOnlyFormats = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("yyyy-M-d"),
            DateTimeFormatter.ofPattern("yyyy/M/d")
        );
        LocalDateTime now = LocalDateTime.now();

        // 规则按 人员>部门>全局 解析；同部门共享一次查询结果
        Map<String, AttRule> ruleCache = new HashMap<>();
        Map<Long, List<AttRulePeriod>> periodCache = new HashMap<>();

        // 人员缓存：同一批次内同人多行只查/建一次，避免上万次重复查询；
        // 同时统计"曾软删除、本次被恢复"的人数，回传给操作者
        Map<String, AttPerson> personCache = new HashMap<>();
        int imported = 0, skipped = 0, revived = 0;
        // 离职人员打卡统计：key="考勤号(姓名)"，value=条数。
        // 离职人员（status=0）的打卡照常入库，但"设备端还挂着这个人"需要主动暴露，避免僵尸人脸留在设备上
        java.util.Map<String, Integer> departedPunches = new java.util.LinkedHashMap<>();
        // 分类计数：让"导入 0 行"时能说清到底是"全部重复"还是"字段缺失"
        int duplicateRows = 0, invalidRows = 0;
        // 落在工作日的导入条数：若整批都是休息日，日汇总不统计，必须提示用户否则会被当成导入失败
        int weekdayImported = 0;
        // 姓名兜底归属行数 / 同名歧义未自动归属行数
        int nameMatchedRows = 0;
        int nameAmbiguousRows = 0;
        // 本批数据实际覆盖的日期范围，回传给前端提示用户去记录页选对区间
        LocalDate dataStart = null, dataEnd = null;
        // 本批文件有效打卡（键=考勤号+打卡时间，去重）：导入后与设备原始记录自动对账用。
        // 包含"因库中已存在而跳过"的重复行——文件里确实有这笔，不能当缺卡
        Map<String, Map<String, Object>> filePunches = new LinkedHashMap<>();
        // I5：未自动归属的考勤号 → 候选人员分组（导入后由操作者点选纠正归属，不自动改动）
        Map<String, ImportUnmatchedGroupDTO> reviewGroups = new LinkedHashMap<>();
        List<AttPerson> matchPool = null; // 姓名相近候选池：首次需要时才查库
        for (int i = 0; i < rows.size(); i++) {
            ImportRowDTO row = rows.get(i);
            try {
                String name = row.getName();
                String attNumber = row.getAttNumber();
                String department = row.getDepartment();
                String dateTimeStr = row.getPunchTime();
                String rawStatus = row.getRecordStatus();
                String machineNo = row.getMachineNo();
                String compareMethod = row.getCompareMethod();
                Integer hasMask = toInt(row.getHasMask(), 0);
                Integer temperature = toInt(row.getTemperature(), 0);

                // 考勤号码是唯一归属依据，缺失则该行无法归属任何人
                if (attNumber == null || attNumber.isBlank()) {
                    invalidRows++;
                    skipped++;
                    addQuality(result, "第" + (i + 2) + "行: 缺少考勤号码，已跳过（姓名=" + safe(name) + "）");
                    continue;
                }
                // 打卡时间是考勤判定的基础，缺失无法计算
                if (dateTimeStr == null || dateTimeStr.isBlank()) {
                    invalidRows++;
                    skipped++;
                    addQuality(result, "第" + (i + 2) + "行: 缺少打卡时间，已跳过（考勤号=" + attNumber + "）");
                    continue;
                }
                // 姓名缺失：中控设备未在设备端登记姓名时很常见（整列导出为空）。
                // 历史实现会直接丢弃整行，造成"提示导入成功但导入 0 条且无任何说明"。
                // 这里改用考勤号兜底，与设备推送(ZKPushController#savePunch)一致，先保住打卡数据。
                final String personNameFinal = (name == null || name.isBlank()) ? attNumber.trim() : name.trim();

                LocalDateTime punchTime = parsePunchTime(dateTimeStr, timeFormats, dateOnlyFormats);

                // 数据质检：明显异常的时间戳直接拒入，防止污染汇总
                if (punchTime.isAfter(now.plusMinutes(5))) {
                    addQuality(result, "第" + (i + 2) + "行: 打卡时间在未来(" + dateTimeStr + ")，已跳过——请检查设备时钟");
                    skipped++;
                    continue;
                }
                if (punchTime.getYear() <= 2000) {
                    addQuality(result, "第" + (i + 2) + "行: 打卡时间为设备出厂默认(" + dateTimeStr + ")，已跳过——终端时钟未同步");
                    skipped++;
                    continue;
                }

                // 去重：库中已有同人同时间记录 → 计入"重复"而非混在"跳过"里。
                // 注意必须放在人员归属之后用最终考勤号判重：姓名兜底归属时记录会改挂到档案考勤号上
                // （人员在归属前无法确定，先归属再判重才不会误判）
                // 自动创建/更新人员：导入场景不覆盖已有姓名/部门（避免源文件脏数据污染人事台账）；
                // 软删除人员会被恢复而非重复插入（否则撞唯一索引，被当成"重复"静默跳过）
                AttPerson person = personCache.get(attNumber);
                boolean usedNameFallback = false;
                if (person == null) {
                    AttPerson byNumber = personService.getByAttNumberAny(attNumber);
                    if (byNumber != null) {
                        boolean wasDeleted = Integer.valueOf(1).equals(byNumber.getDeleted());
                        person = personService.autoCreateOrUpdate(personNameFinal, attNumber, department, false);
                        if (wasDeleted) revived++;
                    } else {
                        // 考勤号未匹配到任何人员 → 按姓名兜底（仅唯一同名时归属；重名歧义不自动归属）
                        java.util.List<AttPerson> sameName = personService.listActiveByName(personNameFinal);
                        if (sameName.size() == 1) {
                            person = sameName.get(0);
                            usedNameFallback = true;
                            nameMatchedRows++;
                            addQuality(result, "第" + (i + 2) + "行: 考勤号 " + attNumber + " 未匹配到人员，已按姓名「"
                                + personNameFinal + "」归属到 " + safe(person.getDepartment())
                                + "/" + person.getName() + "（档案考勤号 " + person.getAttNumber() + "）");
                        } else {
                            person = personService.autoCreateOrUpdate(personNameFinal, attNumber, department, false);
                            if (sameName.size() > 1) {
                                nameAmbiguousRows++;
                                addQuality(result, "第" + (i + 2) + "行: 考勤号 " + attNumber + "（姓名="
                                    + personNameFinal + "）在系统中有 " + sameName.size() + " 名同名人员（"
                                    + sameName.stream().map(p -> p.getAttNumber()).collect(java.util.stream.Collectors.joining("/"))
                                    + "），未自动归属，已按源数据新建人员，请人工核对部门归属");
                            }
                            // I5：未自动归属（同名多人 / 无精确同名）→ 姓名相近 Top3 候选，导入后供点选纠正归属
                            if (matchPool == null) matchPool = personService.listMatchable();
                            String gAtt = person.getAttNumber() != null ? person.getAttNumber() : attNumber;
                            // 必须排除刚创建的占位人员自身（它已在库里且同名，不排除会占掉候选位/自己归自己）
                            List<NameCandidateDTO> cands = NameMatcher.rank(personNameFinal, department, matchPool, gAtt);
                            if (cands != null && !cands.isEmpty()) {
                                ImportUnmatchedGroupDTO g = new ImportUnmatchedGroupDTO();
                                g.setAttNumber(gAtt);
                                g.setPersonName(person.getName() != null && !person.getName().isBlank()
                                    ? person.getName() : personNameFinal);
                                g.setDepartment(person.getDepartment() != null && !person.getDepartment().isBlank()
                                    ? person.getDepartment() : department);
                                g.setCandidates(cands);
                                reviewGroups.put(gAtt, g);
                            }
                        }
                    }
                    personCache.put(attNumber, person);
                }
                // 离职人员仍有打卡：记录照常入库，但要汇总提示（设备端可能未删除该人员）
                if (person.getStatus() != null && person.getStatus() == 0) {
                    departedPunches.merge(person.getAttNumber() + "(" + person.getName() + ")", 1, Integer::sum);
                }

                String finalAttNumber = person.getAttNumber() != null ? person.getAttNumber() : attNumber;
                // 姓名以人员档案为准：源文件姓名为空而档案里已有真实姓名时，
                // 不能把考勤号写进记录，否则同一人在"考勤记录"与"人员管理"里显示两个名字
                String recordName = (person.getName() != null && !person.getName().isBlank())
                    ? person.getName() : personNameFinal;
                // 部门归口：以系统人员档案为准（源文件的部门仅在新建档且档案为空时作为初始值）。
                // 例：设备/源文件说周正是"总公司"，系统档案说周正是"平台服务股" → 记录一律归"平台服务股"
                String recordDept = (person.getDepartment() != null && !person.getDepartment().isBlank())
                    ? person.getDepartment() : department;

                // 对账文件侧：时间已通过校验、考勤号已归属到档案。重复行也要记（文件里确实有这笔）；
                // 同一文件里同人同时间的多行只记一笔，与库内唯一约束口径一致
                LocalDateTime punchSec = punchTime.withNano(0);
                String filePunchKey = finalAttNumber + "|" + punchSec;
                if (!filePunches.containsKey(filePunchKey)) {
                    Map<String, Object> fp = new LinkedHashMap<>();
                    fp.put("attNumber", finalAttNumber);
                    fp.put("personName", recordName);
                    fp.put("punchTime", punchSec);
                    fp.put("department", recordDept);
                    fp.put("machineNo", machineNo);
                    filePunches.put(filePunchKey, fp);
                    ImportUnmatchedGroupDTO rg = reviewGroups.get(finalAttNumber);
                    if (rg != null) rg.setRowCount(rg.getRowCount() + 1);
                }

                AttRecord existing = recordMapper.findByPersonTime(finalAttNumber, punchTime);
                if (existing != null) {
                    duplicateRows++;
                    skipped++;
                    continue;
                }

                // 规则判定：人员专属 > 部门 > 全局
                String dept = recordDept;
                AttRule rule = ruleCache.computeIfAbsent(dept + "|" + attNumber + "|" + punchTime.toLocalDate(),
                    k -> ruleEngine.resolveRule(dept, attNumber, punchTime.toLocalDate()));
                List<AttRulePeriod> periods = rule != null
                    ? periodCache.computeIfAbsent(rule.getId(), ruleEngine::getRulePeriods)
                    : Collections.emptyList();
                String punchType = ruleEngine.judgePunchType(punchTime, rule, periods);

                AttRecord record = new AttRecord();
                record.setPersonId(person.getId());
                record.setPersonName(recordName);
                record.setAttNumber(finalAttNumber);
                record.setDepartment(recordDept);
                // withNano(0)：秒以下归零，配合 SqliteLocalDateTimeTypeHandler 固定 19 位格式，
                // 避免 "08:30" 与 "08:30:00" 被当成两个不同时刻而绕过唯一索引
                record.setPunchTime(punchTime.withNano(0));
                record.setPunchType(punchType);
                record.setRawStatus(rawStatus);
                record.setMachineNo(machineNo);
                record.setCompareMethod(compareMethod);
                record.setHasMask(hasMask);
                record.setTemperature(temperature);
                record.setSource("MANUAL");
                record.setImportBatch(result.getBatchNo());
                record.setImportUser(importUser);

                recordMapper.insert(record);
                imported++;
                ImportUnmatchedGroupDTO rg = reviewGroups.get(finalAttNumber);
                if (rg != null) rg.setImportedRows(rg.getImportedRows() + 1);
                // 统计本批数据的实际日期跨度，便于提示用户在记录页选择正确区间查看
                LocalDate pd = punchTime.toLocalDate();
                if (dataStart == null || pd.isBefore(dataStart)) dataStart = pd;
                if (dataEnd == null || pd.isAfter(dataEnd)) dataEnd = pd;
                if (!ruleEngine.isHoliday(pd, holidayMapper)) weekdayImported++;
            } catch (org.springframework.dao.DuplicateKeyException e) {
                duplicateRows++; // 并发/唯一索引兜底：同人同时间重复
                skipped++;
            } catch (Exception e) {
                // 错误列表限长：整批失败时避免响应体膨胀到数十 MB
                if (result.getErrors().size() < 200) {
                    result.getErrors().add("第" + (i + 2) + "行: " + e.getMessage());
                }
                invalidRows++;
                skipped++;
            }
        }

        result.setTotalRows(rows.size());
        result.setImportedRows(imported);
        result.setSkippedRows(skipped);
        result.setRevivedPersons(revived);
        result.setDuplicateRows(duplicateRows);
        result.setInvalidRows(invalidRows);
        result.setNameMatchedRows(nameMatchedRows);
        result.setNameAmbiguousRows(nameAmbiguousRows);
        if (dataStart != null) {
            result.setDataStartDate(dataStart.toString());
            result.setDataEndDate(dataEnd == null ? dataStart.toString() : dataEnd.toString());
        }
        // 整批落在休息日时给出说明：日汇总/异常统计按设计不包含休息日，
        // 不提示的话用户会以为"导入成功但汇总里什么都没有"是导入失败
        if (imported > 0 && weekdayImported == 0) {
            addQuality(result, "本批 " + imported + " 条记录全部落在休息日（周六周日或已配置的休息日）。"
                + "考勤日汇总与异常统计按设计不包含休息日，因此汇总页不会显示这些数据，属正常现象。");
        }
        // 离职人员打卡提示（最多列 10 人）：打卡记录已入库，但不计入离职日期之后的统计
        if (!departedPunches.isEmpty()) {
            int shown = 0;
            int totalCount = 0;
            for (Map.Entry<String, Integer> e : departedPunches.entrySet()) {
                totalCount += e.getValue();
                if (shown++ < 10) {
                    addQuality(result, e.getKey() + " 已离职，但本批数据含其打卡记录 " + e.getValue()
                        + " 条（已入库，离职日期之后的日期不计入统计）——请确认考勤机端是否已删除该人员");
                }
            }
            if (departedPunches.size() > 10) {
                addQuality(result, "另有 " + (departedPunches.size() - 10)
                    + " 名离职人员在本批数据中存在打卡记录，未逐一列出");
            }
            addQuality(result, "本批共含离职人员打卡 " + totalCount + " 条、涉及 " + departedPunches.size() + " 人");
        }
        // I5：只回传有实际入库记录且有候选的未归属分组（操作者点选后调用纠正归属）
        List<ImportUnmatchedGroupDTO> reviewList = new ArrayList<>();
        for (ImportUnmatchedGroupDTO g : reviewGroups.values()) {
            if (g.getImportedRows() > 0 && !g.getCandidates().isEmpty()) reviewList.add(g);
        }
        result.setUnmatchedGroups(reviewList);
        // 导入后自动对账（只读）：本批文件有效打卡 vs 设备推送原始记录（source=DEVICE）
        result.setReconcile(reconcileImport(new ArrayList<>(filePunches.values())));
        // 导入属于真实打卡数据到达 → 触发白名单视同出勤生成（事务提交后执行）
        if (imported > 0 && whitelistTriggerService != null) whitelistTriggerService.onSyncDataArrived();
        return result;
    }

    /**
     * 导入后自动对账：把文件有效打卡与库内设备推送原始记录（source=DEVICE）比对。
     * 无有效文件行时不查设备表；日期窗口取文件最早~最晚日期，只读不改任何记录。
     */
    private ImportReconcileDTO reconcileImport(List<Map<String, Object>> filePunches) {
        if (filePunches.isEmpty()) {
            return AttImportReconciler.reconcile(filePunches, Collections.emptyList());
        }
        LocalDate min = null, max = null;
        for (Map<String, Object> f : filePunches) {
            LocalDate d = ((LocalDateTime) f.get("punchTime")).toLocalDate();
            if (min == null || d.isBefore(min)) min = d;
            if (max == null || d.isAfter(max)) max = d;
        }
        DateTimeFormatter ts = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<AttRecord> devices = recordMapper.selectDeviceRecords(
            min.atStartOfDay().format(ts), max.atTime(23, 59, 59).format(ts));
        return AttImportReconciler.reconcile(filePunches, devices);
    }

    /** 按ID取单条记录（审计日志用） */
    public AttRecord getById(Long id) {
        return recordMapper.selectById(id);
    }

    /**
     * 删除考勤记录（仅ADMIN调用，由Controller校验）
     * <p>外部考勤投影记录（source=ZK_API）联动把镜像标记为 MANUAL_DELETED，
     * 外部数据未变化时下次同步不会重新复活该投影。
     */
    @Transactional
    public int deleteById(Long id) {
        return deleteById(id, null, null);
    }

    /** 单条删除：先归档到回收站（可 30 天内恢复），再删除并联动外部投影镜像 */
    @Transactional
    public int deleteById(Long id, String deletedBy, String reason) {
        AttRecord rec = id == null ? null : recordMapper.selectById(id);
        int n = recordMapper.deleteById(id);
        if (n > 0) {
            archiveRows(rec == null ? List.of() : List.of(rec), deletedBy, reason);
            markZkMirrorManualDeleted(rec);
        }
        return n;
    }

    /**
     * 批量删除考勤记录（仅ADMIN调用，由Controller校验），联动标记外部投影镜像。
     */
    @Transactional
    public int deleteByIds(List<Long> ids) {
        return deleteByIds(ids, null, null);
    }

    /**
     * 批量删除考勤记录（仅ADMIN调用，由Controller校验），删除前归档到回收站，并联动标记外部投影镜像。
     */
    @Transactional
    public int deleteByIds(List<Long> ids, String deletedBy, String reason) {
        if (ids == null || ids.isEmpty()) return 0;
        int n = 0;
        List<AttRecord> zkDeleted = new ArrayList<>();
        // SQLite 单次 IN 参数有限制，分批删除避免 "too many SQL variables"
        for (int i = 0; i < ids.size(); i += 1000) {
            List<Long> chunk = ids.subList(i, Math.min(i + 1000, ids.size()));
            List<AttRecord> rows = null;
            try {
                rows = recordMapper.selectBatchIds(chunk);
                if (rows != null) {
                    for (AttRecord r : rows) {
                        if (r != null && ZkAttendanceProjectionService.SOURCE_ZK_API.equals(r.getSource())
                            && r.getExternalId() != null && !r.getExternalId().isBlank()) {
                            zkDeleted.add(r);
                        }
                    }
                    archiveRows(rows, deletedBy, reason);
                }
            } catch (Exception e) {
                log.warn("删除前归档记录到回收站失败（继续删除）: {}", e.getMessage());
            }
            n += recordMapper.deleteByIds(chunk);
        }
        if (n > 0) {
            for (AttRecord r : zkDeleted) markZkMirrorManualDeleted(r);
        }
        return n;
    }

    /** 删除外部考勤投影记录时联动镜像状态（人工删除后外部数据未变化则不再被同步复活） */
    private void markZkMirrorManualDeleted(AttRecord rec) {
        if (rec == null || zkMirrorMapper == null
            || !ZkAttendanceProjectionService.SOURCE_ZK_API.equals(rec.getSource())
            || rec.getExternalId() == null || rec.getExternalId().isBlank()) {
            return;
        }
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        zkMirrorMapper.updateProjection(rec.getExternalId(), null,
            ZkAttendanceProjectionService.STATE_MANUAL_DELETED,
            "人工删除投影记录 id=" + rec.getId() + "，外部数据未变化时同步不复活", now);
    }

    // ==================== 导入批次撤销 ====================

    /** 最近的手动导入批次（供导入页展示与撤销）：importUser 非空时仅返回该账号上传的批次 */
    public List<Map<String, Object>> listImportBatches(int limit, String importUser) {
        return recordMapper.selectImportBatches(Math.min(Math.max(limit, 1), 100), importUser);
    }

    /** 全部批次（超管 / 内部调用） */
    public List<Map<String, Object>> listImportBatches(int limit) {
        return listImportBatches(limit, null);
    }

    /**
     * 撤销一整批手动导入。
     * <p>
     * 只删 {@code import_batch = 本批} 的记录——绝按「人+日期」删：同一人同一天可能有设备实时上传的
     * 打卡、或另一个批次的数据，整片删会把真实数据一起干掉。
     * <p>
     * 两处配套处理：
     * <ul>
     *   <li>日汇总标记（{@code att_daily}）只清「删完本批后已无任何打卡」的人天，避免撤销后
     *       残留一条「已处置」把重新导入的正确数据判为已处理；仍有人工打卡的人天保留标记。</li>
     *   <li>手工修正（{@code att_status_fix}，含请假/外出登记）**不删**，只回报条数让操作者复核。</li>
     * </ul>
     * 人员档案不随撤销删除：可能已被其他记录、账号或报表引用，自动删人风险远大于收益。
     */
    @Transactional
    public Map<String, Object> rollbackImportBatch(String batch, String remark) {
        return rollbackImportBatch(batch, remark, null);
    }

    /**
     * @param restrictUser 非空=仅允许撤销该账号上传的批次（非超管）；超管传 null 不限制
     */
    @Transactional
    public Map<String, Object> rollbackImportBatch(String batch, String remark, String restrictUser) {
        String b = batch == null ? "" : batch.trim();
        if (b.isEmpty() || b.length() > 64) {
            throw new IllegalArgumentException("批次号无效");
        }
        int total = recordMapper.countByImportBatch(b);
        if (total == 0) {
            throw new IllegalArgumentException("批次不存在或已撤销：没有属于该批次的记录");
        }
        if (restrictUser != null) {
            String owner = recordMapper.selectImportBatchOwner(b);
            if (owner == null || !owner.equals(restrictUser)) {
                throw new SecurityException("只能撤销自己上传的导入批次");
            }
        }
        int persons = recordMapper.countPersonsByImportBatch(b);
        int fixes = recordMapper.countFixesForBatch(b);
        // 顺序不能换：清理标记要靠批次记录圈定人天，删完就没依据了
        int markers = recordMapper.deleteOrphanDailyByBatch(b);
        int deleted = recordMapper.deleteByImportBatch(b);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batchNo", b);
        out.put("deletedRecords", deleted);
        out.put("persons", persons);
        out.put("clearedDailyMarkers", markers);
        out.put("remainingFixes", fixes);
        out.put("remark", remark);
        return out;
    }

    /**
     * 导入归属纠正（I5）：把「本批次中某占位考勤号」的记录改归属到指定人员。
     * <p>
     * 仅移动 {@code import_batch = batchNo 且 att_number = fromAttNumber} 的记录：
     * 占位人员其他批次的记录、设备实时上传的记录、其他人员的数据都不动。
     * <ul>
     *   <li>目标已有同人同时间记录：属于重复打卡，按导入去重口径删除占位记录并计入合并数；</li>
     *   <li>改归属后按目标人员当前部门重新判定 punch_type（不同部门可能命中不同规则窗口）；</li>
     *   <li>占位考勤号若已无任何记录且无白名单/修正/账号引用，软删除占位人员，不留空档案；</li>
     *   <li>批次归属校验：非超管只能处理自己上传的批次。</li>
     * </ul>
     */
    @Transactional
    public Map<String, Object> reassignImportedRecords(String batchNo, String fromAtt, String toAtt,
                                                       String currentUser, boolean superAdmin) {
        String b = batchNo == null ? "" : batchNo.trim();
        String from = fromAtt == null ? "" : fromAtt.trim();
        String to = toAtt == null ? "" : toAtt.trim();
        if (b.isEmpty() || b.length() > 64) throw new IllegalArgumentException("批次号无效");
        if (from.isEmpty() || to.isEmpty()) throw new IllegalArgumentException("缺少源考勤号或目标考勤号");
        if (from.equals(to)) throw new IllegalArgumentException("源考勤号与目标考勤号相同，无需归属");

        int total = recordMapper.countByImportBatch(b);
        if (total == 0) throw new IllegalArgumentException("批次不存在或已撤销：没有属于该批次的记录");
        if (!superAdmin) {
            String owner = recordMapper.selectImportBatchOwner(b);
            if (owner == null || !owner.equals(currentUser)) {
                throw new SecurityException("只能处理自己上传的导入批次");
            }
        }

        List<AttRecord> moving = recordMapper.selectList(new LambdaQueryWrapper<AttRecord>()
            .eq(AttRecord::getImportBatch, b)
            .eq(AttRecord::getAttNumber, from));
        if (moving == null || moving.isEmpty()) {
            throw new IllegalArgumentException("该批次下没有考勤号 " + from + " 的记录（可能已归属或已撤销）");
        }
        AttPerson target = personService.getByAttNumberAny(to);
        if (target == null) throw new IllegalArgumentException("目标人员不存在（考勤号 " + to + "）");
        if (Integer.valueOf(1).equals(target.getDeleted())) {
            throw new IllegalArgumentException("目标人员已被删除，不能作为归属对象");
        }
        String toName = target.getName() != null && !target.getName().isBlank() ? target.getName() : to;
        String toDept = target.getDepartment();

        int moved = 0, merged = 0;
        for (AttRecord r : moving) {
            AttRecord conflict = recordMapper.findByPersonTime(to, r.getPunchTime());
            if (conflict != null) {
                recordMapper.deleteById(r.getId());
                merged++;
                continue;
            }
            String punchType = punchTypeForTarget(toDept, to, r.getPunchTime());
            try {
                recordMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttRecord>()
                    .eq(AttRecord::getId, r.getId())
                    .set(AttRecord::getAttNumber, to)
                    .set(AttRecord::getPersonId, target.getId())
                    .set(AttRecord::getPersonName, toName)
                    .set(AttRecord::getDepartment, toDept)
                    .set(AttRecord::getPunchType, punchType));
                moved++;
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // 并发下目标又插入了同一时刻：按重复合并，删除占位记录
                recordMapper.deleteById(r.getId());
                merged++;
            } catch (Exception e) {
                // 其余异常继续抛出让事务回滚，避免"移动了一半"的假成功
                throw e;
            }
        }

        boolean placeholderDeleted = false;
        Long remain = recordMapper.selectCount(new LambdaQueryWrapper<AttRecord>()
            .eq(AttRecord::getAttNumber, from));
        if (remain == null || remain == 0L) {
            placeholderDeleted = personService.deleteIfUnreferenced(from);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("batchNo", b);
        out.put("fromAttNumber", from);
        out.put("toAttNumber", to);
        out.put("toPersonName", toName);
        out.put("movedRecords", moved);
        out.put("mergedDuplicates", merged);
        out.put("personDeleted", placeholderDeleted);
        return out;
    }

    /** 归属纠正后按目标人员当前部门重新判定打卡类型（窗口外为 null） */
    private String punchTypeForTarget(String dept, String attNumber, LocalDateTime punchTime) {
        if (punchTime == null) return null;
        AttRule rule = ruleEngine.resolveRule(dept, attNumber, punchTime.toLocalDate());
        if (rule == null) return null;
        List<AttRulePeriod> periods = ruleEngine.getRulePeriods(rule.getId());
        return ruleEngine.judgePunchType(punchTime, rule, periods);
    }

    /** 按筛选条件统计记录数（批量删除前预览影响范围）：ADMIN 清理工具，不受离职隐藏影响 */
    public long countByFilter(String attNumber, String personName, String department,
                              String punchType, String startDate, String endDate) {
        Long n = recordMapper.selectCount(
            filterWrapper(attNumber, personName, department, punchType, startDate, endDate, false));
        return n == null ? 0L : n;
    }

    /** 导出多 Sheet 用：按筛选条件取不重复部门列表 */
    public List<String> listExportDepartments(String attNumber, String personName, String department,
                                              String punchType, String startDate, String endDate) {
        LambdaQueryWrapper<AttRecord> w =
            filterWrapper(attNumber, personName, department, punchType, startDate, endDate, true);
        w.select(AttRecord::getDepartment).groupBy(AttRecord::getDepartment);
        return recordMapper.selectList(w).stream()
            .map(AttRecord::getDepartment)
            .filter(d -> d != null && !d.isBlank())
            .distinct().sorted().toList();
    }

    /** 导出多 Sheet 用：按筛选条件取不重复人员（考勤号+姓名）列表 */
    public List<AttRecord> listExportPersons(String attNumber, String personName, String department,
                                             String punchType, String startDate, String endDate) {
        LambdaQueryWrapper<AttRecord> w =
            filterWrapper(attNumber, personName, department, punchType, startDate, endDate, true);
        w.select(AttRecord::getAttNumber, AttRecord::getPersonName)
            .groupBy(AttRecord::getAttNumber, AttRecord::getPersonName);
        return recordMapper.selectList(w);
    }

    /** 删除前预览：统计影响范围（总数、按来源、涉及人数、日期范围、样例），供危险操作确认 */
    public Map<String, Object> deletePreview(String attNumber, String personName, String department,
                                             String punchType, String startDate, String endDate) {
        List<AttRecord> rows = recordMapper.selectList(
            filterWrapper(attNumber, personName, department, punchType, startDate, endDate, false));
        Map<String, Long> bySource = new LinkedHashMap<>();
        Set<String> persons = new HashSet<>();
        LocalDateTime min = null, max = null;
        List<Map<String, Object>> samples = new ArrayList<>();
        for (AttRecord r : rows) {
            if (r == null) continue;
            String src = r.getSource() == null || r.getSource().isBlank() ? "UNKNOWN" : r.getSource();
            bySource.merge(src, 1L, Long::sum);
            if (r.getAttNumber() != null) persons.add(r.getAttNumber());
            if (r.getPunchTime() != null) {
                if (min == null || r.getPunchTime().isBefore(min)) min = r.getPunchTime();
                if (max == null || r.getPunchTime().isAfter(max)) max = r.getPunchTime();
            }
            if (samples.size() < 10) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("id", r.getId());
                x.put("personName", r.getPersonName());
                x.put("attNumber", r.getAttNumber());
                x.put("punchTime", r.getPunchTime() == null ? null : r.getPunchTime().format(TS));
                x.put("source", src);
                x.put("punchType", r.getPunchType());
                x.put("machineNo", r.getMachineNo());
                samples.add(x);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("personCount", persons.size());
        out.put("bySource", bySource);
        out.put("minPunchTime", min == null ? null : min.format(TS));
        out.put("maxPunchTime", max == null ? null : max.format(TS));
        out.put("samples", samples);
        out.put("recycleDays", RECYCLE_KEEP_DAYS);
        return out;
    }

    /** 按筛选条件分批删除（ADMIN 专用，Controller 已校验），返回实际删除条数 */
    @Transactional
    public int deleteByFilter(String attNumber, String personName, String department,
                              String punchType, String startDate, String endDate) {
        return deleteByFilter(attNumber, personName, department, punchType, startDate, endDate, null, null);
    }

    /** 按筛选条件分批删除：命中记录先归档到回收站，再删除 */
    @Transactional
    public int deleteByFilter(String attNumber, String personName, String department,
                              String punchType, String startDate, String endDate,
                              String deletedBy, String reason) {
        // ADMIN 数据清理工具：不受离职隐藏影响，操作全量数据
        LambdaQueryWrapper<AttRecord> wrapper =
            filterWrapper(attNumber, personName, department, punchType, startDate, endDate, false);
        wrapper.select(AttRecord::getId);
        List<Long> ids = recordMapper.selectList(wrapper).stream()
            .map(AttRecord::getId).filter(Objects::nonNull).toList();
        return deleteByIds(ids, deletedBy, reason);
    }

    // ======================= 回收站（考勤记录软归档） =======================

    private JdbcTemplate recycleJdbc() {
        if (recycleDataSource == null) return null;
        try {
            return new JdbcTemplate(recycleDataSource);
        } catch (Exception e) {
            log.warn("回收站数据源不可用: {}", e.getMessage());
            return null;
        }
    }

    /** 删除前把记录整行归档到 att_record_recycle；归档失败只记日志，不阻断原删除 */
    private void archiveRows(List<AttRecord> rows, String deletedBy, String reason) {
        if (rows == null || rows.isEmpty()) return;
        JdbcTemplate jdbc = recycleJdbc();
        if (jdbc == null) return;
        String now = LocalDateTime.now().format(TS);
        String by = deletedBy == null || deletedBy.isBlank() ? "admin" : deletedBy;
        String why = reason == null ? "" : reason.trim();
        if (why.length() > 200) why = why.substring(0, 200);
        try {
            for (AttRecord r : rows) {
                if (r == null || r.getId() == null) continue;
                jdbc.update("INSERT OR REPLACE INTO att_record_recycle(" +
                        "id, person_id, person_name, att_number, department, punch_time, punch_type, raw_status, " +
                        "machine_no, compare_method, has_mask, temperature, source, serial_no, external_id, " +
                        "import_batch, import_user, create_time, recycle_time, deleted_by, delete_reason) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    r.getId(), r.getPersonId(), r.getPersonName(), r.getAttNumber(), r.getDepartment(),
                    r.getPunchTime() == null ? null : r.getPunchTime().format(TS), r.getPunchType(),
                    r.getRawStatus(), r.getMachineNo(), r.getCompareMethod(),
                    r.getHasMask() == null ? 0 : r.getHasMask(), r.getTemperature() == null ? 0 : r.getTemperature(),
                    r.getSource(), r.getSerialNo(), r.getExternalId(), r.getImportBatch(), r.getImportUser(),
                    r.getCreateTime() == null ? null : r.getCreateTime().format(TS),
                    now, by, why);
            }
        } catch (Exception e) {
            log.warn("记录归档回收站失败（不阻断删除）: {}", e.getMessage());
        }
    }

    /** 回收站列表（默认保留 30 天，加载时顺手清理更早归档） */
    public Map<String, Object> listRecycle(String keyword, int page, int size) {
        Map<String, Object> out = new LinkedHashMap<>();
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        JdbcTemplate jdbc = recycleJdbc();
        List<Map<String, Object>> rows = new ArrayList<>();
        long total = 0;
        if (jdbc != null) {
            try {
                purgeRecycle(jdbc, RECYCLE_KEEP_DAYS);
                String kw = keyword == null ? "" : keyword.trim();
                if (kw.length() > 64) kw = kw.substring(0, 64);
                String like = "%" + kw + "%";
                String where = kw.isEmpty() ? "" :
                    " WHERE (COALESCE(person_name,'') LIKE ? OR COALESCE(att_number,'') LIKE ? OR COALESCE(department,'') LIKE ?)";
                Object[] countArgs = kw.isEmpty() ? new Object[0] : new Object[]{like, like, like};
                Long c = jdbc.queryForObject("SELECT COUNT(*) FROM att_record_recycle" + where, Long.class, countArgs);
                total = c == null ? 0L : c;
                List<Object> args = new ArrayList<>(Arrays.asList(countArgs));
                args.add(safeSize);
                args.add((safePage - 1) * safeSize);
                for (Map<String, Object> r : jdbc.queryForList(
                    "SELECT id, person_name, att_number, department, punch_time, punch_type, source, machine_no, " +
                        "recycle_time, deleted_by, delete_reason FROM att_record_recycle" + where +
                        " ORDER BY recycle_time DESC, id DESC LIMIT ? OFFSET ?", args.toArray())) {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("id", num(r.get("id")));
                    x.put("personName", str(r.get("person_name")));
                    x.put("attNumber", str(r.get("att_number")));
                    x.put("department", str(r.get("department")));
                    x.put("punchTime", str(r.get("punch_time")));
                    x.put("punchType", str(r.get("punch_type")));
                    x.put("source", str(r.get("source")));
                    x.put("machineNo", str(r.get("machine_no")));
                    x.put("recycleTime", str(r.get("recycle_time")));
                    x.put("deletedBy", str(r.get("deleted_by")));
                    x.put("deleteReason", str(r.get("delete_reason")));
                    rows.add(x);
                }
            } catch (Exception e) {
                log.warn("查询回收站失败: {}", e.getMessage());
            }
        }
        Map<String, Object> pageInfo = new LinkedHashMap<>();
        pageInfo.put("page", safePage);
        pageInfo.put("size", safeSize);
        pageInfo.put("total", total);
        pageInfo.put("pages", total == 0 ? 0 : (total + safeSize - 1) / safeSize);
        out.put("rows", rows);
        out.put("pageInfo", pageInfo);
        out.put("keepDays", RECYCLE_KEEP_DAYS);
        return out;
    }

    /** 从回收站恢复；返回 restored（实际恢复）/skipped（冲突或已不存在） */
    @Transactional
    public Map<String, Object> restoreRecycle(List<Long> ids) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("restored", 0);
        out.put("skipped", 0);
        if (ids == null || ids.isEmpty()) return out;
        JdbcTemplate jdbc = recycleJdbc();
        if (jdbc == null) return out;
        int restored = 0, skipped = 0;
        String now = LocalDateTime.now().format(TS);
        // 回收站表字段与 att_record 一致（除回收站元数据）；按原 id 恢复，避免唯一键/外部关联错位
        String cols = "id, person_id, person_name, att_number, department, punch_time, punch_type, raw_status, " +
            "machine_no, compare_method, has_mask, temperature, source, serial_no, external_id, import_batch, import_user, create_time";
        String placeholders = "?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?";
        List<Long> safeIds = ids.stream().filter(x -> x != null && x > 0).distinct().toList();
        for (int i = 0; i < safeIds.size(); i += 500) {
            List<Long> chunk = safeIds.subList(i, Math.min(i + 500, safeIds.size()));
            String in = String.join(",", Collections.nCopies(chunk.size(), "?"));
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT " + cols + " FROM att_record_recycle WHERE id IN (" + in + ")", chunk.toArray());
            for (Map<String, Object> r : rows) {
                Object[] vals = new Object[]{
                    r.get("id"), r.get("person_id"), r.get("person_name"), r.get("att_number"),
                    r.get("department"), r.get("punch_time"), r.get("punch_type"), r.get("raw_status"),
                    r.get("machine_no"), r.get("compare_method"), r.get("has_mask"), r.get("temperature"),
                    r.get("source"), r.get("serial_no"), r.get("external_id"), r.get("import_batch"),
                    r.get("import_user"), r.get("create_time")
                };
                try {
                    int n = jdbc.update("INSERT OR IGNORE INTO att_record(" + cols + ") VALUES(" + placeholders + ")", vals);
                    if (n > 0) {
                        jdbc.update("DELETE FROM att_record_recycle WHERE id=?", r.get("id"));
                        restored++;
                        // 外部考勤记录恢复后同步镜像状态，避免对账页“镜像已投影=0、本地有记录”不一致
                        if (ZkAttendanceProjectionService.SOURCE_ZK_API.equals(str(r.get("source")))
                            && r.get("external_id") != null && zkMirrorMapper != null) {
                            try {
                                zkMirrorMapper.updateProjection(str(r.get("external_id")), num(r.get("id")),
                                    ZkAttendanceProjectionService.STATE_PROJECTED, null, now);
                            } catch (Exception ignore) { /* 镜像同步失败不影响恢复 */ }
                        }
                    } else {
                        skipped++; // 同 id 或同人同时刻已存在，避免覆盖现有记录
                    }
                } catch (Exception e) {
                    skipped++;
                    log.warn("回收站恢复失败 id={}: {}", r.get("id"), e.getMessage());
                }
            }
        }
        out.put("restored", restored);
        out.put("skipped", skipped);
        return out;
    }

    private void purgeRecycle(JdbcTemplate jdbc, int days) {
        try {
            String cutoff = LocalDateTime.now().minusDays(days).format(TS);
            jdbc.update("DELETE FROM att_record_recycle WHERE recycle_time < ?", cutoff);
        } catch (Exception e) {
            log.warn("回收站过期清理失败: {}", e.getMessage());
        }
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 离职隐藏条件：默认排除「离职人员在其离职日期之后」的打卡记录（用户要求离职后不显示在考勤记录里）。
     * 数据本身永久保留（历史存档），showDeparted=true 时不加此条件即可查看。
     * 注意子查询里外层列必须写全限定 att_record.att_number——dp 也有 att_number 列，
     * 写短了 SQLite 会解析到内层导致条件恒真、把所有人的记录都隐藏掉。
     */
    private void applyDepartedHide(LambdaQueryWrapper<AttRecord> w) {
        w.apply("NOT EXISTS (SELECT 1 FROM att_person dp WHERE dp.att_number = att_record.att_number " +
            "AND dp.deleted = 0 AND dp.status = 0 AND dp.leave_date IS NOT NULL AND dp.leave_date != '' " +
            "AND DATE(punch_time) > DATE(dp.leave_date))");
    }

    /** 部门筛选：选一级部门时含其下所有二级部门；二级/历史名称精确匹配 */
    private void applyDeptFilter(LambdaQueryWrapper<AttRecord> w, String department) {
        if (department == null || department.isBlank()) return;
        List<String> names = AttDepartmentService.expandNames(departmentService, department);
        if (names.size() == 1) w.eq(AttRecord::getDepartment, names.get(0));
        else if (!names.isEmpty()) w.in(AttRecord::getDepartment, names);
    }

    private LambdaQueryWrapper<AttRecord> filterWrapper(String attNumber, String personName, String department,
                                                        String punchType, String startDate, String endDate,
                                                        boolean hideDeparted) {
        LambdaQueryWrapper<AttRecord> w = new LambdaQueryWrapper<>();
        if (attNumber != null && !attNumber.isBlank()) w.eq(AttRecord::getAttNumber, attNumber.trim());
        if (personName != null && !personName.isBlank()) w.like(AttRecord::getPersonName, personName.trim());
        applyDeptFilter(w, department);
        if (punchType != null && !punchType.isBlank()) w.eq(AttRecord::getPunchType, punchType.trim());
        if (startDate != null && !startDate.isBlank()) {
            w.ge(AttRecord::getPunchTime, LocalDate.parse(startDate).atStartOfDay());
        }
        if (endDate != null && !endDate.isBlank()) {
            w.le(AttRecord::getPunchTime, LocalDate.parse(endDate).atTime(23, 59, 59));
        }
        if (hideDeparted) applyDepartedHide(w);
        return w;
    }

    public Page<AttRecord> page(int pageNum, int size, String attNumber, String personName,
                                 String department, String startDate, String endDate) {
        return page(pageNum, size, attNumber, personName, department, null, startDate, endDate);
    }

    public Page<AttRecord> page(int pageNum, int size, String attNumber, String personName,
                                 String department, String punchType, String startDate, String endDate) {
        return page(pageNum, size, attNumber, personName, department, punchType, startDate, endDate, true);
    }

    /** @param hideDeparted true=排除离职人员离职日之后的记录（导出与记录页默认口径一致） */
    public Page<AttRecord> page(int pageNum, int size, String attNumber, String personName,
                                 String department, String punchType, String startDate, String endDate,
                                 boolean hideDeparted) {
        int p = Math.max(pageNum, 1);
        int s = Math.min(Math.max(size, 1), 5000);
        LambdaQueryWrapper<AttRecord> wrapper = new LambdaQueryWrapper<>();
        if (attNumber != null && !attNumber.isBlank()) {
            wrapper.eq(AttRecord::getAttNumber, attNumber.trim());
        }
        if (personName != null && !personName.isBlank()) {
            wrapper.like(AttRecord::getPersonName, personName.trim());
        }
        applyDeptFilter(wrapper, department);
        if (punchType != null && !punchType.isBlank()) {
            wrapper.eq(AttRecord::getPunchType, punchType.trim());
        }
        if (startDate != null && !startDate.isBlank()) {
            wrapper.ge(AttRecord::getPunchTime, LocalDate.parse(startDate).atStartOfDay());
        }
        if (endDate != null && !endDate.isBlank()) {
            wrapper.le(AttRecord::getPunchTime, LocalDate.parse(endDate).atTime(23, 59, 59));
        }
        // 同一时刻多条时用 id 兜底，保证翻页稳定（否则 SQLite 可能返回不同顺序，导致重复或漏行）
        if (hideDeparted) applyDepartedHide(wrapper);
        wrapper.orderByDesc(AttRecord::getPunchTime).orderByDesc(AttRecord::getId);
        return recordMapper.selectPage(new Page<>(p, s), wrapper);
    }

    public List<AttRecord> listByDate(String date) {
        LocalDateTime start = LocalDate.parse(date).atStartOfDay();
        LocalDateTime end = LocalDate.parse(date).atTime(23, 59, 59);
        return recordMapper.selectByDateRange(start, end);
    }

    public int countTodayPersons(String date) {
        return recordMapper.countTodayPersons(date);
    }

    public List<Map<String, Object>> countByDepartment(String startDate, String endDate) {
        return recordMapper.countByDepartment(
            LocalDate.parse(startDate).atStartOfDay(),
            LocalDate.parse(endDate).atTime(23, 59, 59)
        );
    }

    public List<String> listDistinctDates() {
        return recordMapper.selectDistinctDates();
    }

    /**
     * 分页查询 + 实时判定考勤状态
     * 参数兜底与上限：page>=1、size<=500、区间<=92天
     * @param role 当前用户角色；非ADMIN不返回数据来源(source)与设备原始状态(rawStatus)
     */
    public Page<Map<String, Object>> pageWithStatus(int pageNum, int size, String attNumber, String personName,
                                                     String department, String punchTypeFilter,
                                                     String startDate, String endDate, String role) {
        return pageWithStatus(pageNum, size, attNumber, personName, department, punchTypeFilter,
            startDate, endDate, role, false);
    }

    /** @param showDeparted true=显示离职人员离职日之后的记录（默认隐藏，历史存档保留） */
    public Page<Map<String, Object>> pageWithStatus(int pageNum, int size, String attNumber, String personName,
                                                     String department, String punchTypeFilter,
                                                     String startDate, String endDate, String role,
                                                     boolean showDeparted) {
        int p = Math.max(pageNum, 1);
        int s = Math.min(Math.max(size, 1), 500);
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.LocalDate start = (startDate == null || startDate.isBlank())
            ? today.minusDays(6) : java.time.LocalDate.parse(startDate);   // 默认近 7 天
        java.time.LocalDate end = (endDate == null || endDate.isBlank())
            ? today : java.time.LocalDate.parse(endDate);
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusYears(1).isBefore(end)) throw new IllegalArgumentException("查询区间不能超过 1 年");

        // 动作筛选直接下推到 SQL：punch_type 是入库时按规则算好的字段，
        // 无需"全量载入内存 → 逐行判定 → 内存分页"（原实现在 1 年 × 10 万条时会把堆占满）。
        LambdaQueryWrapper<AttRecord> wrapper = baseWrapper(attNumber, personName, department, start, end);
        if (!showDeparted) applyDepartedHide(wrapper);
        if (punchTypeFilter != null && !punchTypeFilter.isBlank()) {
            wrapper.eq(AttRecord::getPunchType, punchTypeFilter);
        }
        // 同一时刻多条记录时必须有稳定次序，否则翻页会出现重复或遗漏
        wrapper.orderByDesc(AttRecord::getPunchTime).orderByDesc(AttRecord::getId);

        Page<AttRecord> recordPage = recordMapper.selectPage(new Page<>(p, s), wrapper);
        Map<String, List<AttRecord>> personDayRecords = loadPersonDayRecords(recordPage.getRecords());
        Map<String, Map<String, Object>> dayCache = new HashMap<>();
        Map<String, AttPerson> personMap = personService.mapByAttNumbers(
            recordPage.getRecords().stream().map(AttRecord::getAttNumber)
                .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()));
        List<Map<String, Object>> rows = recordPage.getRecords().stream()
            .map(r -> buildRow(r, role, personDayRecords, dayCache, personMap))
            .collect(java.util.stream.Collectors.toList());
        Page<Map<String, Object>> result = new Page<>(recordPage.getCurrent(), recordPage.getSize(), recordPage.getTotal());
        result.setRecords(rows);
        return result;
    }

    /**
     * 按「人员+日期」聚合分页：同一人同一天的多次打卡合并为一行，状态列仍按规则实时判定。
     * 分页在 SQL 层用 GROUP BY 完成，避免把全表载入内存。
     */
    public Page<Map<String, Object>> pageWithStatusByDay(int pageNum, int size, String attNumber, String personName,
            String department, String punchType, String startDate, String endDate, String role) {
        return pageWithStatusByDay(pageNum, size, attNumber, personName, department, punchType,
            startDate, endDate, role, false, false);
    }

    /** @param showDeparted true=显示离职人员离职日之后的记录（默认隐藏，历史存档保留） */
    public Page<Map<String, Object>> pageWithStatusByDay(int pageNum, int size, String attNumber, String personName,
            String department, String punchType, String startDate, String endDate, String role,
            boolean showDeparted) {
        return pageWithStatusByDay(pageNum, size, attNumber, personName, department, punchType,
            startDate, endDate, role, showDeparted, false);
    }

    /**
     * @param showDeparted true=显示离职人员离职日之后的记录（默认隐藏，历史存档保留）
     * @param showExempt   true=显示免考勤人员的无卡补行（标 EXEMPT + 区间/原因，供甄别；默认排除，与日汇总一致）
     */
    public Page<Map<String, Object>> pageWithStatusByDay(int pageNum, int size, String attNumber, String personName,
            String department, String punchType, String startDate, String endDate, String role,
            boolean showDeparted, boolean showExempt) {
        int p = Math.max(pageNum, 1);
        int s = Math.min(Math.max(size, 1), 500);
        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.LocalDate start = (startDate == null || startDate.isBlank())
            ? today.minusDays(6) : java.time.LocalDate.parse(startDate);
        java.time.LocalDate end = (endDate == null || endDate.isBlank())
            ? today : java.time.LocalDate.parse(endDate);
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusYears(1).isBefore(end)) throw new IllegalArgumentException("查询区间不能超过 1 年");

        LocalDateTime st = start.atStartOfDay(), et = end.atTime(23, 59, 59);
        List<String> deptNames = AttDepartmentService.expandNames(departmentService, department);
        long total = recordMapper.countPersonDayGroups(attNumber, personName, department, deptNames, punchType, st, et,
            start.toString(), end.toString(), showDeparted, showExempt);
        List<Map<String, Object>> groups = recordMapper.selectPersonDayGroups(
            attNumber, personName, department, deptNames, punchType, st, et, (p - 1) * s, s,
            start.toString(), end.toString(), showDeparted, showExempt);

        Page<Map<String, Object>> result = new Page<>(p, s, total);
        if (groups.isEmpty()) { result.setRecords(Collections.emptyList()); return result; }

        Set<String> attNumbers = groups.stream()
            .map(g -> String.valueOf(g.get("attNumber"))).collect(java.util.stream.Collectors.toSet());
        java.time.LocalDate minDay = groups.stream()
            .map(g -> java.time.LocalDate.parse(String.valueOf(g.get("day"))))
            .min(java.time.LocalDate::compareTo).orElse(start);
        java.time.LocalDate maxDay = groups.stream()
            .map(g -> java.time.LocalDate.parse(String.valueOf(g.get("day"))))
            .max(java.time.LocalDate::compareTo).orElse(end);

        // 一次取回这些人员在此日期跨度内的全部打卡，供状态判定使用
        Map<String, List<AttRecord>> personDayRecords = new HashMap<>();
        for (AttRecord x : recordMapper.selectByPersonsAndRange(
                attNumbers, minDay.atStartOfDay(), maxDay.atTime(23, 59, 59))) {
            if (x.getPunchTime() == null) continue;
            String key = x.getAttNumber() + "|" + x.getPunchTime().toLocalDate();
            personDayRecords.computeIfAbsent(key, k -> new ArrayList<>()).add(x);
        }

        Map<String, Map<String, Object>> dayCache = new HashMap<>();
        Map<String, AttPerson> personMap = personService.mapByAttNumbers(attNumbers);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> g : groups) {
            String num = String.valueOf(g.get("attNumber"));
            java.time.LocalDate d = java.time.LocalDate.parse(String.valueOf(g.get("day")));
            String key = num + "|" + d;
            List<AttRecord> recs = personDayRecords.getOrDefault(key, Collections.emptyList());
            if (recs.isEmpty()) {
                // 全天无打卡的在职人员补行（SQL 已排除节假日/周末）：状态与日汇总同口径（全缺卡）
                rows.add(buildAbsentRow(g, d, role));
                continue;
            }

            Map<String, Object> row = buildRow(recs.get(0), role, personDayRecords, dayCache, personMap);
            row.put("day", String.valueOf(g.get("day")));
            row.put("punchCount", recs.size());
            row.put("ids", recs.stream().map(AttRecord::getId).toList());
            List<Map<String, Object>> punches = new ArrayList<>();
            // 白名单身份隐藏：按天视图的每条打卡明细同样按角色裁剪来源特征字段。
            // 前端只在超管视图显示"来源"列，但接口对所有人下发 source 会让 F12 暴露 EXEMPT 标记。
            boolean punchAdmin = com.att.common.Roles.isSuperAdmin(role);
            for (AttRecord r : recs) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("id", r.getId());
                // 打卡明细精确时刻仅超管可见（2026-12-22）：非超管 F12 也拿不到具体打卡时间
                pm.put("time", punchAdmin ? (r.getPunchTime() == null ? "" : r.getPunchTime().toString()) : null);
                pm.put("punchType", r.getPunchType());
                pm.put("machineNo", punchAdmin ? r.getMachineNo() : null);
                pm.put("rawStatus", punchAdmin ? r.getRawStatus() : null);
                pm.put("source", punchAdmin ? r.getSource() : null);
                punches.add(pm);
            }
            row.put("punches", punches);
            rows.add(row);
        }
        result.setRecords(rows);
        return result;
    }

    /**
     * 全天无打卡的在职人员行（记录页按天合并视图补行）。
     * 无原始打卡记录可挂（id/机器号/来源为空），状态点复用日汇总判定（空记录 → 各时段全缺卡），
     * 修正入口与有记录行一致（按考勤号+日期提交）。
     */
    private Map<String, Object> buildAbsentRow(Map<String, Object> g, java.time.LocalDate d, String role) {
        String num = String.valueOf(g.get("attNumber"));
        Object nameObj = g.get("personName");
        String name = nameObj == null ? num : String.valueOf(nameObj);
        Object deptObj = g.get("department");
        String dept = deptObj == null ? "" : String.valueOf(deptObj);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", null);
        row.put("personName", name);
        row.put("attNumber", num);
        row.put("department", dept);
        row.put("punchTime", null);
        row.put("punchType", null);
        row.put("machineNo", null);
        row.put("compareMethod", null);
        row.put("source", null);
        row.put("rawStatus", null);
        row.put("importBatch", null);
        row.put("day", String.valueOf(g.get("day")));
        row.put("punchCount", 0);
        row.put("punches", Collections.emptyList());
        row.put("absent", true);

        Map<String, Object> day = statusService.computePersonDay(num, name, dept, d, Collections.emptyList());
        // 隐私口径与 buildRow 完全一致：统计点里的精确打卡时刻仅超管可见，非超管返回前裁剪。
        // 补行此前直接下发原始 points，会从 F12 漏出时刻（与 buildRow 掩码不一致）。
        row.put("points", com.att.common.Roles.isSuperAdmin(role)
            ? day.get("points") : com.att.service.AttStatusService.maskPoints(day.get("points")));
        row.put("morningStatus", day.get("morningStatus"));
        row.put("afternoonStatus", day.get("afternoonStatus"));
        row.put("lateCount", day.get("lateCount"));
        row.put("earlyCount", day.get("earlyCount"));
        row.put("missingCount", day.get("missingCount"));
        row.put("abnormal", day.get("abnormal"));
        row.put("holiday", day.get("holiday"));
        row.put("handled", day.get("handled"));
        applyExemptInfo(row, day);
        return row;
    }

    private LambdaQueryWrapper<AttRecord> baseWrapper(String attNumber, String personName, String department,
                                                      java.time.LocalDate start, java.time.LocalDate end) {
        LambdaQueryWrapper<AttRecord> wrapper = new LambdaQueryWrapper<>();
        if (attNumber != null && !attNumber.isBlank()) {
            wrapper.eq(AttRecord::getAttNumber, attNumber.trim());
        }
        if (personName != null && !personName.isBlank()) {
            wrapper.like(AttRecord::getPersonName, personName.trim());
        }
        applyDeptFilter(wrapper, department);
        wrapper.ge(AttRecord::getPunchTime, start.atStartOfDay());
        wrapper.le(AttRecord::getPunchTime, end.atTime(23, 59, 59));
        return wrapper;
    }

    /**
     * 按 人|日期 加载整天打卡记录（用于状态判定）。
     * 一次查询完成：本页涉及的全部人员 × 其日期跨度。
     * 原实现按每个不同日期各查一次，一页 20 条跨 20 天就是 20 次范围扫描。
     */
    private Map<String, List<AttRecord>> loadPersonDayRecords(List<AttRecord> records) {
        Map<String, List<AttRecord>> personDayRecords = new HashMap<>();
        if (records == null || records.isEmpty()) return personDayRecords;

        Set<String> attNumbers = new HashSet<>();
        LocalDate minDate = null, maxDate = null;
        for (AttRecord r : records) {
            if (r.getPunchTime() == null) continue;
            attNumbers.add(r.getAttNumber());
            LocalDate d = r.getPunchTime().toLocalDate();
            if (minDate == null || d.isBefore(minDate)) minDate = d;
            if (maxDate == null || d.isAfter(maxDate)) maxDate = d;
        }
        if (attNumbers.isEmpty() || minDate == null) return personDayRecords;

        for (AttRecord x : recordMapper.selectByPersonsAndRange(
                attNumbers, minDate.atStartOfDay(), maxDate.atTime(23, 59, 59))) {
            if (x.getPunchTime() == null) continue;
            String key = x.getAttNumber() + "|" + x.getPunchTime().toLocalDate();
            personDayRecords.computeIfAbsent(key, k -> new ArrayList<>()).add(x);
        }
        return personDayRecords;
    }

    /**
     * 标注该条打卡对应的人员档案状态。
     * <p>
     * 打卡记录是设备产生的历史事实，人员档案被删/离职后记录仍然保留。若不在行上标出来，
     * 管理员在记录页会看到一个"查不到的人"，在部门汇总里又找不到这个人，只能当成数据错乱。
     * 这里把状态直接下发，由前端在姓名旁标注。
     */
    private void applyPersonState(Map<String, Object> row, String attNumber, Map<String, AttPerson> personMap) {
        AttPerson p = personMap == null || attNumber == null ? null : personMap.get(attNumber);
        if (p == null) {
            row.put("personState", "MISSING");
            row.put("personStateText", "无人员档案");
        } else if (Integer.valueOf(1).equals(p.getDeleted())) {
            row.put("personState", "DELETED");
            row.put("personStateText", "人员已删除");
        } else if (!Integer.valueOf(1).equals(p.getStatus())) {
            row.put("personState", "LEFT");
            row.put("personStateText", "已离职/停用");
        } else {
            row.put("personState", null);
            row.put("personStateText", null);
        }
    }

    private Map<String, Object> buildRow(AttRecord r, String role,
                                         Map<String, List<AttRecord>> personDayRecords,
                                         Map<String, Map<String, Object>> dayCache,
                                         Map<String, AttPerson> personMap) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", r.getId());
        row.put("personName", r.getPersonName());
        row.put("attNumber", r.getAttNumber());
        row.put("department", r.getDepartment());
        applyPersonState(row, r.getAttNumber(), personMap);
        boolean admin = com.att.common.Roles.isSuperAdmin(role);
        // 打卡明细（精确打卡时刻）仅超级管理员可见（2026-12-22）：非超管接口不下发 punchTime，
        // F12 也拿不到。逐条视图的修正/撤销需要日期定位，补只含日期的 day 字段（不含时刻、不敏感）。
        row.put("punchTime", admin ? r.getPunchTime() : null);
        row.put("day", r.getPunchTime() == null ? null : r.getPunchTime().toLocalDate().toString());
        row.put("punchType", r.getPunchType());
        row.put("hasMask", r.getHasMask());
        row.put("temperature", r.getTemperature());
        // 数据来源、设备原始状态、机器号、比对方式仅超级管理员可见。
        // 白名单身份隐藏（2026-12-21）：source=EXEMPT、空机器号/比对方式都是白名单卡的可辨识特征，
        // 考勤管理员若从接口拿到这些字段，即使页面不显示"来源"列，F12 也能认出谁在白名单。
        // 非超管一律置 null，与导出口径一致（导出同样不含来源列）。
        row.put("rawStatus", admin ? r.getRawStatus() : null);
        row.put("source", admin ? r.getSource() : null);
        row.put("importBatch", admin ? r.getImportBatch() : null);
        row.put("machineNo", admin ? r.getMachineNo() : null);
        row.put("compareMethod", admin ? r.getCompareMethod() : null);

        if (r.getPunchTime() != null) {
            java.time.LocalDate d = r.getPunchTime().toLocalDate();
            String cacheKey = r.getAttNumber() + "|" + d;
            Map<String, Object> day = dayCache.get(cacheKey);
            if (day == null) {
                List<AttRecord> dayRecs = personDayRecords.getOrDefault(cacheKey, Collections.emptyList());
                day = statusService.computePersonDay(r.getAttNumber(), r.getPersonName(), r.getDepartment(), d, dayRecs);
                dayCache.put(cacheKey, day);
            }
            // 隐私口径：统计点里的精确打卡时刻同样仅超管可见，非超管返回前裁剪（与 punchTime 字段一致）
            row.put("points", admin ? day.get("points")
                : com.att.service.AttStatusService.maskPoints(day.get("points")));
            row.put("morningStatus", day.get("morningStatus"));
            row.put("afternoonStatus", day.get("afternoonStatus"));
            row.put("lateCount", day.get("lateCount"));
            row.put("earlyCount", day.get("earlyCount"));
            row.put("missingCount", day.get("missingCount"));
            row.put("abnormal", day.get("abnormal"));
            row.put("holiday", day.get("holiday"));
            row.put("handled", day.get("handled"));
            applyExemptInfo(row, day);
        } else {
            row.put("points", Collections.emptyList());
            row.put("morningStatus", null);
            row.put("afternoonStatus", null);
            row.put("abnormal", false);
            row.put("exemptOnDay", false);
            row.put("exemptRange", null);
            row.put("exemptReason", null);
        }
        return row;
    }

    /** 下发免考勤标签字段（区间 + 批准说明），供记录页/员工自助悬停展示 */
    private void applyExemptInfo(Map<String, Object> row, Map<String, Object> day) {
        boolean exempt = day != null && Boolean.TRUE.equals(day.get("exemptOnDay"));
        row.put("exemptOnDay", exempt);
        row.put("exemptRange", exempt ? day.get("exemptRange") : null);
        row.put("exemptReason", exempt ? day.get("exemptReason") : null);
    }

    /** 依次尝试多种时间格式，全部失败时抛出最后一个异常由上层按行记录 */
    private LocalDateTime parsePunchTime(String text, java.util.List<DateTimeFormatter> formats,
                                         java.util.List<DateTimeFormatter> dateOnlyFormats) {
        String v = text.trim();
        RuntimeException last = null;
        // Excel 日期序列号兜底：部分读取器把日期单元格输出为 45678.5 形式的数字串
        if (v.matches("\\d{5}(\\.\\d+)?")) {
            try {
                double serial = Double.parseDouble(v);
                if (serial > 20000 && serial < 80000) {
                    long days = (long) serial;
                    long secs = Math.round((serial - days) * 86400);
                    // Excel 序列号纪元为 1899-12-30
                    return java.time.LocalDate.of(1899, 12, 30).plusDays(days)
                        .atStartOfDay().plusSeconds(secs);
                }
            } catch (RuntimeException ignore) { /* 交给后续格式尝试 */ }
        }
        for (DateTimeFormatter f : formats) {
            try {
                return LocalDateTime.parse(v, f);
            } catch (RuntimeException e) {
                last = e;
            }
        }
        // 纯日期兜底
        for (DateTimeFormatter f : dateOnlyFormats) {
            try {
                return LocalDate.parse(v, f).atStartOfDay();
            } catch (RuntimeException e) {
                last = e;
            }
        }
        throw new IllegalArgumentException("无法识别的时间格式: " + v, last);
    }

    private void addQuality(ImportResultDTO result, String msg) {        if (result.getQualityIssues().size() < 50) result.getQualityIssues().add(msg);
    }

    private Integer toInt(Object o, int def) {
        if (o == null) return def;
        try { return Integer.parseInt(o.toString().trim()); }
        catch (Exception e) { return def; }
    }

    /** 日志/提示里的空值占位 */
    private static String safe(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }

    private static String truncateNote(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * 直接修改打卡时间（超管专属，页面上不产生"已修正"标记）。
     * <p>
     * 与「异常修正」的区别：修正写 att_status_fix 覆盖判定，页面会显示"已修正"；
     * 本方法直接改写 att_record.punch_time，日汇总/看板是实时计算的，改完立即按新时间重算。
     * 注意必须同步重推 punch_type——判定按 punch_type 精确匹配时段，只改时间不改类型会"改了不生效"。
     * 后端仍写操作审计（att_op_log），仅具备 oplog.view 的账号可查。
     */
    @Transactional
    public Map<String, Object> updatePunchTime(Long id, LocalDateTime newTime, String reason, String operator) {
        if (id == null) throw new IllegalArgumentException("记录ID不能为空");
        AttRecord rec = recordMapper.selectById(id);
        if (rec == null) throw new IllegalArgumentException("打卡记录不存在或已被删除");
        if (newTime == null) throw new IllegalArgumentException("新打卡时间不能为空");
        if (newTime.getYear() <= 2000) throw new IllegalArgumentException("打卡时间不能早于 2000 年");
        if (newTime.isAfter(LocalDateTime.now().plusMinutes(5))) {
            throw new IllegalArgumentException("打卡时间不能晚于当前时间");
        }

        LocalDateTime oldTime = rec.getPunchTime();
        Map<String, Object> r = new LinkedHashMap<>();
        if (newTime.equals(oldTime)) {
            r.put("changed", false);
            r.put("id", id);
            r.put("punchTime", oldTime);
            r.put("punchType", rec.getPunchType());
            return r;
        }

        AttRecord dup = recordMapper.findByPersonTime(rec.getAttNumber(), newTime);
        if (dup != null && !Objects.equals(dup.getId(), id)) {
            throw new IllegalArgumentException("该人员在此时间已有另一条打卡记录，请先处理重复记录");
        }

        AttPerson person = personService.getByAttNumber(rec.getAttNumber());
        String dept = person != null && person.getDepartment() != null
            ? person.getDepartment() : rec.getDepartment();
        AttRule rule = ruleEngine.resolveRule(dept, rec.getAttNumber(), newTime.toLocalDate());
        List<AttRulePeriod> periods = rule == null
            ? Collections.emptyList() : ruleEngine.getRulePeriods(rule.getId());
        String newType = ruleEngine.judgePunchType(newTime, rule, periods);

        rec.setPunchTime(newTime);
        rec.setPunchType(newType);
        // 不能用 updateById：MyBatis-Plus 默认跳过 null 字段，judge 返回 null（窗口外）时
        // 类型根本写不进去，库里残留旧固化值，导致记录页与判定持续分叉、重算永不幂等
        recordMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttRecord>()
            .eq(AttRecord::getId, id)
            .set(AttRecord::getPunchTime, newTime)
            .set(AttRecord::getPunchType, newType));

        // 外部考勤投影记录：联动镜像标记 MANUAL_EDITED，避免下次同步把人工改的时间静默改回
        if (zkMirrorMapper != null && ZkAttendanceProjectionService.SOURCE_ZK_API.equals(rec.getSource())
            && rec.getExternalId() != null && !rec.getExternalId().isBlank()) {
            String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String note = "人工修改打卡时间 " + oldTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + " → " + newTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + (reason == null || reason.isBlank() ? "" : "；原因：" + safe(reason));
            zkMirrorMapper.updateProjection(rec.getExternalId(), id,
                ZkAttendanceProjectionService.STATE_MANUAL_EDITED, truncateNote(note, 500), now);
        }
        r.put("changed", true);
        r.put("id", id);
        r.put("personName", rec.getPersonName());
        r.put("attNumber", rec.getAttNumber());
        r.put("oldTime", oldTime);
        r.put("punchTime", newTime);
        r.put("punchType", newType);
        r.put("reason", reason);
        r.put("operator", operator);
        return r;
    }

    /**
     * 补卡（超管专属）：为「当天没有任何打卡记录」的人员新增一条打卡记录。
     * <p>
     * 与相邻能力的边界（三者互补，不能互相替代）：
     * <ul>
     *   <li><b>改时间</b>（{@link #updatePunchTime}）：记录已存在，改它的时刻；</li>
     *   <li><b>修正</b>（att_status_fix）：不改原始数据，只把异常状态标记为正常——导出/对账仍是缺卡；</li>
     *   <li><b>补卡</b>（本方法）：原记录根本不存在（外出未刷卡、设备漏采、忘带卡），真实补一条，
     *       参与判定、日汇总与导出。source=SUPPLEMENT 与设备卡/白名单卡明确区分，便于事后识别。</li>
     * </ul>
     * 时间必须在规则窗口内：窗口外的卡按既定口径不参与判定，补了也是无效数据，故直接拒绝并提示。
     */
    @Transactional
    public Map<String, Object> supplement(String attNumber, LocalDateTime punchTime, String reason, String operator) {
        if (attNumber == null || attNumber.isBlank()) throw new IllegalArgumentException("考勤号不能为空");
        if (punchTime == null) throw new IllegalArgumentException("打卡时间不能为空");
        punchTime = punchTime.withNano(0);
        if (punchTime.getYear() <= 2000) throw new IllegalArgumentException("打卡时间不能早于 2000 年");
        if (punchTime.isAfter(LocalDateTime.now().plusMinutes(5))) {
            throw new IllegalArgumentException("打卡时间不能晚于当前时间");
        }

        AttPerson person = personService.getByAttNumber(attNumber);
        if (person == null) throw new IllegalArgumentException("考勤号不存在：" + attNumber);

        AttRecord dup = recordMapper.findByPersonTime(attNumber, punchTime);
        if (dup != null) {
            throw new IllegalArgumentException("该人员在该时间已有打卡记录，请直接用「改时间」或换一个时刻");
        }

        AttRule rule = ruleEngine.resolveRule(person.getDepartment(), attNumber, punchTime.toLocalDate());
        List<AttRulePeriod> periods = rule == null
            ? Collections.emptyList() : ruleEngine.getRulePeriods(rule.getId());
        String punchType = ruleEngine.judgePunchType(punchTime, rule, periods);
        if (punchType == null) {
            throw new IllegalArgumentException("该时间不在任何打卡窗口内，补录后也不会参与判定。"
                + "请按规则窗口内的时刻补录（如上午 08:30、下午 17:30）");
        }

        AttRecord rec = new AttRecord();
        rec.setPersonId(person.getId());
        rec.setPersonName(person.getName());
        rec.setAttNumber(attNumber);
        rec.setDepartment(person.getDepartment());
        rec.setPunchTime(punchTime);
        rec.setPunchType(punchType);
        rec.setHasMask(0);
        rec.setTemperature(0);
        rec.setSource("SUPPLEMENT");
        // 序列号带上操作人时间戳，便于在原始数据里区分人工补录
        rec.setSerialNo("SUPP-" + attNumber + "-" + punchTime
            .format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
        recordMapper.insert(rec);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", rec.getId());
        r.put("personName", person.getName());
        r.put("attNumber", attNumber);
        r.put("punchTime", punchTime);
        r.put("punchType", punchType);
        r.put("reason", reason);
        r.put("operator", operator);
        return r;
    }

    /**
     * 按当前规则重算指定日期范围内打卡记录的 punch_type（超管专属）。
     * <p>
     * 背景：punch_type 在打卡入库时固化，之后修订规则（改时段/换作息）不会自动更新历史记录，
     * 导致记录页展示与日汇总实时判定分叉（如旧判定逻辑留下的「12 点的上午签到卡」）。
     * 判定口径与 {@link #updatePunchTime} 完全一致：resolveRule(按人按日) → judgePunchType。
     * <ul>
     *   <li>白名单产物（source=EXEMPT）跳过：其时间是按签到/签退窗生成的，不属于真实打卡；</li>
     *   <li>judge 返回 null 的记录（窗口外/无规则可依）punch_type 置 null，与改时间行为一致——
     *       不参与判定统计，仅记录页显示「未匹配」；</li>
     *   <li>规则一次查出、periods 按 ruleId 缓存，避免逐条回表。</li>
     * </ul>
     * 返回统计 {scanned, changed, cleared, samples}；samples 最多保留 20 条变更明细供审计展示。
     */
    @Transactional
    public Map<String, Object> recalcPunchType(LocalDate start, LocalDate end, String operator) {
        if (start == null || end == null) throw new IllegalArgumentException("开始/结束日期不能为空");
        if (start.isAfter(end)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (start.plusDays(366).isBefore(end)) throw new IllegalArgumentException("重算范围最长 366 天，请缩小日期区间");

        List<AttRecord> rows = recordMapper.selectList(
            new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttRecord>()
                .ge(AttRecord::getPunchTime, start.atStartOfDay())
                .lt(AttRecord::getPunchTime, end.plusDays(1).atStartOfDay())
                .ne(AttRecord::getSource, "EXEMPT"));
        java.util.List<AttRule> rules = ruleEngine.listActive();
        Map<Long, List<AttRulePeriod>> periodCache = new java.util.HashMap<>();

        int changed = 0, cleared = 0;
        List<Map<String, Object>> samples = new ArrayList<>();
        for (AttRecord rec : rows) {
            LocalDate day = rec.getPunchTime().toLocalDate();
            AttPerson person = personService.getByAttNumber(rec.getAttNumber());
            String dept = person != null && person.getDepartment() != null
                ? person.getDepartment() : rec.getDepartment();
            AttRule rule = ruleEngine.pick(rules, dept, rec.getAttNumber(), day);
            if (rule == null) continue; // 无规则可依：保持原类型，不臆造
            List<AttRulePeriod> periods = periodCache.computeIfAbsent(rule.getId(),
                id -> ruleEngine.getRulePeriods(id));
            String newType = ruleEngine.judgePunchType(rec.getPunchTime(), rule, periods);
            if (Objects.equals(newType, rec.getPunchType())) continue;
            boolean toNull = newType == null;
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", rec.getId());
            s.put("attNumber", rec.getAttNumber());
            s.put("personName", rec.getPersonName());
            s.put("punchTime", rec.getPunchTime());
            s.put("oldType", rec.getPunchType());
            s.put("newType", newType);
            if (samples.size() < 20) samples.add(s);
            rec.setPunchType(newType);
            // 显式 set 允许写 null：judge 返回 null（窗口外）时必须真正清掉旧固化值
            recordMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttRecord>()
                .eq(AttRecord::getId, rec.getId())
                .set(AttRecord::getPunchType, newType));
            changed++;
            if (toNull) cleared++;
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("scanned", rows.size());
        r.put("changed", changed);
        r.put("cleared", cleared);
        r.put("samples", samples);
        r.put("operator", operator);
        r.put("range", start + " ~ " + end);
        return r;
    }
}

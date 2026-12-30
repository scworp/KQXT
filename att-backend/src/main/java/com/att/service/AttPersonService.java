package com.att.service;

import com.att.entity.AttPerson;
import com.att.mapper.AttPersonMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class AttPersonService {

    private final AttPersonMapper personMapper;
    private final com.att.mapper.AttRecordMapper recordMapper;
    private final com.att.mapper.AttWhitelistMapper whitelistMapper;
    private final com.att.mapper.AttStatusFixMapper statusFixMapper;
    private final com.att.mapper.AttUserMapper userMapper;

    /** 可选注入：二级部门筛选展开（单测直接 new 时为 null，退化为精确匹配） */
    @Autowired(required = false)
    private AttDepartmentService departmentService;

    public AttPersonService(AttPersonMapper personMapper,
                            com.att.mapper.AttRecordMapper recordMapper,
                            com.att.mapper.AttWhitelistMapper whitelistMapper,
                            com.att.mapper.AttStatusFixMapper statusFixMapper,
                            com.att.mapper.AttUserMapper userMapper) {
        this.personMapper = personMapper;
        this.recordMapper = recordMapper;
        this.whitelistMapper = whitelistMapper;
        this.statusFixMapper = statusFixMapper;
        this.userMapper = userMapper;
    }

    /**
     * 改考勤号时的联动迁移。
     * <p>
     * 考勤号是打卡记录、白名单、人工修正、登录账号四处的人员关联键（都是冗余快照）。
     * 只改人员档案会让这四处全部指向旧号：历史记录变成查不到的"无主数据"、白名单不再给该人生成打卡、
     * 之前做的修正失效、员工自助也看不到自己。因此必须四处一起迁移，并在同一事务内完成。
     * <p>
     * 关键预检：若目标号在打卡记录里已经存在（旧设备遗留、或此前用该号建过又被删的人员留下的记录），
     * 迁移会撞 {@code (att_number, punch_time)} 唯一索引。这种情况直接拒绝并说明条数，
     * 让管理员改用另一个号或先清理，而不是抛一个看不懂的数据库异常。
     *
     * @return 迁移摘要：changed=是否改了号，records/whitelist/fixes/users=各表迁移条数
     */
    @org.springframework.transaction.annotation.Transactional
    public java.util.Map<String, Object> updateWithAttNumberMigration(AttPerson person) {
        java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
        AttPerson old = person.getId() == null ? null : personMapper.selectById(person.getId());
        // 归入「数据保留人员」固定部门：强制登记离职（不随请求把状态改回在职）
        applyArchiveDeptRule(person, old);
        String oldAtt = old == null ? null : old.getAttNumber();
        String newAtt = person.getAttNumber();
        boolean changed = newAtt != null && !newAtt.isBlank()
            && oldAtt != null && !oldAtt.isBlank() && !oldAtt.equals(newAtt);

        if (!changed) {
            summary.put("changed", false);
            personMapper.updateById(person);
            syncDeptAfterChange(person.getAttNumber(), old == null ? null : old.getDepartment(),
                person.getDepartment(), summary);
            return summary;
        }

        Long orphanRecords = recordMapper.selectCount(
            new LambdaQueryWrapper<com.att.entity.AttRecord>()
                .eq(com.att.entity.AttRecord::getAttNumber, newAtt));
        if (orphanRecords != null && orphanRecords > 0) {
            throw new IllegalArgumentException("新考勤号 " + newAtt + " 下已有 " + orphanRecords
                + " 条历史打卡记录（可能来自已删除人员或旧设备遗留）。迁移会与这些记录冲突，"
                + "请改用其他考勤号，或先删除这些记录后再试。");
        }

        int records = recordMapper.update(null, new LambdaUpdateWrapper<com.att.entity.AttRecord>()
            .eq(com.att.entity.AttRecord::getAttNumber, oldAtt)
            .set(com.att.entity.AttRecord::getAttNumber, newAtt));
        int whitelist = whitelistMapper.update(null, new LambdaUpdateWrapper<com.att.entity.AttWhitelist>()
            .eq(com.att.entity.AttWhitelist::getAttNumber, oldAtt)
            .set(com.att.entity.AttWhitelist::getAttNumber, newAtt));
        int fixes = statusFixMapper.update(null, new LambdaUpdateWrapper<com.att.entity.AttStatusFix>()
            .eq(com.att.entity.AttStatusFix::getAttNumber, oldAtt)
            .set(com.att.entity.AttStatusFix::getAttNumber, newAtt));
        int users = userMapper.update(null, new LambdaUpdateWrapper<com.att.entity.AttUser>()
            .eq(com.att.entity.AttUser::getAttNumber, oldAtt)
            .set(com.att.entity.AttUser::getAttNumber, newAtt));

        personMapper.updateById(person);

        summary.put("changed", true);
        summary.put("oldAttNumber", oldAtt);
        summary.put("newAttNumber", newAtt);
        summary.put("records", records);
        summary.put("whitelist", whitelist);
        summary.put("fixes", fixes);
        summary.put("users", users);
        syncDeptAfterChange(newAtt, old == null ? null : old.getDepartment(), person.getDepartment(), summary);
        return summary;
    }

    /**
     * 人员档案部门变更后，把其历史打卡记录与日汇总上的部门快照对齐到新部门（2026-12-24 方案 A）。
     * <p>
     * 背景：记录上的 department 是打卡入库那一刻的档案部门快照。以前改人员部门只改 att_person，
     * 历史记录仍停在旧部门 —— 记录页/筛选/导出显示旧部门，而判定、日汇总、看板按新部门算，同一个人两处归属不一致。
     * 现在改为：档案部门一变，立即把该人全部历史记录（att_record）与日汇总处置标记（att_daily）回写为新部门，
     * 其余读取路径无需改动即可全员一致。
     * <p>
     * 特例（归档）：转入系统固定部门「数据保留人员」时<b>不</b>回写 —— 归档只是把人移出考勤统计，
     * 历史记录仍应保留其原部门（否则按原部门核对时对不上，且会把归档部门混进考勤记录）；从归档部门移出到
     * 新部门时照常回写（把此前"数据保留人员"的记录改回新部门）。
     *
     * @param attNumber 变更后的考勤号（改号迁移场景传新号）
     * @param oldDept   变更前档案部门
     * @param newDept   变更后档案部门；null/空白视为未传部门（不改）
     * @param summary   把 deptChanged/oldDepartment/newDepartment/deptRecords/deptDaily/deptSyncSkipped 回填给调用方
     */
    private void syncDeptAfterChange(String attNumber, String oldDept, String newDept, Map<String, Object> summary) {
        if (summary == null || newDept == null || newDept.isBlank()) return;
        String oldNorm = oldDept == null ? "" : oldDept.trim();
        String newNorm = newDept.trim();
        if (oldNorm.equals(newNorm)) return;
        summary.put("deptChanged", true);
        summary.put("oldDepartment", oldDept);
        summary.put("newDepartment", newDept);
        if (AttStatusService.ARCHIVE_DEPT.equals(newNorm)) {
            summary.put("deptSyncSkipped", "ARCHIVE");
            summary.put("deptRecords", 0);
            summary.put("deptDaily", 0);
            return;
        }
        if (attNumber == null || attNumber.isBlank()) {
            summary.put("deptRecords", 0);
            summary.put("deptDaily", 0);
            return;
        }
        summary.put("deptRecords", personMapper.syncRecordDepartment(attNumber, newDept));
        summary.put("deptDaily", personMapper.syncDailyDepartment(attNumber, newDept));
    }

    public Page<AttPerson> page(int page, int size, String keyword, String department) {
        return page(page, size, keyword, department, false);
    }

    /**
     * @param includeDeleted true=同时返回已软删除人员（用于"恢复人员"场景）
     */
    public Page<AttPerson> page(int page, int size, String keyword, String department, boolean includeDeleted) {
        return page(page, size, keyword, department, includeDeleted, null, null, null);
    }

    public Page<AttPerson> page(int page, int size, String keyword, String department, boolean includeDeleted,
                                Integer status, Boolean hasLeave) {
        return page(page, size, keyword, department, includeDeleted, status, hasLeave, null);
    }

    /**
     * @param includeDeleted true=同时返回已软删除人员（用于"恢复人员"场景）
     * @param status         null=不限；1=在职；0=停用/离职
     * @param hasLeave       null=不限；true=仅离职（status=0 且登记了离职日期）；false=仅纯停用
     * @param exempt         true=仅当前生效免考勤人员（在职 + attendance_exempt=1 + 今天在生效区间内），
     *                       与 stats().exempt 及 AttStatusService.isExemptOn 同口径
     */
    public Page<AttPerson> page(int page, int size, String keyword, String department, boolean includeDeleted,
                                Integer status, Boolean hasLeave, Boolean exempt) {
        // 分页参数兜底：size 不设上限时，传 100000 会把整张人员表一次性返回
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 500);
        LambdaQueryWrapper<AttPerson> wrapper = new LambdaQueryWrapper<>();
        if (!includeDeleted) {
            wrapper.eq(AttPerson::getDeleted, 0);
        }
        if (status != null && (status == 0 || status == 1)) {
            wrapper.eq(AttPerson::getStatus, status);
        }
        if (hasLeave != null) {
            if (hasLeave) {
                wrapper.isNotNull(AttPerson::getLeaveDate).ne(AttPerson::getLeaveDate, "");
            } else {
                wrapper.and(w -> w.isNull(AttPerson::getLeaveDate).or().eq(AttPerson::getLeaveDate, ""));
            }
        }
        if (Boolean.TRUE.equals(exempt)) {
            wrapper.eq(AttPerson::getStatus, 1)
                   .eq(AttPerson::getAttendanceExempt, 1)
                   .apply("(exempt_start IS NULL OR exempt_start = '' OR exempt_start <= date('now','localtime'))")
                   .apply("(exempt_end IS NULL OR exempt_end = '' OR exempt_end >= date('now','localtime'))");
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like(AttPerson::getName, kw)
                    .or().like(AttPerson::getAttNumber, kw));
        }
        if (department != null && !department.isBlank()) {
            // 选一级部门时含其下所有二级部门；二级或历史名称精确匹配
            List<String> names = AttDepartmentService.expandNames(departmentService, department);
            if (names.size() == 1) wrapper.eq(AttPerson::getDepartment, names.get(0));
            else if (!names.isEmpty()) wrapper.in(AttPerson::getDepartment, names);
        }
        // 已删除的排在后面，避免与在职人员混排
        wrapper.orderByAsc(AttPerson::getDeleted)
               .orderByAsc(AttPerson::getDepartment).orderByAsc(AttPerson::getName);
        Page<AttPerson> result = personMapper.selectPage(new Page<>(p, s), wrapper);
        fillLastPunchTime(result.getRecords());
        return result;
    }

    /**
     * 回填「最后一次打卡时间」与距今天数。
     * <p>
     * 口径（2026-12-25 用户拍板）：<b>启用中的白名单人员</b>取最后一次自动生成（EXEMPT 视同出勤）的时间，
     * 不再从"最后一次打卡"的异常天数暴露白名单身份；<b>其他人员</b>仍取最后一次真实打卡
     * （排除 EXEMPT 自动卡，避免掩盖真实缺勤）。
     * 当前页/花名册涉及的考勤号批量查询，走 uq_record_person_time 覆盖索引，无 N+1。
     */
    public void fillLastPunchTime(List<AttPerson> persons) {
        if (persons == null || persons.isEmpty()) return;
        List<String> nums = persons.stream().map(AttPerson::getAttNumber)
            .filter(n -> n != null && !n.isBlank()).distinct().toList();
        // 启用中的白名单考勤号（白名单表数据量极小，一次全量读出即可）
        Set<String> whitelisted = new HashSet<>();
        for (com.att.entity.AttWhitelist w : whitelistMapper.selectList(
                new LambdaQueryWrapper<com.att.entity.AttWhitelist>()
                    .eq(com.att.entity.AttWhitelist::getEnabled, 1))) {
            if (w != null && Integer.valueOf(1).equals(w.getEnabled())
                    && w.getAttNumber() != null && !w.getAttNumber().isBlank()) {
                whitelisted.add(w.getAttNumber().trim());
            }
        }
        Map<String, LocalDateTime> lastByNum = new HashMap<>();
        // 白名单人员：含 EXEMPT 自动生成卡；其他人员：排除 EXEMPT 只看真实打卡
        collectLastPunch(lastByNum,
            nums.stream().filter(whitelisted::contains).toList(), true);
        collectLastPunch(lastByNum,
            nums.stream().filter(n -> !whitelisted.contains(n)).toList(), false);
        LocalDate today = LocalDate.now();
        for (AttPerson p : persons) {
            LocalDateTime last = lastByNum.get(p.getAttNumber());
            p.setLastPunchTime(last);
            p.setLastPunchIdleDays(last == null ? null
                : (int) ChronoUnit.DAYS.between(last.toLocalDate(), today));
        }
    }

    /**
     * 分批取最后一次打卡时间写入 out。
     *
     * @param includeExempt true=含白名单自动生成卡（EXEMPT，白名单人员用）；false=只看真实打卡
     */
    private void collectLastPunch(Map<String, LocalDateTime> out, List<String> nums, boolean includeExempt) {
        for (int i = 0; i < nums.size(); i += 500) {
            List<String> batch = nums.subList(i, Math.min(i + 500, nums.size()));
            List<Map<String, Object>> rows = includeExempt
                ? recordMapper.selectLastPunchByAttNumbers(batch)
                : recordMapper.selectLastRealPunchByAttNumbers(batch);
            for (Map<String, Object> row : rows) {
                Object t = row.get("punch_time");
                Object n = row.get("att_number");
                if (t == null || n == null) continue;
                String s = String.valueOf(t).trim().replace(' ', 'T');
                if (s.length() > 19) s = s.substring(0, 19);
                try {
                    out.put(String.valueOf(n), LocalDateTime.parse(s));
                } catch (Exception ignored) { /* 非法时间格式忽略 */ }
            }
        }
    }

    /**
     * 恢复已软删除人员。
     * <p>
     * 考勤号不会被新人员占用——{@code att_number} 的唯一索引包含已删除行，
     * 所以软删期间不存在同号的在职人员，恢复不会触发唯一冲突。
     *
     * @return false 表示人员不存在或本就不在删除状态
     */
    public boolean restore(Long id) {
        AttPerson p = personMapper.selectById(id);
        if (p == null || !Integer.valueOf(1).equals(p.getDeleted())) return false;
        AttPerson u = new AttPerson();
        u.setId(id);
        u.setDeleted(0);
        u.setStatus(1);   // 恢复为在职，管理员可再按需停用
        return personMapper.updateById(u) > 0;
    }

    /**
     * 人员统计：总人员、在职、离职、停用、已删除、当前生效免考勤，以及「实际参与打卡考勤」人数。
     * <p>
     * 免考勤人数与 {@link #page} 的 exempt=true 完全同口径：在职 + attendance_exempt=1 + 今天在生效区间内。
     * 实际参与打卡考勤 = 在职人员中至少有 1 条打卡记录（任意来源，含白名单自动生成的 EXEMPT 视同出勤卡），
     * 与 {@link #page} 一致支持选一级部门时含其下所有二级部门；"未分配部门"按空值匹配。
     */
    public Map<String, Object> stats(String department) {
        List<String> names = null;
        boolean unassigned = false;
        if (department != null && !department.isBlank()) {
            String d = department.trim();
            if (AttStatusService.UNASSIGNED_DEPT.equals(d)) {
                unassigned = true;
            } else {
                names = AttDepartmentService.expandNames(departmentService, d);
            }
        }
        Map<String, Object> row = personMapper.stats(names, unassigned);
        if (row == null) row = Collections.emptyMap();
        int total = intOf(row.get("total"));
        int active = intOf(row.get("active"));
        int attended = intOf(row.get("attended"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("active", active);
        out.put("leaved", intOf(row.get("leaved")));
        out.put("suspended", intOf(row.get("suspended")));
        out.put("deleted", intOf(row.get("deleted")));
        out.put("exempt", intOf(row.get("exempt")));
        out.put("attended", attended);
        out.put("noPunch", Math.max(0, active - attended));
        return out;
    }

    private static int intOf(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    public List<AttPerson> listAll() {
        return personMapper.selectList(
            new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getDeleted, 0)
                .orderByAsc(AttPerson::getDepartment)
                .orderByAsc(AttPerson::getName)
        );
    }

    public List<String> listDepartments() {
        List<AttPerson> all = listAll();
        return all.stream()
                .map(AttPerson::getDepartment)
                .filter(d -> d != null && !d.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    public AttPerson getById(Long id) {
        return personMapper.selectById(id);
    }

    public AttPerson getByAttNumber(String attNumber) {
        return personMapper.selectOne(
            new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber)
                .eq(AttPerson::getDeleted, 0)
        );
    }

    /**
     * 按考勤号批量查人员档案（**含已软删除**），供记录页标注"人员已删除/已离职"使用。
     * <p>
     * 记录页展示的是 att_record 里的历史打卡，人员档案可能已经被删：
     * 不查 deleted=1 的行，页面就只能显示一个查不到人的姓名，管理员会当成数据错乱。
     */
    public java.util.Map<String, AttPerson> mapByAttNumbers(java.util.Collection<String> attNumbers) {
        java.util.Map<String, AttPerson> map = new java.util.HashMap<>();
        if (attNumbers == null || attNumbers.isEmpty()) return map;
        List<AttPerson> list = personMapper.selectList(
            new LambdaQueryWrapper<AttPerson>()
                .in(AttPerson::getAttNumber, attNumbers)
        );
        for (AttPerson p : list) {
            if (p.getAttNumber() != null) map.putIfAbsent(p.getAttNumber(), p);
        }
        return map;
    }

    /** 外部考勤同步自动建立的占位人员来源标记（便于筛选清理，不覆盖手工/设备/导入人员） */
    public static final String SOURCE_ZK_SYNC = "ZK_SYNC";

    /**
     * 外部考勤同步专用：仅在人员不存在时建立占位档案，并标注 source=ZK_SYNC。
     * 软删除/已存在人员不在此方法恢复或修改，由调用方判断后再决定。
     */
    public AttPerson createZkPlaceholder(String name, String attNumber, String department) {
        if (attNumber == null || attNumber.isBlank()) {
            throw new IllegalArgumentException("考勤号码不能为空");
        }
        AttPerson p = new AttPerson();
        p.setName(name == null || name.isBlank() ? attNumber : name);
        p.setAttNumber(attNumber);
        p.setDepartment(department);
        p.setStatus(1);
        p.setDeleted(0);
        p.setSource(SOURCE_ZK_SYNC);
        // 若外部同步给的部门就是固定档案部门，同样按归档处理
        applyArchiveDeptRule(p, null);
        personMapper.insert(p);
        return p;
    }

    /** 含已删除记录的唯一性检查（att_number 上有唯一索引） */
    public AttPerson getByAttNumberAny(String attNumber) {
        return personMapper.selectOne(
            new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, attNumber)
                .last("LIMIT 1")
        );
    }

    /**
     * 按姓名查在职人员（导入姓名兜底匹配用）。
     * 返回 0 个或多个同名人员时的判定由调用方完成：0=全新人员；多个=同名歧义，不自动归属。
     */
    public List<AttPerson> listActiveByName(String name) {
        if (name == null || name.isBlank()) return Collections.emptyList();
        return personMapper.selectList(
            new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getName, name.trim())
                .eq(AttPerson::getDeleted, 0)
        );
    }

    /**
     * 姓名匹配候选用：全部未删除人员（含停用/离职——候选仍要能选到停用人员，排序看 status）。
     */
    public List<AttPerson> listMatchable() {
        return personMapper.selectList(new LambdaQueryWrapper<AttPerson>()
            .eq(AttPerson::getDeleted, 0));
    }

    /**
     * 若某考勤号已无任何引用（打卡记录、白名单、人工修正、登录账号）则软删除该人员。
     * <p>
     * 用于「导入归属纠正」：占位人员记录迁走后清理空档案，避免人员管理里残留无数据的空人员；
     * 只要还有任何一处引用就保留，绝不误删仍有历史数据的人员。
     *
     * @return true=已无引用（本次软删或原本已删除）；false=仍有引用保留或人员不存在
     */
    @Transactional
    public boolean deleteIfUnreferenced(String attNumber) {
        if (attNumber == null || attNumber.isBlank()) return false;
        AttPerson p = getByAttNumberAny(attNumber.trim());
        if (p == null) return false;
        if (Integer.valueOf(1).equals(p.getDeleted())) return true;
        long records = count(recordMapper.selectCount(new LambdaQueryWrapper<com.att.entity.AttRecord>()
            .eq(com.att.entity.AttRecord::getAttNumber, attNumber.trim())));
        long whitelist = count(whitelistMapper.selectCount(new LambdaQueryWrapper<com.att.entity.AttWhitelist>()
            .eq(com.att.entity.AttWhitelist::getAttNumber, attNumber.trim())));
        long fixes = count(statusFixMapper.selectCount(new LambdaQueryWrapper<com.att.entity.AttStatusFix>()
            .eq(com.att.entity.AttStatusFix::getAttNumber, attNumber.trim())));
        long users = count(userMapper.selectCount(new LambdaQueryWrapper<com.att.entity.AttUser>()
            .eq(com.att.entity.AttUser::getAttNumber, attNumber.trim())));
        if (records + whitelist + fixes + users > 0) return false;
        return delete(p.getId());
    }

    private static long count(Long v) {
        return v == null ? 0L : v;
    }

    /**
     * 「数据保留人员」固定部门规则：归入该部门即视为归档，强制登记离职
     * （status=0 + 离职日期），不再纳入打卡考勤统计；离职日期及之前的历史考勤照常保留。
     * <p>
     * 对新建、编辑（含批量导入）统一生效，防止「只改部门不改状态」导致归档人员仍被每天判缺卡。
     * 人员从该部门移出时不自动恢复在职，需管理员明确改回在职/复职。
     *
     * @param p   待写入的人员
     * @param old 数据库中的原记录（新建传 null）
     */
    public static void applyArchiveDeptRule(AttPerson p, AttPerson old) {
        if (p == null) return;
        String dept = p.getDepartment() != null ? p.getDepartment()
            : (old != null ? old.getDepartment() : null);
        if (dept == null || !AttStatusService.ARCHIVE_DEPT.equals(dept.trim())) return;
        p.setStatus(0);
        if (p.getLeaveDate() == null && (old == null || old.getLeaveDate() == null)) {
            p.setLeaveDate(LocalDate.now());
        }
    }

    /** 人员当前是否归入「数据保留人员」固定部门（判断时以数据库记录为准） */
    public static boolean isInArchiveDept(AttPerson p) {
        return p != null && p.getDepartment() != null
            && AttStatusService.ARCHIVE_DEPT.equals(p.getDepartment().trim());
    }

    public boolean save(AttPerson person) {
        applyArchiveDeptRule(person, null);
        return personMapper.insert(person) > 0;
    }

    public boolean update(AttPerson person) {
        AttPerson old = person.getId() == null ? null : personMapper.selectById(person.getId());
        applyArchiveDeptRule(person, old);
        boolean ok = personMapper.updateById(person) > 0;
        if (ok) {
            syncDeptAfterChange(person.getAttNumber() != null ? person.getAttNumber()
                    : (old == null ? null : old.getAttNumber()),
                old == null ? null : old.getDepartment(), person.getDepartment(), new LinkedHashMap<>());
        }
        return ok;
    }

    /**
     * 删除人员并联动停用其白名单条目。
     * <p>
     * 两件事必须在同一事务里：只删人员不停白名单，白名单定时任务会继续给一个已删除的人
     * 生成「视同出勤」的假打卡；反之先停白名单再删人员失败，白名单就白白失效了。
     * 原来这两步散落在 Controller 里，中间失败就是半成品状态。
     *
     * @return 影响行数 &gt; 0 表示删除成功
     */
    @Transactional
    public boolean deleteWithWhitelist(Long id) {
        AttPerson p = personMapper.selectById(id);
        boolean ok = delete(id);
        if (!ok || p == null || p.getAttNumber() == null) return ok;
        // 只按考勤号停用仍在启用的条目，已停用的不重复写（保留其原始 updateTime 语义）
        List<com.att.entity.AttWhitelist> list = whitelistMapper.selectList(
            new LambdaQueryWrapper<com.att.entity.AttWhitelist>()
                .eq(com.att.entity.AttWhitelist::getAttNumber, p.getAttNumber())
                .eq(com.att.entity.AttWhitelist::getEnabled, 1));
        for (com.att.entity.AttWhitelist w : list) {
            com.att.entity.AttWhitelist upd = new com.att.entity.AttWhitelist();
            upd.setId(w.getId());
            upd.setEnabled(0);
            upd.setUpdateTime(java.time.LocalDateTime.now());
            whitelistMapper.updateById(upd);
        }
        return true;
    }

    public boolean delete(Long id) {
        AttPerson p = new AttPerson();
        p.setId(id);
        p.setDeleted(1);
        return personMapper.updateById(p) > 0;
    }

    public boolean toggleStatus(Long id, int status) {
        return toggleStatus(id, status, null);
    }

    /**
     * 状态切换（含离职登记）。
     * <ul>
     *   <li>status=0：停用/离职。带 leaveDate（YYYY-MM-DD）登记为离职——离职当天（含）之前仍计入统计；
     *       不带则为纯停用（长假暂停），不计入任何日期；</li>
     *   <li>status=1：启用（复职）。离职日期一并清除——复职后按在职重新纳入全部统计。</li>
     * </ul>
     */
    public boolean toggleStatus(Long id, int status, String leaveDate) {
        if (status == 1) {
            AttPerson cur = personMapper.selectById(id);
            if (isInArchiveDept(cur)) {
                throw new IllegalArgumentException("该人员归在系统固定部门「" + AttStatusService.ARCHIVE_DEPT
                    + "」，不纳入打卡考勤统计；如需恢复考勤，请先将其调整到其他部门");
            }
        }
        if (status == 0) {
            AttPerson p = new AttPerson();
            p.setId(id);
            p.setStatus(0);
            if (leaveDate != null && !leaveDate.isBlank()) {
                p.setLeaveDate(LocalDate.parse(leaveDate.trim()));
            }
            return personMapper.updateById(p) > 0;
        }
        // 启用：updateById 跳过 null 字段清不掉离职日期，须用 UpdateWrapper 显式置 NULL
        return personMapper.update(null,
            new LambdaUpdateWrapper<AttPerson>().eq(AttPerson::getId, id)
                .set(AttPerson::getStatus, 1)
                .set(AttPerson::getLeaveDate, null)) > 0;
    }

    /**
     * 设置/取消「免考勤」（经领导批准不参与日常打卡考核）。
     * <p>
     * 口径：启用后免考勤区间内不计入应出勤（日汇总/看板/异常/出勤率自动跳过，不产生缺卡/迟到行），
     * 但在职身份与人数统计不变，历史/偶发打卡记录照常保留但不参与考核。
     * 到期后自动恢复考核，无需手工取消。
     * <p>
     * 启用时自动停用该人启用中的白名单条目：免考勤人员本就不该有自动生成的视同出勤卡，
     * 两套机制互斥（否则白名单会在免考勤人员身上继续造卡）。
     * 必须用 LambdaUpdateWrapper 显式 set：MyBatis-Plus updateById 默认跳过 null，取消时清不掉日期与原因。
     *
     * @return {exempt, start, end, whitelistDisabled}
     */
    @Transactional
    public Map<String, Object> setExempt(Long id, boolean exempt, LocalDate start, LocalDate end, String reason) {
        AttPerson p = personMapper.selectById(id);
        if (p == null || Integer.valueOf(1).equals(p.getDeleted())) {
            throw new IllegalArgumentException("人员不存在或已删除");
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        LambdaUpdateWrapper<AttPerson> uw = new LambdaUpdateWrapper<AttPerson>().eq(AttPerson::getId, id);
        if (exempt) {
            if (!Integer.valueOf(1).equals(p.getStatus())) {
                throw new IllegalArgumentException("仅在职人员可设置免考勤（已离职/停用人员本就不计入考勤）");
            }
            LocalDate s = start != null ? start : LocalDate.now();
            if (end != null && end.isBefore(s)) {
                throw new IllegalArgumentException("免考勤结束日期不能早于开始日期");
            }
            String r = reason == null ? null : reason.trim();
            if (r != null && r.length() > 200) r = r.substring(0, 200);
            uw.set(AttPerson::getAttendanceExempt, 1)
                .set(AttPerson::getExemptStart, s)
                .set(AttPerson::getExemptEnd, end)
                .set(AttPerson::getExemptReason, r == null || r.isEmpty() ? null : r);
            personMapper.update(null, uw);

            int disabled = 0;
            if (p.getAttNumber() != null && !p.getAttNumber().isBlank()) {
                List<com.att.entity.AttWhitelist> list = whitelistMapper.selectList(
                    new LambdaQueryWrapper<com.att.entity.AttWhitelist>()
                        .eq(com.att.entity.AttWhitelist::getAttNumber, p.getAttNumber())
                        .eq(com.att.entity.AttWhitelist::getEnabled, 1));
                for (com.att.entity.AttWhitelist w : list) {
                    com.att.entity.AttWhitelist upd = new com.att.entity.AttWhitelist();
                    upd.setId(w.getId());
                    upd.setEnabled(0);
                    upd.setUpdateTime(java.time.LocalDateTime.now());
                    whitelistMapper.updateById(upd);
                    disabled++;
                }
            }
            summary.put("exempt", true);
            summary.put("start", s.toString());
            summary.put("end", end == null ? null : end.toString());
            summary.put("whitelistDisabled", disabled);
        } else {
            uw.set(AttPerson::getAttendanceExempt, 0)
                .set(AttPerson::getExemptStart, null)
                .set(AttPerson::getExemptEnd, null)
                .set(AttPerson::getExemptReason, null);
            personMapper.update(null, uw);
            summary.put("exempt", false);
        }
        return summary;
    }

    /**
     * 从设备数据自动创建/更新人员（设备同步场景，允许覆盖姓名与部门）
     */
    public AttPerson autoCreateOrUpdate(String name, String attNumber, String department) {
        return autoCreateOrUpdate(name, attNumber, department, true);
    }

    /**
     * 自动创建/更新人员。
     * <p>
     * 注意必须用 {@link #getByAttNumberAny}（含已软删除行）做存在性判断：
     * {@code att_number} 上的唯一索引覆盖全部行，若只查 deleted=0，软删人员会被误判为"不存在"，
     * 随后 insert 撞唯一约束，调用方（导入/推送）把异常当作重复而静默跳过，
     * 导致该人记录永久无法补录且无任何错误提示。此处改为"命中即恢复"。
     *
     * @param overwriteProfile true=用来源数据覆盖已有姓名/部门（设备同步，设备端为准）；
     *                         false=仅补空缺字段，不覆盖已有非空主数据（批量导入，避免脏数据污染人事台账）
     */
    public AttPerson autoCreateOrUpdate(String name, String attNumber, String department, boolean overwriteProfile) {
        if (attNumber == null || attNumber.isBlank()) {
            throw new IllegalArgumentException("考勤号码不能为空");
        }
        AttPerson existing = getByAttNumberAny(attNumber);
        if (existing != null) {
            boolean dirty = false;
            // 曾软删除的人员：恢复在职，否则其打卡记录会挂在"已删除"人员上并被统计忽略
            if (Integer.valueOf(1).equals(existing.getDeleted())) {
                existing.setDeleted(0);
                dirty = true;
            }
            if (name != null && !name.isBlank() && !name.equals(existing.getName())) {
                if (overwriteProfile || existing.getName() == null || existing.getName().isBlank()) {
                    existing.setName(name);
                    dirty = true;
                }
            }
            String oldDept = existing.getDepartment();
            boolean deptChanged = false;
            if (department != null && !department.isBlank() && !department.equals(existing.getDepartment())) {
                if (overwriteProfile || existing.getDepartment() == null || existing.getDepartment().isBlank()) {
                    existing.setDepartment(department);
                    dirty = true;
                    deptChanged = true;
                }
            }
            if (dirty) {
                personMapper.updateById(existing);
                if (deptChanged) {
                    // 设备同步覆盖了既有部门时同样回写历史记录，避免与档案口径再次分裂
                    syncDeptAfterChange(existing.getAttNumber(), oldDept, existing.getDepartment(),
                        new LinkedHashMap<>());
                }
            }
            return existing;
        }
        AttPerson p = new AttPerson();
        p.setName(name);
        p.setAttNumber(attNumber);
        p.setDepartment(department);
        p.setStatus(1);
        p.setDeleted(0);
        personMapper.insert(p);
        return p;
    }

    /** 判断该考勤号码是否为已软删除人员（导入前置判断，用于统计"已恢复"数量） */
    public boolean isSoftDeleted(String attNumber) {
        AttPerson p = getByAttNumberAny(attNumber);
        return p != null && Integer.valueOf(1).equals(p.getDeleted());
    }
}

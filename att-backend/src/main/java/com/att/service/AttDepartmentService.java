package com.att.service;

import com.att.entity.AttDepartment;
import com.att.entity.AttRule;
import com.att.mapper.AttDepartmentMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRuleMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 部门管理：部门名称的唯一可信来源，支持一级/二级两层。
 * <p>
 * 层级设计：{@code att_department.parent_id} 为空=一级，指向一级 id=二级，不允许三级。
 * 人员档案 {@code att_person.department} 仍存「叶子部门名称」（挂二级即存二级名），
 * 因此考勤规则、导入导出、日汇总、看板等既有按部门名匹配的逻辑全部天然按二级部门工作，无需改造。
 * 筛选时选一级部门由 {@link #expandNames(String)} 展开为「一级 + 其所有二级」，实现含下级查询。
 */
@Service
public class AttDepartmentService {

    private final AttDepartmentMapper mapper;
    private final AttPersonMapper personMapper;
    private final AttRuleMapper ruleMapper;

    public AttDepartmentService(AttDepartmentMapper mapper, AttPersonMapper personMapper, AttRuleMapper ruleMapper) {
        this.mapper = mapper;
        this.personMapper = personMapper;
        this.ruleMapper = ruleMapper;
    }

    /** 全量部门（带直属/含下级人数、层级、上级名称，供前端组装树） */
    public List<AttDepartment> listWithCount() {
        List<AttDepartment> all = mapper.listWithCount();
        Map<Long, AttDepartment> byId = new LinkedHashMap<>();
        for (AttDepartment d : all) byId.put(d.getId(), d);
        for (AttDepartment d : all) {
            int level = 1;
            String parentName = null;
            if (d.getParentId() != null) {
                AttDepartment p = byId.get(d.getParentId());
                level = (p == null || p.getParentId() == null) ? 2 : 3;
                parentName = p == null ? null : p.getName();
            }
            d.setLevel(level);
            d.setParentName(parentName);
            if (d.getMemberCount() == null) d.setMemberCount(0);
            if (d.getChildCount() == null) d.setChildCount(0);
            if (d.getTotalMemberCount() == null) d.setTotalMemberCount(d.getMemberCount());
        }
        return all;
    }

    /** 启用中的部门名称（人员编辑下拉用；一级 + 二级均可选） */
    public List<String> listEnabledNames() {
        return mapper.selectList(new LambdaQueryWrapper<AttDepartment>()
                .eq(AttDepartment::getEnabled, 1)
                .orderByAsc(AttDepartment::getSort)
                .orderByAsc(AttDepartment::getName))
            .stream().map(AttDepartment::getName).collect(Collectors.toList());
    }

    /**
     * 部门筛选展开：选一级部门时包含其所有二级部门（含停用二级的历史人员）；
     * 二级部门或不在部门表中的历史名称按精确匹配返回。
     * <p>
     * 「未分配部门」是虚拟选项，原样返回，由调用方按空值处理。
     */
    /** 单测等未装配 Spring 容器时的空安全包装：service 为 null 则退化为精确匹配 */
    public static List<String> expandNames(AttDepartmentService service, String name) {
        if (service == null) {
            return name == null || name.isBlank() ? List.of() : List.of(name.trim());
        }
        return service.expandNames(name);
    }

    public List<String> expandNames(String name) {
        if (name == null || name.isBlank()) return List.of();
        String trimmed = name.trim();
        if (AttStatusService.UNASSIGNED_DEPT.equals(trimmed)) return List.of(trimmed);
        AttDepartment d = byName(trimmed);
        if (d == null || d.getParentId() != null) return List.of(trimmed);
        List<String> names = new ArrayList<>();
        names.add(trimmed);
        for (AttDepartment c : mapper.listChildren(d.getId())) {
            if (!names.contains(c.getName())) names.add(c.getName());
        }
        return names;
    }

    /**
     * 新增/修改部门。name 唯一，重名视为修改同一部门（幂等友好）。
     * <p>
     * 必须在一个事务里：改名要同步改所有规则的适用范围（{@link #renameRuleScope}）与人员档案部门，
     * 停用一级部门要级联停用二级，避免「部门已改名/停用、人员与规则仍挂在旧口径」的静默失效。
     */
    @Transactional
    public AttDepartment saveOrUpdate(AttDepartment d) {
        String name = d.getName() == null ? "" : d.getName().trim();
        if (name.isEmpty()) throw new IllegalArgumentException("部门名称不能为空");
        if (name.length() > 50) throw new IllegalArgumentException("部门名称过长（最多 50 字）");
        // 系统固定部门：不可编辑、停用、调整层级，也不允许把其他部门改名成它（仅当它尚未存在时允许新增）
        if (AttStatusService.ARCHIVE_DEPT.equals(name) && d.getId() != null) {
            throw new IllegalArgumentException("「" + AttStatusService.ARCHIVE_DEPT
                + "」是系统固定部门，不可编辑、停用或调整层级；人员转入后自动登记离职，不再纳入考勤统计");
        }
        if (d.getId() != null) {
            AttDepartment cur0 = mapper.selectById(d.getId());
            if (cur0 != null && AttStatusService.ARCHIVE_DEPT.equals(cur0.getName())) {
                throw new IllegalArgumentException("「" + AttStatusService.ARCHIVE_DEPT
                    + "」是系统固定部门，不可编辑、停用或调整层级；人员转入后自动登记离职，不再纳入考勤统计");
            }
        }
        AttDepartment existing = byName(name);
        if (AttStatusService.ARCHIVE_DEPT.equals(name) && existing != null) {
            throw new IllegalArgumentException("「" + AttStatusService.ARCHIVE_DEPT
                + "」是系统固定部门，不可编辑、停用或调整层级；人员转入后自动登记离职，不再纳入考勤统计");
        }
        if (existing != null && (d.getId() == null || !d.getId().equals(existing.getId()))) {
            throw new IllegalArgumentException("部门「" + name + "」已存在");
        }
        if (d.getId() == null) {
            // 新增：校验上级部门
            Long parentId = validateParent(d.getParentId(), null);
            if (existing == null) {
                d.setName(name);
                d.setParentId(parentId);
                if (d.getSort() == null) d.setSort(mapper.maxSortOfParent(d.getParentId()) + 1);
                if (d.getEnabled() == null) d.setEnabled(1);
                mapper.insert(d);
                renumberSameLevel(d.getParentId(), d.getId(), d.getSort());
                return d;
            }
            // 新增时若同名部门已停用 → 直接复活
            existing.setEnabled(1);
            existing.setParentId(parentId);
            if (d.getSort() != null) existing.setSort(d.getSort());
            mapper.updateById(existing);
            renumberSameLevel(existing.getParentId(), existing.getId(), existing.getSort());
            return existing;
        }
        AttDepartment cur = mapper.selectById(d.getId());
        if (cur == null) throw new IllegalArgumentException("部门不存在");
        String oldName = cur.getName() == null ? "" : cur.getName();

        // 编辑层级：未显式传 detachParent 时保留原 parentId（避免启停等操作误改层级）
        Long targetParentId = cur.getParentId();
        if (Boolean.TRUE.equals(d.getDetachParent())) {
            targetParentId = null;
        } else if (d.getParentId() != null) {
            targetParentId = validateParent(d.getParentId(), cur.getId());
        }
        Integer oldEnabled = cur.getEnabled();

        cur.setName(name);
        cur.setParentId(targetParentId);
        if (d.getSort() != null) cur.setSort(d.getSort());
        if (d.getEnabled() != null) cur.setEnabled(d.getEnabled());
        mapper.updateById(cur);
        // 同父级按目标序号连续重排：设 1 即排第一，序号始终 1..N 不跳号
        renumberSameLevel(cur.getParentId(), cur.getId(), cur.getSort());

        if (!oldName.equals(name)) {
            renameRuleScope(oldName, name);
            renamePersonDepartment(oldName, name);
        }        // 一级部门停用时级联停用其下二级部门（启用不自动启用二级，避免误开）
        if (targetParentId == null && oldEnabled != null && oldEnabled == 1
                && cur.getEnabled() != null && cur.getEnabled() == 0) {
            cascadeDisableChildren(cur.getId());
        }
        return cur;
    }

    /** 校验上级部门：必须存在、启用、本身是一级部门，且不能形成三级或自引用 */
    private Long validateParent(Long parentId, Long selfId) {
        if (parentId == null) return null;
        if (selfId != null && selfId.equals(parentId)) {
            throw new IllegalArgumentException("上级部门不能是自己");
        }
        AttDepartment parent = mapper.selectById(parentId);
        if (parent == null) throw new IllegalArgumentException("上级部门不存在");
        if (parent.getEnabled() != null && parent.getEnabled() == 0) {
            throw new IllegalArgumentException("上级部门「" + parent.getName() + "」已停用，请先启用");
        }
        if (parent.getParentId() != null) {
            throw new IllegalArgumentException("部门最多支持两级：二级部门「" + parent.getName() + "」下不能再建子部门");
        }
        if (selfId != null) {
            List<AttDepartment> childrenDepts = mapper.listChildren(selfId);
            if (!childrenDepts.isEmpty()) {
                throw new IllegalArgumentException("「" + mapper.selectById(selfId).getName()
                    + "」下已有 " + childrenDepts.size() + " 个二级部门，不能改为二级部门（不允许三级）");
            }
        }
        return parentId;
    }

    /**
     * 同父级部门按目标序号连续重排（1..N）。
     * <p>
     * 把 movedId 从原位置取出，插入到目标序号位置，其余部门按原相对顺序前后挪动并重新编号。
     * 这样「设 1 = 排第一」「设 3 = 排第三」，且不会产生并列或跳号（简单 +1 顺延会让序号不断膨胀）。
     */
    private void renumberSameLevel(Long parentId, Long movedId, Integer targetSort) {
        List<AttDepartment> siblings = mapper.listSiblings(parentId);
        if (siblings == null || siblings.isEmpty()) return;
        AttDepartment moved = null;
        List<AttDepartment> ordered = new ArrayList<>();
        for (AttDepartment s : siblings) {
            if (movedId != null && movedId.equals(s.getId())) moved = s;
            else ordered.add(s);
        }
        if (moved == null) return;
        int idx = Math.max(0, Math.min((targetSort == null ? 1 : targetSort) - 1, ordered.size()));
        ordered.add(idx, moved);
        for (int i = 0; i < ordered.size(); i++) {
            AttDepartment s = ordered.get(i);
            int want = i + 1;
            if (s.getSort() == null || s.getSort() != want) {
                mapper.updateSort(s.getId(), want);
                s.setSort(want);
            }
        }
    }

    private void cascadeDisableChildren(Long parentId) {
        mapper.cascadeDisableChildren(parentId);
    }

    /**
     * 部门改名后同步规则的适用范围。
     * <p>
     * 规则按部门名匹配（人员调部门能自动跟随，这是按名字绑定的好处），但改名不会自动跟随：
     * 不同步就会出现「部门已改名、规则仍挂在旧名上」的静默失效——规则显示启用，实际一个人都不匹配。
     */
    private void renameRuleScope(String oldName, String newName) {
        if (oldName.isBlank()) return;
        List<AttRule> rules = ruleMapper.selectList(new LambdaQueryWrapper<AttRule>()
            .eq(AttRule::getScopeType, "DEPT").eq(AttRule::getDeleted, 0));
        for (AttRule r : rules) {
            List<String> parts = AttRuleEngine.splitScope(r.getScopeValue());
            if (!parts.contains(oldName)) continue;
            List<String> replaced = parts.stream()
                .map(v -> v.equals(oldName) ? newName : v)
                .distinct().collect(Collectors.toList());
            AttRule upd = new AttRule();
            upd.setId(r.getId());
            upd.setScopeValue(String.join(",", replaced));
            ruleMapper.updateById(upd);
        }
    }

    /**
     * 部门改名后同步人员档案部门 + 历史打卡记录/日汇总上的部门快照（2026-12-24 方案 A：口径统一）。
     * 只同步仍挂在旧名下的快照（改名前的历史记录本应显示旧名，改名后自然应显示新名）；
     * 若不同步记录，记录页仍显示旧部门名，而部门下拉已是新名 —— 选新名筛不到任何历史记录。
     */
    private void renamePersonDepartment(String oldName, String newName) {
        if (oldName.isBlank() || oldName.equals(newName)) return;
        mapper.renamePersonDepartment(oldName, newName);
        mapper.renameRecordDepartment(oldName, newName);
        mapper.renameDailyDepartment(oldName, newName);
    }

    /**
     * 删除部门：有下级二级部门或任何在职人员挂靠时拒绝（只能停用），防止人员档案/层级悬空。
     * 同时清理规则适用范围中对本部门的引用；若某规则只挂这一个部门，删除会让规则变空、静默失效，故拒绝。
     * <p>
     * 必须在一个事务里：{@link #detachRuleScope} 是逐条改规则的，若改到中途撞上「独占引用」而抛异常，
     * 没有事务的话前面已改的规则不会回滚 —— 用户看到「删不掉」，实际已有规则被悄悄摘掉了引用，
     * 该部门人员改用全局规则，判定结果变了却无任何痕迹。
     */
    @Transactional
    public void delete(Long id) {
        AttDepartment d = mapper.listWithCount().stream()
            .filter(x -> x.getId().equals(id)).findFirst().orElse(null);
        if (d == null) return;
        if (AttStatusService.ARCHIVE_DEPT.equals(d.getName())) {
            throw new IllegalArgumentException("「" + AttStatusService.ARCHIVE_DEPT + "」是系统固定部门，不可删除");
        }
        List<AttDepartment> children = mapper.listChildren(id);
        if (!children.isEmpty()) {
            throw new IllegalArgumentException("部门「" + d.getName() + "」下还有 " + children.size()
                + " 个二级部门，请先删除或调整其上级部门");
        }
        int members = d.getParentId() == null
            ? (d.getTotalMemberCount() == null ? 0 : d.getTotalMemberCount())
            : (d.getMemberCount() == null ? 0 : d.getMemberCount());
        if (members > 0) {
            throw new IllegalArgumentException("部门「" + d.getName() + "」下还有 " + members
                + " 名在职人员，不能删除；如需下线请改用「停用」");
        }
        detachRuleScope(d.getName());
        mapper.deleteById(id);
    }

    /** 从规则适用范围里摘掉某部门；摘完会变空则拒绝，避免规则变成「启用但匹配 0 人」 */
    private void detachRuleScope(String deptName) {
        List<AttRule> rules = ruleMapper.selectList(new LambdaQueryWrapper<AttRule>()
            .eq(AttRule::getScopeType, "DEPT").eq(AttRule::getDeleted, 0));
        for (AttRule r : rules) {
            List<String> parts = AttRuleEngine.splitScope(r.getScopeValue());
            if (!parts.contains(deptName)) continue;
            List<String> rest = parts.stream().filter(v -> !v.equals(deptName)).collect(Collectors.toList());
            if (rest.isEmpty()) {
                throw new IllegalArgumentException("部门「" + deptName + "」正被规则「" + r.getRuleName()
                    + "」独占引用，删除后该规则将不再匹配任何人员。请先在规则里改用其他部门，或直接删除该规则。");
            }
            AttRule upd = new AttRule();
            upd.setId(r.getId());
            upd.setScopeValue(String.join(",", rest));
            ruleMapper.updateById(upd);
        }
    }

    private AttDepartment byName(String name) {
        return mapper.listWithCount().stream()
            .filter(d -> name.equals(d.getName())).findFirst().orElse(null);
    }

    /**
     * 历史记录部门校正：预览差异（按 记录部门 -> 档案部门 分组统计条数）。
     * 排除档案仍在「数据保留人员」归档部门的人员（归档 ≠ 调岗，历史记录保留原部门）。
     */
    public List<Map<String, Object>> fixPreview() {
        return mapper.listFixPreview(AttStatusService.ARCHIVE_DEPT);
    }

    /**
     * 历史记录部门校正：执行（把记录上的部门快照对齐到人员档案当前部门；排除归档人员）。
     * @return 修正的记录条数
     */
    public int fixRecords() {
        return mapper.fixRecordDepartments(AttStatusService.ARCHIVE_DEPT);
    }

    /** 历史记录部门校正：联动对齐 att_daily 上的部门快照（排除归档人员） */
    public int fixDailyRecords() {
        return mapper.fixDailyDepartments(AttStatusService.ARCHIVE_DEPT);
    }
}

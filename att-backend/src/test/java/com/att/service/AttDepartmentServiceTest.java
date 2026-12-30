package com.att.service;

import com.att.entity.AttDepartment;
import com.att.entity.AttPerson;
import com.att.entity.AttRule;
import com.att.mapper.AttDepartmentMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRuleMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 二级部门层级与筛选展开测试。
 * <p>
 * 口径：最多两级（parent_id 指向一级）；人员档案存叶子部门名；
 * 选一级部门筛选时展开为「一级 + 其所有二级」；改名联动规则与人员档案；
 * 停用一级级联停用二级；有子部门或人员的部门禁止删除。
 */
class AttDepartmentServiceTest {

    private AttDepartmentMapper deptMapper;
    private AttPersonMapper personMapper;
    private AttRuleMapper ruleMapper;
    private AttDepartmentService service;

    private final Map<Long, AttDepartment> store = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong(1);
    /** 模拟在职人员：考勤号 -> 部门名 */
    private final Map<String, String> activePersons = new LinkedHashMap<>();
    private final List<AttRule> rules = new ArrayList<>();

    @BeforeEach
    void setUp() {
        deptMapper = mock(AttDepartmentMapper.class);
        personMapper = mock(AttPersonMapper.class);
        ruleMapper = mock(AttRuleMapper.class);
        store.clear();
        activePersons.clear();
        rules.clear();
        seq.set(1);

        when(deptMapper.listWithCount()).thenAnswer(inv -> {
            List<AttDepartment> out = new ArrayList<>();
            for (AttDepartment d : store.values()) {
                AttDepartment c = new AttDepartment();
                c.setId(d.getId()); c.setName(d.getName()); c.setSort(d.getSort());
                c.setEnabled(d.getEnabled()); c.setParentId(d.getParentId());
                int direct = 0, total = 0;
                for (String dept : activePersons.values()) {
                    if (dept.equals(d.getName())) { direct++; total++; }
                    else if (d.getParentId() == null && hasChildNamed(d.getId(), dept)) total++;
                }
                c.setMemberCount(direct);
                c.setTotalMemberCount(total);
                c.setChildCount((int) store.values().stream().filter(x -> d.getId().equals(x.getParentId())).count());
                out.add(c);
            }
            return out;
        });
        when(deptMapper.selectById(anyLong())).thenAnswer(inv -> store.get(inv.getArgument(0, Long.class)));
        when(deptMapper.listChildren(anyLong())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0, Long.class);
            List<AttDepartment> out = new ArrayList<>();
            for (AttDepartment d : store.values()) if (pid.equals(d.getParentId())) out.add(d);
            return out;
        });
        when(deptMapper.insert(any(AttDepartment.class))).thenAnswer(inv -> {
            AttDepartment d = inv.getArgument(0, AttDepartment.class);
            d.setId(seq.getAndIncrement());
            store.put(d.getId(), d);
            return 1;
        });
        when(deptMapper.updateById(any(AttDepartment.class))).thenAnswer(inv -> {
            AttDepartment d = inv.getArgument(0, AttDepartment.class);
            store.put(d.getId(), d);
            return 1;
        });
        when(deptMapper.deleteById(anyLong())).thenAnswer(inv -> {
            store.remove(inv.getArgument(0, Long.class));
            return 1;
        });
        when(ruleMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(rules));
        when(ruleMapper.updateById(any(AttRule.class))).thenAnswer(inv -> {
            AttRule r = inv.getArgument(0, AttRule.class);
            rules.stream().filter(x -> x.getId().equals(r.getId())).findFirst().ifPresent(x -> x.setScopeValue(r.getScopeValue()));
            return 1;
        });
        when(deptMapper.maxSortOfParent(any())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0, Long.class);
            return store.values().stream()
                .filter(d -> pid == null ? d.getParentId() == null : pid.equals(d.getParentId()))
                .mapToInt(d -> d.getSort() == null ? 0 : d.getSort()).max().orElse(0);
        });
        when(deptMapper.listSiblings(any())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0, Long.class);
            List<AttDepartment> out = new ArrayList<>();
            for (AttDepartment d : store.values()) {
                if (pid == null ? d.getParentId() == null : pid.equals(d.getParentId())) out.add(d);
            }
            out.sort(java.util.Comparator.comparingInt((AttDepartment d) -> d.getSort() == null ? 0 : d.getSort())
                .thenComparing(AttDepartment::getId));
            return out;
        });
        when(deptMapper.updateSort(anyLong(), anyInt())).thenAnswer(inv -> {
            AttDepartment d = store.get(inv.getArgument(0, Long.class));
            if (d != null) d.setSort(inv.getArgument(1, Integer.class));
            return 1;
        });
        doAnswer(inv -> {
            Long pid = inv.getArgument(0, Long.class);
            store.values().stream().filter(d -> pid.equals(d.getParentId()) && d.getEnabled() == 1)
                .forEach(d -> d.setEnabled(0));
            return 1;
        }).when(deptMapper).cascadeDisableChildren(anyLong());

        service = new AttDepartmentService(deptMapper, personMapper, ruleMapper);
    }

    private boolean hasChildNamed(Long parentId, String name) {
        return store.values().stream().anyMatch(d -> parentId.equals(d.getParentId()) && name.equals(d.getName()));
    }

    private AttDepartment add(String name, Long parentId) {
        AttDepartment d = new AttDepartment();
        d.setName(name); d.setParentId(parentId); d.setSort(0); d.setEnabled(1);
        return service.saveOrUpdate(d);
    }

    @Test
    void 新增一级与二级部门并计算层级人数() {
        AttDepartment root = add("办公室", null);
        AttDepartment child = add("文秘股", root.getId());
        activePersons.put("1001", "办公室");
        activePersons.put("1002", "文秘股");
        activePersons.put("1003", "文秘股");

        List<AttDepartment> all = service.listWithCount();
        AttDepartment r = all.stream().filter(d -> d.getId().equals(root.getId())).findFirst().orElseThrow();
        AttDepartment c = all.stream().filter(d -> d.getId().equals(child.getId())).findFirst().orElseThrow();
        assertEquals(1, r.getLevel());
        assertEquals(2, c.getLevel());
        assertEquals("办公室", c.getParentName());
        assertEquals(1, r.getMemberCount());
        assertEquals(3, r.getTotalMemberCount());
        assertEquals(1, r.getChildCount());
        assertEquals(2, c.getMemberCount());
    }

    @Test
    void 二级部门下不允许再建三级() {
        AttDepartment root = add("办公室", null);
        AttDepartment child = add("文秘股", root.getId());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> add("文书组", child.getId()));
        assertTrue(ex.getMessage().contains("最多支持两级"));
    }

    @Test
    void 上级部门不存在或停用时拒绝() {
        assertThrows(IllegalArgumentException.class, () -> add("文秘股", 999L));
        AttDepartment root = add("办公室", null);
        root.setEnabled(0);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> add("文秘股", root.getId()));
        assertTrue(ex.getMessage().contains("已停用"));
    }

    @Test
    void 部门名称全局唯一() {
        add("办公室", null);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> add("办公室", null));
        assertTrue(ex.getMessage().contains("已存在"));
    }

    @Test
    void 改名联动规则范围与人员档案() {
        AttDepartment root = add("办公室", null);
        AttRule r = new AttRule();
        r.setId(1L); r.setScopeType("DEPT"); r.setScopeValue("办公室,人事股"); r.setDeleted(0);
        rules.add(r);
        AttDepartment upd = new AttDepartment();
        upd.setId(root.getId()); upd.setName("综合办公室");
        service.saveOrUpdate(upd);

        assertEquals("综合办公室", store.get(root.getId()).getName());
        assertEquals("综合办公室,人事股", rules.get(0).getScopeValue());
        verify(deptMapper).renamePersonDepartment("办公室", "综合办公室");
    }

    @Test
    void 停用一级部门级联停用二级部门() {
        AttDepartment root = add("办公室", null);
        AttDepartment child = add("文秘股", root.getId());
        AttDepartment upd = new AttDepartment();
        upd.setId(root.getId()); upd.setName(root.getName()); upd.setEnabled(0);
        service.saveOrUpdate(upd);

        assertEquals(0, store.get(root.getId()).getEnabled());
        assertEquals(0, store.get(child.getId()).getEnabled());
    }

    @Test
    void 有子部门或有在职人员时禁止删除() {
        AttDepartment root = add("办公室", null);
        AttDepartment child = add("文秘股", root.getId());
        IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
            () -> service.delete(root.getId()));
        assertTrue(ex1.getMessage().contains("二级部门"));

        activePersons.put("1002", "文秘股");
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
            () -> service.delete(child.getId()));
        assertTrue(ex2.getMessage().contains("在职人员"));

        activePersons.clear();
        assertDoesNotThrow(() -> service.delete(child.getId()));
        assertFalse(store.containsKey(child.getId()));
    }

    @Test
    void 二级部门可转为一级部门_有下级的一级不可降为二级() {
        AttDepartment root = add("办公室", null);
        AttDepartment other = add("后勤股", null);
        AttDepartment child = add("文秘股", root.getId());

        // 有二级部门的一级不能降为二级（不允许三级）
        AttDepartment down = new AttDepartment();
        down.setId(root.getId()); down.setName(root.getName()); down.setParentId(other.getId());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> service.saveOrUpdate(down));
        assertTrue(ex.getMessage().contains("不允许三级"));

        // 二级部门可转为一级
        AttDepartment detach = new AttDepartment();
        detach.setId(child.getId()); detach.setName(child.getName()); detach.setDetachParent(true);
        service.saveOrUpdate(detach);
        assertNull(store.get(child.getId()).getParentId());
    }

    @Test
    void 筛选展开_一级含所有二级_二级与未知名精确() {
        AttDepartment root = add("办公室", null);
        add("文秘股", root.getId());
        add("档案股", root.getId());

        assertEquals(List.of("办公室", "文秘股", "档案股"), service.expandNames("办公室"));
        assertEquals(List.of("文秘股"), service.expandNames("文秘股"));
        assertEquals(List.of("历史旧部门"), service.expandNames("历史旧部门"));
        assertEquals(List.of(AttStatusService.UNASSIGNED_DEPT),
            service.expandNames(AttStatusService.UNASSIGNED_DEPT));
        assertEquals(List.of(), service.expandNames(""));
    }

    @Test
    void 编辑排序设1时同父级顺延且不影响其他父级() {
        AttDepartment a = add("甲", null);
        AttDepartment b = add("乙", null);
        AttDepartment c = add("丙", null);
        AttDepartment child = add("丙股", c.getId());
        a.setSort(1); b.setSort(2); c.setSort(3); child.setSort(2);

        AttDepartment upd = new AttDepartment();
        upd.setId(c.getId()); upd.setName(c.getName()); upd.setSort(1);
        service.saveOrUpdate(upd);

        assertEquals(1, store.get(c.getId()).getSort());
        assertEquals(2, store.get(a.getId()).getSort());
        assertEquals(3, store.get(b.getId()).getSort());
        assertEquals(2, store.get(child.getId()).getSort());
    }

    @Test
    void 新增部门未指定排序时默认排同父级末尾() {
        AttDepartment a = add("甲", null);
        a.setSort(1);
        AttDepartment b = new AttDepartment();
        b.setName("乙"); b.setEnabled(1);
        AttDepartment saved = service.saveOrUpdate(b);
        assertEquals(2, saved.getSort());
    }

    @Test
    void 空安全包装在未装配容器时退化为精确匹配() {
        assertEquals(List.of("办公室"), AttDepartmentService.expandNames(null, "办公室"));
        assertEquals(List.of(), AttDepartmentService.expandNames(null, null));
    }

    @Test
    void 数据保留人员部门可新建但不可编辑停用或删除() {
        AttDepartment archive = add(AttStatusService.ARCHIVE_DEPT, null);
        assertNotNull(archive.getId());

        // 编辑名称
        AttDepartment rename = new AttDepartment();
        rename.setId(archive.getId()); rename.setName("改名后");
        assertThrows(IllegalArgumentException.class, () -> service.saveOrUpdate(rename));
        // 停用/调整层级
        AttDepartment disable = new AttDepartment();
        disable.setId(archive.getId()); disable.setName(AttStatusService.ARCHIVE_DEPT);
        disable.setEnabled(0); disable.setSort(1);
        assertThrows(IllegalArgumentException.class, () -> service.saveOrUpdate(disable));
        // 删除
        assertThrows(IllegalArgumentException.class, () -> service.delete(archive.getId()));
        // 其他部门改名为固定部门名
        AttDepartment other = add("办公室", null);
        AttDepartment steal = new AttDepartment();
        steal.setId(other.getId()); steal.setName(AttStatusService.ARCHIVE_DEPT);
        assertThrows(IllegalArgumentException.class, () -> service.saveOrUpdate(steal));
        // 原记录未被改动
        assertEquals(AttStatusService.ARCHIVE_DEPT, store.get(archive.getId()).getName());
        assertEquals(1, store.get(archive.getId()).getEnabled());
    }
}

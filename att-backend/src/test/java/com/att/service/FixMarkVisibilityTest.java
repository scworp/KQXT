package com.att.service;

import com.att.common.Perms;
import com.att.common.Roles;
import com.att.entity.AttHoliday;
import com.att.entity.AttPerson;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttStatusFix;
import com.att.entity.AttUser;
import com.att.mapper.AttDailyMapper;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttUserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「已修正」标记按账号授权隐藏单测（P 方案 / P-a 全部门生效）。
 * <p>
 * 锁定口径：fix.mark.hide 授权账号的记录页手工单条修正（origin=RECORD_FIX）
 * 对 VIEWER、EMPLOYEE 以及未获授权的 MANAGER 均不可见；核销导入 / 集体外出 /
 * 异常处置 / 超管经办 / 总开关关闭时维持原有可见性。
 */
class FixMarkVisibilityTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 7); // 周一
    private static final String ATT = "1001";

    static {
        // 单测环境无 MyBatis 启动流程，先初始化实体列缓存，LambdaQueryWrapper 才能渲染 SQL 并填充参数
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), AttUser.class);
    }

    private AttStatusFixMapper fixMapper;
    private AttConfigService configService;
    private PermService permService;
    private AttStatusService statusService;
    private FixMarkVisibilityService visibility;

    private final Map<String, AttUser> users = new HashMap<>();
    private final Set<String> markHideHolders = new HashSet<>();
    private boolean enabled = true;

    @BeforeEach
    void setUp() {
        AttRecordMapper recordMapper = mock(AttRecordMapper.class);
        AttPersonMapper personMapper = mock(AttPersonMapper.class);
        AttRulePeriodMapper periodMapper = mock(AttRulePeriodMapper.class);
        AttRuleMapper ruleMapper = mock(AttRuleMapper.class);
        AttHolidayMapper holidayMapper = mock(AttHolidayMapper.class);
        fixMapper = mock(AttStatusFixMapper.class);
        AttDailyMapper dailyMapper = mock(AttDailyMapper.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);
        configService = mock(AttConfigService.class);
        permService = mock(PermService.class);

        users.clear();
        markHideHolders.clear();
        enabled = true;
        addUser("admin", Roles.SUPER_ADMIN);
        addUser("zhm", Roles.MANAGER);
        addUser("panchao", Roles.MANAGER);
        addUser("viewer1", Roles.VIEWER);
        addUser("emp1", Roles.EMPLOYEE);
        markHideHolders.add("zhm");

        when(userMapper.selectOne(any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(0);
            if (arg instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> w) {
                w.getSqlSegment(); // 触发参数填充
                Map<String, Object> params = w.getParamNameValuePairs();
                if (!params.isEmpty()) return users.get(String.valueOf(params.values().iterator().next()));
            }
            return null;
        });
        when(permService.effectiveOf(any(AttUser.class))).thenAnswer(inv -> {
            AttUser u = inv.getArgument(0);
            if (u == null) return Set.of();
            if (Roles.isSuperAdmin(u.getRole())) return Set.copyOf(Perms.ALL);
            return markHideHolders.contains(u.getUsername()) ? Set.of(Perms.FIX_MARK_HIDE) : Set.of();
        });
        when(configService.getBool(eq(AttConfigService.KEY_FIX_HIDE_ENABLED), anyBoolean()))
            .thenAnswer(inv -> enabled);

        AttRuleEngine engine = new AttRuleEngine(ruleMapper, periodMapper, personMapper);
        AttRule rule = new AttRule();
        rule.setId(1L);
        rule.setRuleName("GLOBAL");
        rule.setScopeType("GLOBAL");
        rule.setEnabled(1);
        rule.setDeleted(0);
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(1);
        p.setPeriodName("时段1");
        p.setNoJudge(0);
        p.setInStart(LocalTime.parse("08:00"));
        p.setInEnd(LocalTime.parse("09:00"));
        p.setOutStart(LocalTime.parse("17:00"));
        p.setOutEnd(LocalTime.parse("21:00"));

        AttPerson person = new AttPerson();
        person.setId(1001L);
        person.setAttNumber(ATT);
        person.setName("张三");
        person.setDepartment("行政审批局");
        person.setStatus(1);
        person.setDeleted(0);

        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(periodMapper.selectList(any())).thenReturn(List.of(p));
        when(holidayMapper.findByDate(any())).thenReturn(null);
        when(personMapper.selectOne(any())).thenReturn(person);
        when(personMapper.selectList(any())).thenReturn(List.of(person));
        when(fixMapper.selectByDates(anyList())).thenReturn(List.of());
        when(dailyMapper.selectOne(any())).thenReturn(null);
        when(recordMapper.selectByDateRange(any(), any())).thenReturn(List.of());

        visibility = new FixMarkVisibilityService(configService, permService, userMapper);
        statusService = new AttStatusService(recordMapper, personMapper, engine, ruleMapper,
            holidayMapper, fixMapper, dailyMapper, userMapper);
        statusService.setFixVisibility(visibility);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private void addUser(String username, String role) {
        AttUser u = new AttUser();
        u.setUsername(username);
        u.setRole(role);
        users.put(username, u);
    }

    private void as(String username, String role) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("username", username);
        req.setAttribute("role", role);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    private AttStatusFix fix(String fixUser, String origin) {
        AttStatusFix f = new AttStatusFix();
        f.setAttNumber(ATT);
        f.setDate(DAY.toString());
        f.setPeriod("1_IN");
        f.setPeriodNo(1);
        f.setKind("IN");
        f.setFixType("外出");
        f.setRemark("外出办事");
        f.setFixUser(fixUser);
        f.setOrigin(origin);
        return f;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> inPoint() {
        Map<String, Object> row = statusService.computePersonDay(ATT, "张三", "行政审批局", DAY, List.of());
        List<Map<String, Object>> pts = (List<Map<String, Object>>) row.get("points");
        return pts.stream().filter(pt -> Integer.valueOf(1).equals(pt.get("periodNo")) && "IN".equals(pt.get("kind")))
            .findFirst().orElseThrow();
    }

    private void assertHidden(Map<String, Object> pt) {
        assertEquals("NORMAL", pt.get("status"), "隐藏标记不得改变判定状态");
        assertFalse(Boolean.TRUE.equals(pt.get("fixed")), "查看者不应看到 fixed=true");
        assertNull(pt.get("fixType"));
        assertNull(pt.get("fixRemark"));
        assertNull(pt.get("fixUser"));
        assertNull(pt.get("fixTime"));
    }

    private void assertVisible(Map<String, Object> pt) {
        assertEquals("NORMAL", pt.get("status"));
        assertTrue(Boolean.TRUE.equals(pt.get("fixed")));
        assertEquals("外出", pt.get("fixType"));
        assertEquals("外出办事", pt.get("fixRemark"));
    }

    @Test
    @DisplayName("授权账号手工修正：查看员/员工/无授权考勤管理员均看不到已修正标签，授权者与超管可见")
    void authorizedRecordFixHiddenFromViewerEmployeeAndUngrantedManager() {
        when(fixMapper.selectByDates(anyList())).thenReturn(
            List.of(fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX)));

        for (String[] viewer : List.of(
            new String[]{"viewer1", Roles.VIEWER},
            new String[]{"emp1", Roles.EMPLOYEE},
            new String[]{"panchao", Roles.MANAGER},
            new String[]{"zhm", Roles.MANAGER})) {
            // zhm 自己持有该权限，能看穿；其余三者看不到
            as(viewer[0], viewer[1]);
            if ("zhm".equals(viewer[0])) assertVisible(inPoint());
            else assertHidden(inPoint());
        }
        as("admin", Roles.SUPER_ADMIN);
        assertVisible(inPoint());
    }

    @Test
    @DisplayName("无授权考勤管理员的手工修正不隐藏")
    void ungrantedManagerRecordFixRemainsVisible() {
        when(fixMapper.selectByDates(anyList())).thenReturn(
            List.of(fix("panchao", AttStatusFix.ORIGIN_RECORD_FIX)));
        as("viewer1", Roles.VIEWER);
        assertVisible(inPoint());
        as("panchao", Roles.MANAGER);
        assertVisible(inPoint());
    }

    @Test
    @DisplayName("核销导入/集体外出/异常处置：即使由授权账号经办，查看员仍能看到已修正标签")
    void otherOriginsRemainVisibleForViewer() {
        for (String origin : List.of(AttStatusFix.ORIGIN_BATCH_IMPORT,
            AttStatusFix.ORIGIN_OUTGOING, AttStatusFix.ORIGIN_EXCEPTION_HANDLE)) {
            when(fixMapper.selectByDates(anyList())).thenReturn(List.of(fix("zhm", origin)));
            as("viewer1", Roles.VIEWER);
            assertVisible(inPoint());
            as("panchao", Roles.MANAGER);
            assertVisible(inPoint());
            as("emp1", Roles.EMPLOYEE);
            assertVisible(inPoint());
        }
    }

    @Test
    @DisplayName("超管经办修正对任何非超管继续隐藏（含异常处置），超管本人可见")
    void adminFixHiddenFromAllNonAdmin() {
        for (String origin : List.of(AttStatusFix.ORIGIN_RECORD_FIX,
            AttStatusFix.ORIGIN_EXCEPTION_HANDLE, AttStatusFix.ORIGIN_BATCH_IMPORT)) {
            when(fixMapper.selectByDates(anyList())).thenReturn(List.of(fix("admin", origin)));
            for (String[] viewer : List.of(
                new String[]{"viewer1", Roles.VIEWER},
                new String[]{"emp1", Roles.EMPLOYEE},
                new String[]{"panchao", Roles.MANAGER},
                new String[]{"zhm", Roles.MANAGER})) {
                as(viewer[0], viewer[1]);
                assertHidden(inPoint());
            }
            as("admin", Roles.SUPER_ADMIN);
            assertVisible(inPoint());
        }
    }

    @Test
    @DisplayName("总开关关闭时授权账号手工修正恢复可见，超管经办仍隐藏")
    void masterSwitchOffRestoresVisibility() {
        enabled = false;
        when(fixMapper.selectByDates(anyList())).thenReturn(
            List.of(fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX)));
        as("viewer1", Roles.VIEWER);
        assertVisible(inPoint());
        as("panchao", Roles.MANAGER);
        assertVisible(inPoint());
        // 超管经办隐藏不受总开关影响
        when(fixMapper.selectByDates(anyList())).thenReturn(
            List.of(fix("admin", AttStatusFix.ORIGIN_EXCEPTION_HANDLE)));
        as("viewer1", Roles.VIEWER);
        assertHidden(inPoint());
    }

    @Test
    @DisplayName("存量无 origin 的修正维持升级前行为，不误隐藏")
    void legacyOriginNullRemainsVisible() {
        when(fixMapper.selectByDates(anyList())).thenReturn(List.of(fix("zhm", null)));
        as("viewer1", Roles.VIEWER);
        assertVisible(inPoint());
    }

    @Test
    @DisplayName("核销明细列表过滤口径与标签一致")
    void fixListFilterMatchesPointVisibility() {
        as("viewer1", Roles.VIEWER);
        assertFalse(visibility.canSeeHidden());
        assertTrue(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX), false, null));
        assertFalse(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_BATCH_IMPORT), false, null));
        assertFalse(visibility.shouldHideAuthorizedRecordFix(
            fix("panchao", AttStatusFix.ORIGIN_RECORD_FIX), false, null));

        as("panchao", Roles.MANAGER);
        assertTrue(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX), visibility.canSeeHidden(), null));

        as("zhm", Roles.MANAGER);
        assertTrue(visibility.canSeeHidden());
        assertFalse(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX), visibility.canSeeHidden(), null));

        as("admin", Roles.SUPER_ADMIN);
        assertTrue(visibility.canSeeHidden());
        assertFalse(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX), visibility.canSeeHidden(), null));

        enabled = false;
        as("viewer1", Roles.VIEWER);
        assertFalse(visibility.shouldHideAuthorizedRecordFix(
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX), false, null));
    }
}

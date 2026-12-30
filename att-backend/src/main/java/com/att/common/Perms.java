package com.att.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能点权限码（按钮级）。权限点清单在代码中集中维护，数据库只存"谁有什么"，
 * 避免配置出不存在或拼错的权限码。
 *
 * 命名约定：模块.动作 —— view/detail 为查看类，edit/create/delete/pull/handle/fix/export 为操作类。
 */
public final class Perms {

    private Perms() { }

    // ===== 数据查看 =====
    public static final String DASHBOARD_VIEW = "dashboard.view";
    public static final String RECORD_VIEW = "record.view";
    public static final String RECORD_DELETE = "record.delete";  // 删除原始打卡记录（默认仅超管；删除后进入 30 天回收站）
    /** 查看/恢复考勤回收站（默认仅超管；与删除分离，拥有删除权不再自动能恢复他人删除的记录） */
    public static final String RECORD_RESTORE = "record.restore";
    public static final String RECORD_TIME_EDIT = "record.time.edit"; // 直接改打卡时间（默认仅超管；页面不显示修正痕迹）
    public static final String RECORD_EXPORT = "record.export";
    public static final String DAILY_VIEW = "daily.view";
    public static final String DAILY_HANDLE = "daily.handle";
    public static final String EXCEPTION_VIEW = "exception.view";
    public static final String EXCEPTION_FIX = "exception.fix";
    public static final String MY_VIEW = "my.view";           // 自助查询「我的考勤」

    // ===== 考勤管理 =====
    public static final String PERSON_VIEW = "person.view";
    public static final String PERSON_EDIT = "person.edit";
    public static final String PERSON_DELETE = "person.delete";
    public static final String DEPARTMENT_VIEW = "department.view";
    public static final String DEPARTMENT_EDIT = "department.edit";
    public static final String DEVICE_VIEW = "device.view";
    public static final String DEVICE_EDIT = "device.edit";
    public static final String DEVICE_PULL = "device.pull";    // 抓取总开关/同步时机/手动拉取
    public static final String RULE_VIEW = "rule.view";
    public static final String RULE_EDIT = "rule.edit";
    public static final String WHITELIST_VIEW = "whitelist.view";
    public static final String WHITELIST_EDIT = "whitelist.edit";
    public static final String HOLIDAY_VIEW = "holiday.view";
    public static final String HOLIDAY_EDIT = "holiday.edit";
    public static final String IMPORT_RECORD = "import.record";

    // ===== 系统设置 =====
    public static final String USER_VIEW = "user.view";
    public static final String USER_CREATE = "user.create";
    public static final String USER_EDIT = "user.edit";
    public static final String USER_DELETE = "user.delete";
    public static final String USER_GRANT = "user.grant";      // 给账号配权限
    public static final String ROLE_TEMPLATE_EDIT = "role.template.edit"; // 维护角色权限模板
    public static final String OPLOG_VIEW = "oplog.view";
    public static final String SYSTEM_CONFIG = "system.config";  // 系统名称等全局配置（默认仅 ADMIN 模板持有）
    /** 手工修正痕迹对无权限查看者隐藏：按账号授权（该账号在记录页的单条手工修正对未持此权限者不可见；持此权限者可读） */
    public static final String FIX_MARK_HIDE = "fix.mark.hide";

    /** 全部权限点，按模块分组（用于校验与模板默认值） */
    public static final Map<String, List<String>> GROUPS = new LinkedHashMap<>();

    static {
        GROUPS.put("数据查看", List.of(DASHBOARD_VIEW, RECORD_VIEW, RECORD_DELETE, RECORD_RESTORE,
            RECORD_TIME_EDIT, RECORD_EXPORT, DAILY_VIEW, DAILY_HANDLE, EXCEPTION_VIEW, EXCEPTION_FIX, MY_VIEW));
        GROUPS.put("考勤管理", List.of(PERSON_VIEW, PERSON_EDIT, PERSON_DELETE,
            DEPARTMENT_VIEW, DEPARTMENT_EDIT, DEVICE_VIEW, DEVICE_EDIT, DEVICE_PULL,
            RULE_VIEW, RULE_EDIT, WHITELIST_VIEW, WHITELIST_EDIT, HOLIDAY_VIEW, HOLIDAY_EDIT,
            IMPORT_RECORD));
        GROUPS.put("系统设置", List.of(USER_VIEW, USER_CREATE, USER_EDIT, USER_DELETE, USER_GRANT,
            ROLE_TEMPLATE_EDIT, OPLOG_VIEW, SYSTEM_CONFIG, FIX_MARK_HIDE));
    }

    public static final List<String> ALL = GROUPS.values().stream()
        .flatMap(List::stream).distinct().toList();

    /** 查看类权限码（用于菜单可见性） */
    public static boolean isView(String code) {
        return ALL.contains(code) && (code.endsWith(".view"));
    }

    /** 默认角色模板：与升级前行为一致 */
    public static Map<String, List<String>> defaultTemplates() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("ADMIN", ALL);
        // 考勤管理员（2026-12-23 用户确认口径，见角色权限模板界面勾选）：
        //   数据查看 = 看板/记录/导出/日汇总/处置/异常（不含删除/回收站/状态修正/我的考勤）；
        //   考勤管理 = 人员查改删 + 部门查改 + 设备查看 + 规则查改 + 休息日查看 + 导入（不含设备编辑与抓取、白名单、休息日维护）；
        //   系统设置 = 账号查看/新增/编辑 + 审计查看（不含删账号/配权限/角色模板/系统设置）。
        //   考勤管理员不直接改写既有打卡记录：删除与状态修正走日汇总处置与异常登记。
        m.put("MANAGER", List.of(
            DASHBOARD_VIEW, RECORD_VIEW, RECORD_EXPORT,
            DAILY_VIEW, DAILY_HANDLE, EXCEPTION_VIEW,
            PERSON_VIEW, PERSON_EDIT, PERSON_DELETE,
            DEPARTMENT_VIEW, DEPARTMENT_EDIT, DEVICE_VIEW,
            RULE_VIEW, RULE_EDIT, HOLIDAY_VIEW, IMPORT_RECORD,
            USER_VIEW, USER_CREATE, USER_EDIT, OPLOG_VIEW));
        // 查看员：只读 + 导出（2026-12-25 用户口径：白名单页面仅超管可见，模板不再含 whitelist.view）
        m.put("VIEWER", List.of(
            DASHBOARD_VIEW, RECORD_VIEW, RECORD_EXPORT, DAILY_VIEW, EXCEPTION_VIEW,
            PERSON_VIEW, DEPARTMENT_VIEW, DEVICE_VIEW, RULE_VIEW,
            HOLIDAY_VIEW));
        // 员工：仅自助
        m.put("EMPLOYEE", List.of(MY_VIEW));
        return m;
    }
}

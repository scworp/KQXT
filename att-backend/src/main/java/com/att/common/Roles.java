package com.att.common;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 角色语义常量与判定。
 * <p>
 * 只承担两件事，避免"角色判断"散落在各处硬编码字符串：
 * <ol>
 *   <li><b>账号层级保护</b>：谁能动 ADMIN 账号、谁不能用高权角色建号——这是角色层级语义，
 *       与功能点权限无关，必须按角色判定（对应 {@code PermService.canManage/isSuperAdmin}）。</li>
 *   <li><b>数据分类遮蔽</b>：设备原始状态、导入批次等内部技术字段仅超管可见——这是数据分级规则，
 *       不是功能开关，故也按角色判定。</li>
 * </ol>
 * <b>功能访问权一律用 {@link Perms} 权限点 + {@link RequirePerm} 判定</b>，
 * 禁止在 Controller 里再叠加一层 {@code if (role == ADMIN)} ——否则权限模板与代码会各说一套，
 * 出现"模板给了权限、页面显示按钮、后端却 403"的自相矛盾。
 */
public final class Roles {

    /** 超级管理员角色码（固定拥有全部权限，模板不可配置） */
    public static final String SUPER_ADMIN = "ADMIN";
    public static final String MANAGER = "MANAGER";
    public static final String VIEWER = "VIEWER";
    public static final String EMPLOYEE = "EMPLOYEE";

    private Roles() {
    }

    /** 是否超级管理员（按角色码判定，null 安全） */
    public static boolean isSuperAdmin(String role) {
        return SUPER_ADMIN.equals(role);
    }

    /** 是否超级管理员（取拦截器写入 request 的角色快照，null 安全） */
    public static boolean isSuperAdmin(HttpServletRequest request) {
        return request != null && isSuperAdmin((String) request.getAttribute("role"));
    }
}

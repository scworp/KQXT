/**
 * 权限工具：从本地登录信息读取有效权限集（后端 /auth/info 返回）
 * 说明：前端判断只用于界面显隐，真正的拦截在后端注解鉴权，二者权限码一致。
 */
export const currentUser = () => {
  try { return JSON.parse(localStorage.getItem('att_user') || '{}') } catch (e) { return {} }
}

export const permsOf = () => {
  const u = currentUser()
  return Array.isArray(u.perms) ? u.perms : []
}

export const hasPerm = (code) => permsOf().includes(code)

export const hasAnyPerm = (codes) => codes.some(c => hasPerm(c))

/** 权限点中文名（界面展示用，与后端 Perms 常量一一对应） */
export const PERM_LABELS = {
  'dashboard.view': '查看考勤看板',
  'record.view': '查看考勤记录',
  'record.delete': '删除打卡记录（进入回收站）',
  'record.restore': '查看/恢复回收站记录',
  'record.time.edit': '修改打卡时间',
  'record.export': '导出打卡记录',
  'daily.view': '查看日汇总',
  'daily.handle': '处置异常考勤',
  'exception.view': '查看异常考勤',
  'exception.fix': '考勤状态修正（补请假/外出）',
  'my.view': '我的考勤（自助查询）',
  'person.view': '查看人员档案',
  'person.edit': '新增/编辑人员',
  'person.delete': '删除人员',
  'department.view': '查看部门',
  'department.edit': '维护部门/部门校正',
  'device.view': '查看设备',
  'device.edit': '新增/编辑设备',
  'device.pull': '抓取开关与同步设置',
  'rule.view': '查看考勤规则',
  'rule.edit': '编辑考勤规则',
  'whitelist.view': '查看白名单',
  'whitelist.edit': '维护白名单',
  'holiday.view': '查看休息日',
  'holiday.edit': '维护/同步休息日',
  'import.record': '导入打卡数据',
  'user.view': '查看账号',
  'user.create': '新增账号',
  'user.edit': '编辑账号',
  'user.delete': '删除账号',
  'user.grant': '给账号配置权限',
  'role.template.edit': '维护角色权限模板',
  'oplog.view': '查看操作审计',
  'system.config': '修改系统设置（名称等）',
  'fix.mark.hide': '手工修正痕迹对无权限查看者隐藏（按账号授权）'
}

export const PERM_GROUPS = [
  {
    title: '数据查看',
    codes: ['dashboard.view', 'record.view', 'record.delete', 'record.restore', 'record.export', 'daily.view',
      'daily.handle', 'exception.view', 'exception.fix', 'my.view']
  },
  {
    title: '考勤管理',
    codes: ['person.view', 'person.edit', 'person.delete', 'department.view', 'department.edit',
      'device.view', 'device.edit', 'device.pull', 'rule.view', 'rule.edit', 'whitelist.view',
      'whitelist.edit', 'holiday.view', 'holiday.edit', 'import.record']
  },
  {
    title: '系统设置',
    codes: ['user.view', 'user.create', 'user.edit', 'user.delete', 'user.grant',
      'role.template.edit', 'oplog.view', 'system.config', 'fix.mark.hide']
  }
]

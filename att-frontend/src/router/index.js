import { createRouter, createWebHistory } from 'vue-router'
import Layout from '../components/Layout.vue'

const routes = [
  { path: '/login', name: 'Login', component: () => import('../views/Login.vue') },
  { path: '/', component: Layout, redirect: '/dashboard', children: [
    { path: 'dashboard', name: 'Dashboard', component: () => import('../views/Dashboard.vue'), meta: { title: '考勤看板', icon: 'DataLine', key: 'dashboard' } },
    { path: 'record', name: 'Record', component: () => import('../views/RecordList.vue'), meta: { title: '考勤记录', icon: 'Document', key: 'record' } },
    { path: 'daily', name: 'Daily', component: () => import('../views/DailyList.vue'), meta: { title: '日汇总', icon: 'Calendar', key: 'daily' } },
    { path: 'exception', name: 'Exception', component: () => import('../views/ExceptionList.vue'), meta: { title: '异常考勤', icon: 'Warning', key: 'exception' } },
    { path: 'leaveoff', name: 'LeaveWriteOff', component: () => import('../views/LeaveWriteOff.vue'), meta: { title: '请假/外出核销', icon: 'CircleCheck', key: 'leaveoff' } },
    { path: 'person', name: 'Person', component: () => import('../views/PersonList.vue'), meta: { title: '人员管理', icon: 'User', key: 'person' } },
    { path: 'department', name: 'Department', component: () => import('../views/DepartmentList.vue'), meta: { title: '部门管理', icon: 'OfficeBuilding', key: 'department' } },
    { path: 'device', name: 'Device', component: () => import('../views/DeviceList.vue'), meta: { title: '设备管理', icon: 'Monitor', key: 'device' } },
    // 外部考勤（中控智慧云）：同步配置、对账中心、准确性测试、人员匹配治理；权限沿用 system.config
    { path: 'zk', name: 'ZkSync', component: () => import('../views/ZkSync.vue'), meta: { title: '外部考勤', icon: 'Connection', key: 'zk' } },
    { path: 'rule', name: 'Rule', component: () => import('../views/RuleList.vue'), meta: { title: '考勤规则', icon: 'Setting', key: 'rule' } },
    // 沙盘从规则页按钮进入：复用 rule.view 权限，不单独占侧栏菜单
    { path: 'rule/sandbox', name: 'RuleSandbox', component: () => import('../views/RuleSandbox.vue'), meta: { title: '规则沙盘试算', icon: 'Setting', key: 'rule' } },
    { path: 'whitelist', name: 'Whitelist', component: () => import('../views/WhitelistList.vue'), meta: { title: '白名单', icon: 'Select', key: 'whitelist' } },
    { path: 'holiday', name: 'Holiday', component: () => import('../views/HolidayList.vue'), meta: { title: '休息日', icon: 'Calendar', key: 'holiday' } },
    { path: 'import', name: 'Import', component: () => import('../views/Import.vue'), meta: { title: '数据导入', icon: 'Upload', key: 'import' } },
    { path: 'user', name: 'UserManage', component: () => import('../views/UserManage.vue'), meta: { title: '用户管理', icon: 'UserFilled', key: 'user' } },
    { path: 'oplog', name: 'OpLog', component: () => import('../views/OpLog.vue'), meta: { title: '操作审计', icon: 'Document', key: 'oplog' } },
    { path: 'sysconfig', name: 'SystemConfig', component: () => import('../views/SystemConfig.vue'), meta: { title: '系统设置', icon: 'Tools', key: 'sysconfig' } },
    { path: 'my', name: 'MyAttendance', component: () => import('../views/MyAttendance.vue'), meta: { title: '我的考勤', icon: 'Avatar', key: 'my' } },
  ]},
  // 未知路径统一回首页，避免白屏
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' }
]

const router = createRouter({ history: createWebHistory(), routes })

/**
 * 当前用户可访问的菜单key集合
 * 以后端按「有效权限」推导的 menus 为准（ADMIN 也走同一套推导，全部查看权限=全部菜单）
 */
const ALL_KEYS = ['dashboard', 'record', 'daily', 'exception', 'leaveoff', 'person', 'department', 'device', 'zk',
  'rule', 'whitelist', 'holiday', 'import', 'user', 'oplog', 'sysconfig', 'my']

const allowedMenus = () => {
  let user = {}
  try { user = JSON.parse(localStorage.getItem('att_user') || '{}') } catch (e) { /* ignore */ }
  if (Array.isArray(user.menus)) return user.menus
  // 兼容升级瞬间的旧缓存：超管给全量，其余按角色兜底
  if (user.role === 'ADMIN') return ALL_KEYS
  if (user.role === 'EMPLOYEE') return ['my']
  return ['my', 'dashboard', 'record', 'daily', 'exception', 'person']
}

// 首页：按优先级找第一个有权限的页面
const homeFor = () => {
  const menus = allowedMenus()
  const prefer = ['dashboard', 'record', 'daily', 'exception', 'my', 'person', 'device']
  const hit = prefer.find(k => menus.includes(k))
  return '/' + (hit || 'my')
}

// 路由守卫：登录 + 菜单权限
router.beforeEach((to, from, next) => {
  const token = localStorage.getItem('att_token')
  if (to.path === '/login') { next(); return }
  if (!token) { next('/login'); return }
  if (to.meta && to.meta.key) {
    const menus = allowedMenus()
    if (!menus.includes(to.meta.key)) { next(homeFor()); return }
  }
  next()
})

export default router

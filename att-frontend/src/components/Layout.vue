<template>
  <el-container class="app-shell">
    <!-- 桌面：固定侧栏 -->
    <el-aside v-if="!isMobile" :width="collapsed ? '64px' : '220px'" class="app-aside">
      <AppSidebar :collapsed="collapsed" :title="systemTitle" :logo="logoUrl" :font-size="brandFontSize" :groups="menuGroups" />
    </el-aside>

    <el-container class="app-body">
      <el-header class="app-header">
        <div class="header-left">
          <!-- 手机端：侧栏收进抽屉，用汉堡按钮唤出 -->
          <el-icon v-if="isMobile" class="header-btn" @click="drawerVisible = true"><Menu /></el-icon>
          <el-icon v-else class="header-btn" @click="toggleCollapse"><Fold v-if="!collapsed" /><Expand v-else /></el-icon>
          <span class="header-title">
            <template v-if="currentGroupTitle">
              <span class="header-group">{{ currentGroupTitle }}</span>
              <span class="header-sep">/</span>
            </template>
            {{ currentTitle }}
          </span>
        </div>
        <div class="header-right">
          <div v-if="canOpenZk && zkStatus" class="header-pill" :class="zkStatus.cls"
            :title="zkStatus.tip" @click="router.push('/zk')">
            <span class="pill-dot"></span>{{ zkStatus.text }}
          </div>
          <div v-if="canOpenException && pendingExceptions > 0" class="header-pill warn"
            title="点击查看待处置异常" @click="router.push('/exception')">
            <el-icon><Warning /></el-icon><span>待处置异常 {{ pendingExceptions }}</span>
          </div>
          <el-tooltip v-if="canOpenMy" content="我的考勤" placement="bottom">
            <el-icon class="header-btn header-quick" @click="router.push('/my')"><Avatar /></el-icon>
          </el-tooltip>
          <el-tooltip content="刷新当前页" placement="bottom">
            <el-icon class="header-btn header-quick" @click="refreshPage"><Refresh /></el-icon>
          </el-tooltip>
          <span v-if="!isMobile" class="header-date">{{ today }}</span>
          <el-dropdown @command="handleCommand">
            <span class="user-chip">
              <el-icon><User /></el-icon>
              <span class="user-name">{{ userInfo.displayName || userInfo.username }}</span>
              <el-tag v-if="!isMobile" size="small" :type="roleTag">{{ roleText }}</el-tag>
              <el-icon v-if="!isMobile"><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-if="canOpenMy" command="my">我的考勤</el-dropdown-item>
                <el-dropdown-item command="changePwd">修改密码</el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-header>

      <el-main class="app-main">
        <router-view />
      </el-main>
      <div class="app-footer">{{ footerText }}</div>
    </el-container>

    <!-- 手机：抽屉式侧栏（菜单与桌面同一份组件，不会出现两套入口） -->
    <el-drawer v-if="isMobile" v-model="drawerVisible" direction="ltr" size="252px"
      :with-header="false" class="app-drawer">
      <AppSidebar :collapsed="false" :title="systemTitle" :logo="logoUrl" :font-size="brandFontSize" :groups="menuGroups" />
    </el-drawer>

    <!-- 修改密码弹窗（所有角色自助可用） -->
    <el-dialog v-model="pwdVisible" title="修改密码" width="400px">
      <el-form :model="pwdForm" label-width="90px">
        <el-form-item label="原密码">
          <el-input v-model="pwdForm.oldPassword" type="password" show-password placeholder="请输入原密码" />
        </el-form-item>
        <el-form-item label="新密码">
          <el-input v-model="pwdForm.newPassword" type="password" show-password placeholder="至少6位" />
        </el-form-item>
        <el-form-item label="确认新密码">
          <el-input v-model="pwdForm.confirm" type="password" show-password placeholder="再次输入新密码" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="pwdVisible = false">取消</el-button>
        <el-button type="primary" :loading="pwdSaving" @click="doChangePwd">确定</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<script setup>
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useRoute, useRouter } from 'vue-router'
import dayjs from 'dayjs'
import api from '../api'
import AppSidebar from './AppSidebar.vue'
import { applyFavicon, fallbackCopyright, getCachedLogo, setCachedLogo, splitSystemTitle } from '../utils/branding'

const route = useRoute()
const router = useRouter()
const today = dayjs().format('YYYY-MM-DD dddd')

// 折叠状态记忆（刷新后保持）
const collapsed = ref(localStorage.getItem('att_sidebar_collapsed') === '1')
const toggleCollapse = () => {
  collapsed.value = !collapsed.value
  localStorage.setItem('att_sidebar_collapsed', collapsed.value ? '1' : '0')
}

// ---- 窄屏适配 ----
// 900px 以下侧栏改抽屉：220px 侧栏在 768/820 宽平板上会挤掉表格主区域
const isMobile = ref(false)
const drawerVisible = ref(false)
let mql = null
const onMqlChange = (e) => {
  isMobile.value = e.matches
  if (!e.matches) drawerVisible.value = false
}
// 点菜单跳转后自动收起抽屉（否则遮住刚打开的页面），并刷新顶栏状态
watch(() => route.path, () => { drawerVisible.value = false; loadHeaderStatus() })

// 系统 LOGO：超管在「系统设置」自定义；未设置时登录页与侧栏只显示文字，favicon 用默认图标
const logoUrl = ref(getCachedLogo())
applyFavicon(logoUrl.value)
// 系统名称：优先用登录时缓存的快照，后台异步刷新（超管改名后重登录/刷新生效）
const systemTitle = ref(localStorage.getItem('att_system_name') || '考勤系统')
// 页脚版权：系统设置可自定义；留空由后端给默认「© 年份 系统名称 版权所有」
const copyright = ref(localStorage.getItem('att_copyright') || '')
const footerText = computed(() => copyright.value || fallbackCopyright(systemTitle.value))

// 超管在「系统设置」保存后派发 att-config-updated：页脚/标题/LOGO 即时生效，无需刷新
const syncBrandingFromCache = () => {
  systemTitle.value = localStorage.getItem('att_system_name') || '考勤系统'
  copyright.value = localStorage.getItem('att_copyright') || ''
  logoUrl.value = getCachedLogo()
  applyFavicon(logoUrl.value)
  document.title = systemTitle.value
}
const applyPublicBranding = (r) => {
  if (!r) return
  logoUrl.value = r.logo || ''
  setCachedLogo(logoUrl.value)
  if (r.systemName) {
    systemTitle.value = r.systemName
    localStorage.setItem('att_system_name', r.systemName)
    document.title = r.systemName
  }
  if (r.copyright) {
    copyright.value = r.copyright
    localStorage.setItem('att_copyright', r.copyright)
  }
}
// 名称过长时缩小字号：按第一行（主体名）长度计算，保证 220px 侧栏内不溢出
// （副行继承主体字号 ×0.82，与登录页「主体 / 考勤管理系统」两行层次一致）
const brandFontSize = computed(() => {
  const n = splitSystemTitle(systemTitle.value).main.length
  if (n > 15) return '12px'
  if (n > 13) return '13px'
  if (n > 10) return '15px'
  if (n > 6) return '17px'
  return '18px'
})

const allMenuItems = [
  { path: '/my', title: '我的考勤', icon: 'Avatar', key: 'my' },
  { path: '/dashboard', title: '考勤看板', icon: 'DataLine', key: 'dashboard' },
  { path: '/record', title: '考勤记录', icon: 'Document', key: 'record' },
  { path: '/daily', title: '日汇总', icon: 'Histogram', key: 'daily' },
  { path: '/exception', title: '异常考勤', icon: 'Warning', key: 'exception' },
  { path: '/leaveoff', title: '请假/外出核销', icon: 'CircleCheck', key: 'leaveoff' },
  { path: '/person', title: '人员管理', icon: 'User', key: 'person' },
  { path: '/department', title: '部门管理', icon: 'OfficeBuilding', key: 'department' },
  { path: '/device', title: '设备管理', icon: 'Monitor', key: 'device' },
  { path: '/zk', title: '外部考勤', icon: 'Connection', key: 'zk' },
  { path: '/rule', title: '考勤规则', icon: 'Setting', key: 'rule' },
  // 沙盘是规则页的下钻页：参与标题推导，但不放进 groupDefs，不占侧栏菜单
  { path: '/rule/sandbox', title: '规则沙盘试算', icon: 'Setting', key: 'rule' },
  { path: '/whitelist', title: '白名单', icon: 'Select', key: 'whitelist' },
  { path: '/holiday', title: '休息日', icon: 'Calendar', key: 'holiday' },
  { path: '/import', title: '数据导入', icon: 'Upload', key: 'import' },
  { path: '/oplog', title: '操作审计', icon: 'Memo', key: 'oplog' },
  { path: '/sysconfig', title: '系统设置', icon: 'Tools', key: 'sysconfig' },
  { path: '/user', title: '用户管理', icon: 'Key', key: 'user' }
]

const userInfo = ref({})

// 当前账号可访问的菜单key集合：后端按有效权限推导（超管=全部）
const allowedMenuKeys = computed(() => {
  const role = userInfo.value.role || ''
  if (Array.isArray(userInfo.value.menus) && userInfo.value.menus.length) return userInfo.value.menus
  return role === 'ADMIN' ? allMenuItems.map(m => m.key) : []
})

const menuItems = computed(() => {
  return allMenuItems.filter(m => allowedMenuKeys.value.includes(m.key))
})

// 6 组：工作台 / 考勤业务 / 人员与组织 / 规则与日历 / 数据采集 / 系统管理
const groupDefs = [
  { title: '工作台', paths: ['/dashboard', '/my'] },
  { title: '考勤业务', paths: ['/record', '/daily', '/exception', '/leaveoff'] },
  { title: '人员与组织', paths: ['/person', '/department'] },
  { title: '规则与日历', paths: ['/rule', '/whitelist', '/holiday'] },
  { title: '数据采集', paths: ['/device', '/zk', '/import'] },
  { title: '系统管理', paths: ['/user', '/oplog', '/sysconfig'] }
]
const menuGroups = computed(() =>
  groupDefs.map(g => ({
    title: g.title,
    items: g.paths.map(p => menuItems.value.find(m => m.path === p)).filter(Boolean)
  }))
)

const currentTitle = computed(() => {
  const item = menuItems.value.find(m => m.path === route.path)
  return item ? item.title : '考勤系统'
})

// 顶部标题带分组前缀（如「考勤业务 / 考勤记录」）；规则沙盘等子页面按 key 归组
const currentGroupTitle = computed(() => {
  const key = route.meta && route.meta.key
  const g = menuGroups.value.find(grp => grp.items.some(i => i.path === route.path || (key && i.key === key)))
  return g ? g.title : ''
})

const roleText = computed(() => {
  const role = userInfo.value.role
  return { ADMIN: '管理员', MANAGER: '考勤管理员', VIEWER: '查看员', EMPLOYEE: '员工' }[role] || role
})
const roleTag = computed(() => {
  const role = userInfo.value.role
  return { ADMIN: 'danger', MANAGER: 'warning', VIEWER: 'info', EMPLOYEE: 'success' }[role] || 'info'
})

const handleCommand = (cmd) => {
  if (cmd === 'logout') {
    localStorage.removeItem('att_token')
    localStorage.removeItem('att_user')
    router.push('/login')
  } else if (cmd === 'my') {
    router.push('/my')
  } else if (cmd === 'changePwd') {
    Object.assign(pwdForm, { oldPassword: '', newPassword: '', confirm: '' })
    pwdVisible.value = true
  }
}

const refreshPage = () => window.location.reload()

// ===== 顶栏运行状态：外部同步摘要 + 待处置异常角标 =====
const canOpenZk = computed(() => allowedMenuKeys.value.includes('zk'))
const canOpenException = computed(() => allowedMenuKeys.value.includes('exception'))
const canOpenMy = computed(() => allowedMenuKeys.value.includes('my'))
const headerStatus = ref({ zk: null, pendingExceptions: 0 })
const pendingExceptions = computed(() => Number(headerStatus.value.pendingExceptions) || 0)
const zkStatus = computed(() => {
  const z = headerStatus.value.zk
  if (!z || !z.enabled) return null
  if (z.running) {
    const p = (z.progress && z.progress.percent) || 0
    return { cls: 'syncing', text: `外部同步中 ${p}%`, tip: '外部考勤同步执行中，点击查看进度' }
  }
  if (z.lastOk === false) {
    return { cls: 'fail', text: '外部同步失败', tip: (z.lastMessage || '最近一次同步失败') + (z.lastRun ? ' · ' + z.lastRun : '') }
  }
  if (z.lastOk === true) {
    return { cls: 'ok', text: '外部同步正常', tip: '最近成功：' + (z.lastSuccess || z.lastRun || '-') + (z.nextRun ? '；下次自动同步：' + z.nextRun : '') }
  }
  return { cls: 'idle', text: '外部同步待执行', tip: '已开启自动同步，等待首次执行' + (z.nextRun ? '（预计 ' + z.nextRun + '）' : '') }
})
let headerStatusTimer = null
const scheduleHeaderStatus = () => {
  if (headerStatusTimer) clearTimeout(headerStatusTimer)
  const running = !!(headerStatus.value.zk && headerStatus.value.zk.running)
  headerStatusTimer = setTimeout(loadHeaderStatus, running ? 2000 : 20000)
}
const loadHeaderStatus = async () => {
  if (!localStorage.getItem('att_token')) return
  // 接口沿用 dashboard.view 权限；无此权限的角色（员工）不请求
  if (!allowedMenuKeys.value.includes('dashboard')) return
  try {
    const r = await api.header.status()
    if (r) headerStatus.value = { zk: r.zk || null, pendingExceptions: r.pendingExceptions || 0 }
  } catch (e) { /* 顶栏状态失败静默，不打扰业务 */ }
  scheduleHeaderStatus()
}

// ---- 自助修改密码 ----
const pwdVisible = ref(false)
const pwdSaving = ref(false)
const pwdForm = reactive({ oldPassword: '', newPassword: '', confirm: '' })

const doChangePwd = async () => {
  if (!pwdForm.oldPassword || !pwdForm.newPassword) { ElMessage.warning('请填写原密码与新密码'); return }
  if (pwdForm.newPassword.length < 6) { ElMessage.warning('新密码长度至少6位'); return }
  if (pwdForm.newPassword !== pwdForm.confirm) { ElMessage.warning('两次输入的新密码不一致'); return }
  pwdSaving.value = true
  try {
    const res = await api.auth.changePassword({ oldPassword: pwdForm.oldPassword, newPassword: pwdForm.newPassword })
    // 替换Token：旧tokenVersion已失效，当前会话无感续期
    if (res && res.token) localStorage.setItem('att_token', res.token)
    ElMessage.success('密码修改成功')
    pwdVisible.value = false
  } finally { pwdSaving.value = false }
}

onMounted(async () => {
  mql = window.matchMedia('(max-width: 900px)')
  isMobile.value = mql.matches
  // 兼容旧版 Safari：addListener 不存在时用 addEventListener
  if (mql.addEventListener) mql.addEventListener('change', onMqlChange)
  else mql.addListener(onMqlChange)

  const stored = localStorage.getItem('att_user')
  if (stored) {
    userInfo.value = JSON.parse(stored)
  }
  window.addEventListener('att-config-updated', syncBrandingFromCache)
  api.config.getPublic().then(applyPublicBranding).catch(() => {})
  // 无 Token 时不再请求 /auth/info，避免产生无意义的 500/401
  if (!localStorage.getItem('att_token')) return
  // 菜单配置可能在别处被修改，刷新当前会话信息（含menus）
  try {
    const info = await api.auth.info()
    userInfo.value = { ...userInfo.value, ...info }
    localStorage.setItem('att_user', JSON.stringify(userInfo.value))
  } catch (e) { /* 未登录过期由拦截器跳转 */ }
  loadHeaderStatus()
})

onUnmounted(() => {
  window.removeEventListener('att-config-updated', syncBrandingFromCache)
  if (headerStatusTimer) clearTimeout(headerStatusTimer)
  if (!mql) return
  if (mql.removeEventListener) mql.removeEventListener('change', onMqlChange)
  else mql.removeListener(onMqlChange)
})
</script>

<style scoped>
.app-shell { height: 100vh; height: 100dvh; }
.app-aside {
  background: #304156;
  overflow: hidden;
  transition: width .2s;
}
.app-body { min-width: 0; }
.app-header {
  height: 56px;
  background: #fff;
  border-bottom: 1px solid #e6e6e6;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 0 16px;
}
.header-left { display: flex; align-items: center; gap: 10px; min-width: 0; }
.header-right { display: flex; align-items: center; gap: 16px; flex: none; }
.header-btn { cursor: pointer; font-size: 18px; flex: none; }
.header-title {
  font-size: 16px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.header-group { color: #909399; font-weight: 400; font-size: 13px; }
.header-sep { color: #c0c4cc; margin: 0 5px; font-weight: 400; }
.header-date { color: #909399; font-size: 13px; }
.header-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 9px;
  border-radius: 13px;
  font-size: 12px;
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
  border: 1px solid transparent;
}
.header-pill:hover { filter: brightness(.97); }
.header-pill .pill-dot { width: 7px; height: 7px; border-radius: 50%; background: currentColor; flex: none; }
.header-pill.ok { color: #15803d; background: #f0fdf4; border-color: #bbf7d0; }
.header-pill.fail { color: #b91c1c; background: #fef2f2; border-color: #fecaca; }
.header-pill.syncing { color: #1d4ed8; background: #eff6ff; border-color: #bfdbfe; }
.header-pill.idle { color: #92400e; background: #fffbeb; border-color: #fde68a; }
.header-pill.warn { color: #b45309; background: #fff7ed; border-color: #fed7aa; }
.header-quick { color: #606266; }
.header-quick:hover { color: #409eff; }
.user-chip { cursor: pointer; display: flex; align-items: center; gap: 6px; max-width: 180px; }
.user-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.app-main { background: #f5f7fa; padding: 16px; }
.app-footer {
  flex: none;
  padding: 8px 16px 12px;
  text-align: center;
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
  background: #f5f7fa;
  word-break: break-word;
}

/* 手机/窄屏：压缩边距，把宽度让给表格 */
@media (max-width: 900px) {
  .app-header { padding: 0 10px; }
  .app-main { padding: 10px; }
  .user-chip { max-width: 96px; }
  .header-group, .header-sep { display: none; }
  .header-pill, .header-quick { display: none; }
}
</style>

<!-- 抽屉挂到 body 下，scoped 样式够不着，这里去掉默认内边距 -->
<style>
.app-drawer .el-drawer__body { padding: 0; overflow: hidden; }
.app-drawer .el-drawer__body > * { height: 100%; }
</style>

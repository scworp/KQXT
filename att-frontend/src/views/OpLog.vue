<template>
  <el-card shadow="never">
    <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
      <el-date-picker v-model="dateRange" type="daterange" value-format="YYYY-MM-DD"
        range-separator="至" start-placeholder="开始日期" end-placeholder="结束日期"
        :shortcuts="dateShortcuts" style="width:260px" @change="onQuery" />
      <el-input v-model="query.username" placeholder="操作人账号" style="width:150px" clearable @keyup.enter="onQuery" />
      <el-select v-model="query.action" placeholder="操作类型" clearable filterable style="width:190px" @change="onQuery">
        <el-option-group v-for="g in visibleActionGroups" :key="g.label" :label="g.label">
          <el-option v-for="a in g.actions" :key="a" :label="ACTION_TEXT[a]" :value="a" />
        </el-option-group>
      </el-select>
      <el-input v-model="query.keyword" placeholder="对象/详情关键词" style="width:180px" clearable @keyup.enter="onQuery" />
      <el-button type="primary" @click="onQuery">查询</el-button>
      <el-button type="success" plain :loading="exporting" @click="doExport">导出Excel</el-button>
    </div>

    <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px;line-height:1.7"
      :title="dateRange && dateRange.length
        ? `当前查询 ${dateRange[0]} ~ ${dateRange[1]} 的操作记录。审计记录只增不改，${isSuper ? '超级管理员也' : ''}无法删除。`
        : '当前未限定日期，显示全部记录。记录量大时建议先选时间区间再查询。'" />

    <el-table :data="tableData" border stripe size="small" v-loading="loading">
      <el-table-column prop="createTime" label="时间" width="165">
        <template #default="{row}">{{ fmtTime(row.createTime) }}</template>
      </el-table-column>
      <el-table-column prop="username" label="操作人" width="110" show-overflow-tooltip />
      <el-table-column label="角色" width="100">
        <template #default="{row}">
          <span style="font-size:12px;color:#909399">{{ roleText(row.operatorRole) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作类型" width="140">
        <template #default="{row}">
          <el-tag :type="actionTag(row.action)" size="small">
            {{ ACTION_TEXT[row.action] || row.action }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="target" label="对象" width="230" show-overflow-tooltip />
      <el-table-column label="详情" min-width="220">
        <template #default="{row}">
          <span v-if="!row.detail" style="color:#c0c4cc">-</span>
          <el-link v-else type="primary" :underline="false" style="font-size:13px"
            @click="openDetail(row)">{{ row.detail }}</el-link>
        </template>
      </el-table-column>
      <el-table-column prop="ip" label="IP" width="130" />
      <template #empty>
        <el-empty description="该条件下没有操作记录" />
      </template>
    </el-table>
    <el-pagination style="margin-top:16px;justify-content:flex-end;display:flex"
      v-model:current-page="query.page" :page-size="query.size" :total="total"
      layout="total, prev, pager, next" @current-change="loadData" />

    <el-dialog v-model="detailVisible" title="操作详情" width="560px">
      <el-descriptions :column="1" border size="small" v-if="detailRow">
        <el-descriptions-item label="时间">{{ fmtTime(detailRow.createTime) }}</el-descriptions-item>
        <el-descriptions-item label="操作人">
          {{ detailRow.username }}（{{ roleText(detailRow.operatorRole) || '未记录' }}）
        </el-descriptions-item>
        <el-descriptions-item label="操作类型">
          {{ ACTION_TEXT[detailRow.action] || detailRow.action }}
          <span style="color:#909399;font-size:12px">（{{ detailRow.action }}）</span>
        </el-descriptions-item>
        <el-descriptions-item label="对象">{{ detailRow.target || '-' }}</el-descriptions-item>
        <el-descriptions-item label="详情">
          <div style="white-space:pre-wrap;line-height:1.7">{{ detailRow.detail || '-' }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="IP">{{ detailRow.ip || '-' }}</el-descriptions-item>
      </el-descriptions>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import api from '../api'
import { usePageList } from '../composables/usePageList'
import dayjs from 'dayjs'

// 操作类型中文名：与后端实际写入的 action 常量一一对应。
// 此前只翻译了 12 种，其余（改打卡时间、设备拉取、白名单生成、导入等）在页面上直接显示英文常量，
// 管理员看不懂。新增 action 时必须同步补到这里。
const ACTION_TEXT = {
  // 人员
  PERSON_CREATE: '新增人员', PERSON_UPDATE: '修改人员', PERSON_DELETE: '删除人员',
  PERSON_STATUS: '人员状态变更', PERSON_RESTORE: '恢复人员',
  PERSON_IMPORT: '批量导入人员', PERSON_ATT_NO_CHANGE: '修改考勤号', PERSON_EXEMPT: '设置免考勤',
  PERSON_DEPT_SYNC: '调部门同步历史记录', DEPT_FIX_RECORDS: '历史记录部门校正',
  // 账号
  USER_CREATE: '新增账号', USER_UPDATE: '修改账号', USER_DELETE: '删除账号',
  USER_PERM_SAVE: '调整账号权限', USER_RESET_PWD: '重置密码',
  // 登录安全（失败/锁定必留痕，便于排查爆破）
  LOGIN_FAIL: '登录失败', LOGIN_LOCKED: '登录锁定',
  // 考勤记录
  RECORD_IMPORT: '导入打卡记录', RECORD_DELETE: '删除打卡记录',
  RECORD_DELETE_BATCH: '批量删除记录', RECORD_DELETE_FILTER: '按条件删除记录',
  RECORD_RESTORE: '回收站恢复记录',
  RECORD_TIME_EDIT: '修改打卡时间',
  RECORD_ADMIN_EDIT: '直接编辑考勤',
  RECORD_SUPPLEMENT: '补卡',
  RECORD_TYPE_RECALC: '重算打卡类型',
  // 日汇总与异常
  DAILY_HANDLE: '异常处置',
  STATUS_FIX: '考勤修正', STATUS_FIX_BATCH: '批量考勤修正',
  STATUS_FIX_CANCEL: '撤销修正', OUTGOING_BATCH: '集体外出登记',
  // 规则
  RULE_CREATE: '新增规则', RULE_UPDATE: '修改规则', RULE_DELETE: '删除规则',
  RULE_ENABLE: '启用规则', RULE_DISABLE: '停用规则',
  // 白名单
  WHITELIST_CREATE: '新增白名单', WHITELIST_UPDATE: '修改白名单',
  WHITELIST_DELETE: '删除白名单', WHITELIST_TOGGLE: '白名单开关',
  WHITELIST_RUN: '生成白名单打卡', WHITELIST_OVERWRITE: '白名单覆盖真实打卡',
  // 设备
  DEVICE_CREATE: '新增设备', DEVICE_UPDATE: '修改设备', DEVICE_DELETE: '删除设备',
  DEVICE_TEST: '测试设备连接', DEVICE_HEALTH_CHECK: '设备连通性检查',
  DEVICE_PULL: '拉取设备记录', DEVICE_PULL_ALL: '批量拉取记录',
  DEVICE_PULL_CONFIG: '修改抓取配置', DEVICE_PULL_SWITCH: '设备抓取开关',
  // 节假日与系统
  HOLIDAY_CREATE: '新增/修改休息日', HOLIDAY_DELETE: '删除休息日',
  HOLIDAY_IMPORT: '导入休息日', HOLIDAY_SYNC: '同步法定节假日',
  HOLIDAY_SYNC_FAIL: '节假日同步失败', HOLIDAY_BOOTSTRAP: '节假日启动导入',
  SYSTEM_CONFIG: '修改系统设置'
}

// 下拉按业务域分组：四十多项平铺太长，分组后能快速定位
const ACTION_GROUPS = [
  { label: '人员与账号', actions: ['PERSON_CREATE', 'PERSON_UPDATE', 'PERSON_DELETE', 'PERSON_STATUS',
    'PERSON_RESTORE', 'PERSON_IMPORT', 'PERSON_ATT_NO_CHANGE', 'PERSON_EXEMPT', 'PERSON_DEPT_SYNC',
    'DEPT_FIX_RECORDS', 'USER_CREATE', 'USER_UPDATE',
    'USER_DELETE', 'USER_PERM_SAVE', 'USER_RESET_PWD'] },
  { label: '登录安全', actions: ['LOGIN_FAIL', 'LOGIN_LOCKED'] },
  { label: '考勤记录与处置', actions: ['RECORD_IMPORT', 'RECORD_DELETE', 'RECORD_DELETE_BATCH',
    'RECORD_DELETE_FILTER', 'RECORD_RESTORE', 'RECORD_TIME_EDIT', 'RECORD_SUPPLEMENT', 'RECORD_TYPE_RECALC',
    'RECORD_ADMIN_EDIT', 'DAILY_HANDLE', 'STATUS_FIX', 'STATUS_FIX_BATCH', 'STATUS_FIX_CANCEL', 'OUTGOING_BATCH'] },
  { label: '规则与白名单', actions: ['RULE_CREATE', 'RULE_UPDATE', 'RULE_DELETE', 'RULE_ENABLE',
    'RULE_DISABLE', 'WHITELIST_CREATE', 'WHITELIST_UPDATE', 'WHITELIST_DELETE',
    'WHITELIST_TOGGLE', 'WHITELIST_RUN', 'WHITELIST_OVERWRITE'] },
  { label: '设备', actions: ['DEVICE_CREATE', 'DEVICE_UPDATE', 'DEVICE_DELETE', 'DEVICE_TEST',
    'DEVICE_HEALTH_CHECK', 'DEVICE_PULL', 'DEVICE_PULL_ALL', 'DEVICE_PULL_CONFIG',
    'DEVICE_PULL_SWITCH'] },
  { label: '节假日与系统', actions: ['HOLIDAY_CREATE', 'HOLIDAY_DELETE', 'HOLIDAY_IMPORT',
    'HOLIDAY_SYNC', 'HOLIDAY_SYNC_FAIL', 'HOLIDAY_BOOTSTRAP', 'SYSTEM_CONFIG'] }
]

// 超管专属动作：默认考勤管理员/查看员看不到这些功能入口，审计下拉也不展示，
// 避免从筛选项反推出存在"删除记录/改时间/考勤修正"等超管能力；超管本人看全量。
const SUPER_ONLY_ACTIONS = new Set([
  'RECORD_DELETE', 'RECORD_DELETE_BATCH', 'RECORD_DELETE_FILTER', 'RECORD_RESTORE',
  'RECORD_TIME_EDIT', 'RECORD_SUPPLEMENT', 'RECORD_TYPE_RECALC', 'RECORD_ADMIN_EDIT',
  'STATUS_FIX', 'STATUS_FIX_BATCH', 'STATUS_FIX_CANCEL', 'OUTGOING_BATCH',
  'PERSON_RESTORE', 'SYSTEM_CONFIG'
])
// 非超管无权限产生的动作（白名单/设备抓取/休息日维护），下拉同样不展示，避免反向暴露功能存在
const NON_SUPER_HIDDEN_ACTIONS = new Set([
  'WHITELIST_CREATE', 'WHITELIST_UPDATE', 'WHITELIST_DELETE', 'WHITELIST_TOGGLE',
  'WHITELIST_RUN', 'WHITELIST_OVERWRITE',
  'DEVICE_PULL', 'DEVICE_PULL_ALL', 'DEVICE_PULL_CONFIG', 'DEVICE_PULL_SWITCH',
  'HOLIDAY_CREATE', 'HOLIDAY_DELETE', 'HOLIDAY_IMPORT', 'HOLIDAY_SYNC',
  'HOLIDAY_SYNC_FAIL', 'HOLIDAY_BOOTSTRAP'
])
const isSuper = ((JSON.parse(localStorage.getItem('att_user') || '{}').role) || '') === 'ADMIN'
const visibleActionGroups = computed(() => ACTION_GROUPS
  .map(g => ({
    label: (!isSuper && g.label === '规则与白名单') ? '考勤规则' : g.label,
    actions: isSuper ? g.actions : g.actions.filter(a =>
      !SUPER_ONLY_ACTIONS.has(a) && !NON_SUPER_HIDDEN_ACTIONS.has(a))
  }))
  .filter(g => g.actions.length))

const actionTag = (a) => {
  if (!a) return 'info'
  if (a.includes('DELETE')) return 'danger'
  if (a.includes('CREATE') || a.includes('IMPORT') || a.includes('_RUN')) return 'success'
  if (a.includes('TIME_EDIT') || a.includes('ATT_NO_CHANGE') || a.includes('RESET_PWD') || a.includes('LOCK')) return 'danger'
  if (a.includes('PULL') || a.includes('TEST') || a.includes('HEALTH')) return 'info'
  return 'warning'
}

const roleText = (r) => ({ ADMIN: '超级管理员', MANAGER: '考勤管理员', VIEWER: '查看员', EMPLOYEE: '员工' }[r] || '')

const exporting = ref(false)
// 默认近 7 天：审计记录会一直增长，不限区间时首屏就是全表扫描
const dateRange = ref([dayjs().subtract(6, 'day').format('YYYY-MM-DD'), dayjs().format('YYYY-MM-DD')])
const query = reactive({ page: 1, size: 20, keyword: '', action: '', username: '' })

// 分页/加载/错误处理统一走 composable（错误提示由 axios 拦截器负责）
const { loading, rows: tableData, total, load: loadData, search: onQuery } =
  usePageList(query, () => api.oplog.page(buildParams()))

const dateShortcuts = [
  { text: '今天', value: () => [new Date(), new Date()] },
  { text: '近7天', value: () => [dayjs().subtract(6, 'day').toDate(), new Date()] },
  { text: '近30天', value: () => [dayjs().subtract(29, 'day').toDate(), new Date()] },
  { text: '本月', value: () => [dayjs().startOf('month').toDate(), new Date()] }
]

const fmtTime = (t) => (t ? String(t).replace('T', ' ').substring(0, 19) : '')

const buildParams = () => {
  const p = { ...query }
  if (dateRange.value && dateRange.value[0]) {
    p.startDate = dateRange.value[0]
    p.endDate = dateRange.value[1]
  }
  return p
}

const doExport = async () => {
  exporting.value = true
  try {
    const p = buildParams()
    delete p.page
    delete p.size
    const blob = await api.oplog.export(p)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `操作审计_${dayjs().format('YYYY-MM-DD')}.xlsx`
    a.click()
    URL.revokeObjectURL(url)
    ElMessage.success('导出成功')
  } catch (e) {
    // 导出的是 blob，后端若返回 JSON 错误，拦截器已解析并提示真实原因
  } finally { exporting.value = false }
}

const detailVisible = ref(false)
const detailRow = ref(null)
const openDetail = (row) => {
  detailRow.value = row
  detailVisible.value = true
}

onMounted(loadData)
</script>

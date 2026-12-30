<script setup>
/**
 * 人员管理面板（部门管理页与人员管理页共用同一套逻辑，避免两处口径漂移）。
 * - department 为空：全局跨部门视图（人员管理页）
 * - department 非空：锁定到指定部门（部门管理页右侧），新增人员默认归口该部门，
 *   导出默认导出该部门花名册；分页代替原先部门弹窗的 size:500 硬上限。
 */
import { ref, reactive, computed, watch, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm, currentUser } from '../utils/perm'
// 「已删除 / 恢复已删除」属于超管视角：非超管页面不出现已删除开关、计数、标签与恢复入口
const isSuper = currentUser().role === 'ADMIN'
import { usePageList } from '../composables/usePageList'

// 系统固定档案部门（与后端 AttStatusService.ARCHIVE_DEPT 一致）：转入即自动登记离职，不再纳入考勤统计
const ARCHIVE_DEPT = '数据保留人员'
const localToday = () => {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

const props = defineProps({
  department: { type: String, default: '' }
})
const emit = defineEmits(['changed'])

const departments = ref([])
const stats = ref(null)
const query = reactive({ page: 1, size: 20, keyword: '', department: props.department || '', statusFilter: '', includeDeleted: false })
const deptLocked = computed(() => !!props.department)

// 最后一次打卡（白名单人员为最后一次自动生成时间，其他人为真实打卡）：仅在职人员按 >7 天橙色 / >30 天或从未打卡红色高亮，便于筛出疑似离职
const isActiveRow = (row) => row.deleted !== 1 && row.status === 1
const lastPunchText = (row) => {
  if (!row.lastPunchTime) return isActiveRow(row) ? '从未打卡' : '—'
  const t = String(row.lastPunchTime).replace('T', ' ').slice(0, 16)
  const d = row.lastPunchIdleDays
  return isActiveRow(row) && d != null && d > 7 ? `${t}（${d}天）` : t
}
const lastPunchClass = (row) => {
  if (!isActiveRow(row)) return ''
  const d = row.lastPunchIdleDays
  if (d == null || d > 30) return 'last-punch-danger'
  if (d > 7) return 'last-punch-warn'
  return ''
}
const lastPunchTip = (row) => {
  const d = row.lastPunchIdleDays
  if (d == null) return '该人员为在职状态，但没有任何打卡记录，建议核实是否未到岗、长期外派或离职未登记'
  return `距最后一次打卡已 ${d} 天，该人员仍为在职，建议核实是否离职未登记、长期外派或特殊情况`
}

// 人员统计：始终按当前部门范围（选一级含二级）统计，不受关键词/状态筛选影响
const loadStats = async () => {
  if (!hasPerm('person.view')) { stats.value = null; return }
  try { stats.value = await api.person.stats(query.department) } catch (e) { /* 统计失败不阻断列表 */ }
}

// 状态筛选项映射后端参数：在职=status=1；离职=status=0且有离职日期；停用=status=0且无离职日期
const buildQuery = () => {
  const p = { page: query.page, size: query.size, keyword: query.keyword, department: query.department,
    includeDeleted: query.includeDeleted }
  if (query.statusFilter === 'ACTIVE') { p.status = 1 }
  else if (query.statusFilter === 'LEAVED') { p.status = 0; p.hasLeave = true }
  else if (query.statusFilter === 'SUSPENDED') { p.status = 0; p.hasLeave = false }
  return p
}

const { loading, rows: tableData, total, load: loadData, search: onFilterChange } =
  usePageList(query, () => api.person.page(buildQuery()), {
    onLoaded: async () => {
      if (!deptLocked.value) departments.value = await api.person.departments()
      await loadStats()
    }
  })

const reload = () => loadData()
defineExpose({ reload, loadData })

// 部门切换时清空残留筛选条件并回到第一页，避免把上一个部门的搜索词带到新部门
watch(() => props.department, (v) => {
  query.department = v || ''
  query.page = 1
  query.keyword = ''
  query.statusFilter = ''
  query.includeDeleted = false
  if (hasPerm('person.view')) { loadData(); loadStats() }
})

const onToggleDeleted = () => { query.page = 1; loadData() }

// 点击统计条「免考勤」数字：弹出当前范围（部门/全局）内生效免考勤人员名单及说明
const exemptListVisible = ref(false)
const exemptListLoading = ref(false)
const exemptList = ref([])
const openExemptList = async () => {
  exemptListVisible.value = true
  exemptListLoading.value = true
  try {
    const r = await api.person.page({ page: 1, size: 500, department: query.department, exempt: true })
    exemptList.value = (r && r.records) || []
  } catch (e) { exemptList.value = [] } finally { exemptListLoading.value = false }
}

const rowClass = ({ row }) => {
  if (row.deleted === 1) return 'row-deleted'
  if (row.status === 0) return 'row-departed'
  return ''
}

const notifyChanged = () => emit('changed')

// —— 新增 / 编辑弹窗 ——
const dialogVisible = ref(false)
const form = reactive({ id: null, name: '', attNumber: '', department: '', status: 1, leaveDate: '', hireDate: '' })
// 选中「数据保留人员」固定部门：保存后由后端强制登记离职（status=0 + 离职日期），此处同步表单提示与状态
const isArchiveDept = computed(() => (form.department || '').trim() === ARCHIVE_DEPT)
const isArchiveRow = (row) => (row?.department || '').trim() === ARCHIVE_DEPT
watch(isArchiveDept, (v) => {
  if (!v) return
  form.status = 0
  if (!form.leaveDate) form.leaveDate = localToday()
})
const openDialog = (row) => {
  if (row) Object.assign(form, row)
  else Object.assign(form, { id: null, name: '', attNumber: '', department: props.department || '', status: 1, leaveDate: '', hireDate: '' })
  attNumberTip.value = ''
  loadDeptOptions()
  dialogVisible.value = true
}

// —— 部门下拉（来自部门管理，唯一可信来源；按一级/二级分组，allow-create 仅兜底应急） ——
const deptOptions = ref([])
const deptGroups = ref([])
const loadDeptOptions = async () => {
  // 部门清单属部门管理模块：无 department.view 权限不请求，allow-create 手输兜底  if (!hasPerm('department.view')) { deptOptions.value = []; deptGroups.value = []; return }
  try {
    const all = await api.department.list()
    const enabled = all.filter(d => d.enabled === 1)
    const roots = enabled.filter(d => d.parentId == null)
    const groups = roots.map(r => ({
      label: r.name,
      options: [r.name, ...enabled.filter(c => c.parentId === r.id).map(c => c.name)]
    }))
    const orphan = enabled.filter(d => d.parentId != null && !roots.some(r => r.id === d.parentId))
    if (orphan.length) groups.push({ label: '其他', options: orphan.map(d => d.name) })
    deptGroups.value = groups
    deptOptions.value = groups.flatMap(g => g.options)
  } catch (e) { deptOptions.value = []; deptGroups.value = [] }
}
const quickAddDept = async () => {
  await ElMessageBox.prompt('输入新部门名称（同时会加入部门管理清单）', '新增部门', {
    confirmButtonText: '创建', inputPattern: /\S+/, inputErrorMessage: '名称不能为空'
  }).then(async ({ value }) => {
    await api.department.save({ name: value.trim(), sort: deptOptions.value.length + 1, enabled: 1 })
    ElMessage.success('已创建')
    loadDeptOptions()
    form.department = value.trim()
    notifyChanged()
  }).catch(() => {})
}

// —— 考勤号即时查重（失焦提示，保存时后端仍强校验） ——
const attNumberTip = ref('')
const attNumberOccupied = ref(false)
const checkAtt = async () => {
  const v = (form.attNumber || '').trim()
  attNumberTip.value = ''
  attNumberOccupied.value = false
  if (!v) return
  try {
    const r = await api.person.checkAttNumber(v, form.id || undefined)
    if (r.occupied) { attNumberOccupied.value = true; attNumberTip.value = `该考勤号已被「${r.owner || '其他人员'}」占用` }
    else attNumberTip.value = '考勤号可用'
  } catch (e) { /* 静默：保存时后端会强校验 */ }
}

const save = async () => {
  if (!form.name || !form.attNumber) { ElMessage.warning('姓名和考勤号码必填'); return }
  try {
    if (isArchiveDept.value) {
      // 前端同步兜底：转入固定档案部门即登记离职（后端仍会强制校验）
      form.status = 0
      if (!form.leaveDate) form.leaveDate = localToday()
    }
    const r = form.id ? await api.person.update(form) : await api.person.save(form)
    // 改考勤号会顺带迁移历史数据（打卡/白名单/修正/账号），必须让人确切知道"动了多少"
    if (r && r.changed) {
      const bits = []
      if (r.records) bits.push(`打卡 ${r.records} 条`)
      if (isSuper && r.whitelist) bits.push(`白名单 ${r.whitelist} 条`)
      if (r.fixes) bits.push(`人工修正 ${r.fixes} 条`)
      if (r.users) bits.push(`账号 ${r.users} 个`)
      ElMessage({ type: 'success', duration: 5000, showClose: true,
        message: bits.length
          ? `考勤号 ${r.oldAttNumber} → ${r.newAttNumber}，已迁移 ${bits.join('、')}`
          : `考勤号已改为 ${r.newAttNumber}，无历史数据需要迁移` })
      if (r.deptChanged) {
        ElMessage({ type: 'success', duration: 5000, showClose: true,
          message: r.deptSyncSkipped === 'ARCHIVE'
            ? '部门转入「数据保留人员」，历史记录保留原部门'
            : `部门已调整，同步更新 ${r.deptRecords || 0} 条历史打卡记录` })
      }
    } else if (r && r.deptChanged) {
      // 调部门会联动回写该人历史打卡记录的部门（方案 A），必须让人确切知道同步了多少条
      ElMessage({ type: 'success', duration: 5000, showClose: true,
        message: r.deptSyncSkipped === 'ARCHIVE'
          ? '保存成功：已转入「数据保留人员」，历史记录保留原部门'
          : `保存成功：部门已调整，同步更新 ${r.deptRecords || 0} 条历史打卡记录` })
    } else {
      ElMessage.success('保存成功')
    }
    dialogVisible.value = false
    loadData()
    notifyChanged()
  } catch (e) {
    ElMessage.error('保存失败：' + (e.message || ''))
  }
}

// —— 离职登记（status=0 + leaveDate，默认当天） ——
const leaveDialogVisible = ref(false)
const leaveRow = ref(null)
const leaveDate = ref('')
const openLeaveDialog = (row) => {
  leaveRow.value = row
  leaveDate.value = new Date().toISOString().slice(0, 10)
  leaveDialogVisible.value = true
}
const confirmLeave = async () => {
  if (!leaveDate.value) { ElMessage.warning('请选择离职日期'); return }
  try {
    await api.person.toggleStatus(leaveRow.value.id, 0, leaveDate.value)
    ElMessage.success(`已登记离职（${leaveDate.value}），此前历史考勤照常计入统计`)
    leaveDialogVisible.value = false
    loadData()
    notifyChanged()
  } catch (e) { ElMessage.error('操作失败：' + (e.message || '')) }
}

// —— 纯停用（无离职日期：不计入任何统计，用于长假暂停等临时场景） ——
const suspend = async (row) => {
  try {
    await ElMessageBox.confirm(
      `确认停用「${row.name}（${row.attNumber}）」？\n停用期间不计入任何考勤统计（含历史月份报表）。\n若是员工离职，请改用「离职登记」并填写离职日期，以便保留历史报表。`,
      '停用人员', { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' })
  } catch (e) { return }
  try {
    await api.person.toggleStatus(row.id, 0)
    ElMessage.success('已停用')
    loadData()
    notifyChanged()
  } catch (e) { ElMessage.error('操作失败：' + (e.message || '')) }
}

// —— 启用（复职：清除离职日期，重新纳入统计） ——
const enable = async (row) => {
  try {
    await api.person.toggleStatus(row.id, 1)
    ElMessage.success('已启用，重新纳入考勤统计')
    loadData()
    notifyChanged()
  } catch (e) { ElMessage.error('操作失败：' + (e.message || '')) }
}

const restore = async (row) => {
  try {
    await ElMessageBox.confirm(
      `确认恢复「${row.name}（${row.attNumber}）」？\n恢复后状态为在职，其历史考勤将重新纳入日汇总与报表统计。` +
      (isSuper ? '\n白名单不会自动启用，如仍需视同出勤请到「白名单」页手动开启。' : ''),
      '恢复人员', { type: 'warning', confirmButtonText: '恢复', cancelButtonText: '取消' })
  } catch (e) { return }
  try {
    await api.person.restore(row.id)
    ElMessage.success('已恢复')
    loadData()
    notifyChanged()
  } catch (e) { ElMessage.error('恢复失败：' + (e.message || '')) }
}

// —— 免考勤设置（经领导批准不参与日常打卡考核） ——
const todayStr = () => {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
const exemptActive = (row) => {
  if (!row || row.attendanceExempt !== 1) return false
  const t = todayStr()
  if (row.exemptStart && t < row.exemptStart) return false
  if (row.exemptEnd && t > row.exemptEnd) return false
  return true
}
const exemptStateText = (row) => {
  if (!row || row.attendanceExempt !== 1) return ''
  if (exemptActive(row)) return '免考勤'
  return row.exemptStart && todayStr() < row.exemptStart ? '免考勤·未开始' : '免考勤·已结束'
}
const exemptTip = (row) => {
  const range = `${row.exemptStart || '不限'} ~ ${row.exemptEnd || '长期'}`
  return `免考勤区间 ${range}；期间不计入应出勤与考核（不产生缺卡/迟到/异常），在职身份与人数不变`
    + (row.exemptReason ? `；说明：${row.exemptReason}` : '')
}
const exemptVisible = ref(false)
const exemptRow = ref(null)
const exemptForm = reactive({ enabled: false, start: '', end: '', reason: '' })
const openExempt = (row) => {
  exemptRow.value = row
  Object.assign(exemptForm, {
    enabled: row.attendanceExempt === 1,
    start: row.exemptStart || todayStr(),
    end: row.exemptEnd || '',
    reason: row.exemptReason || ''
  })
  exemptVisible.value = true
}
const saveExempt = async () => {
  if (!exemptRow.value) return
  if (exemptForm.enabled && !exemptForm.start) { ElMessage.warning('请选择免考勤开始日期'); return }
  if (exemptForm.enabled && exemptForm.end && exemptForm.end < exemptForm.start) {
    ElMessage.warning('结束日期不能早于开始日期'); return
  }
  try {
    const r = await api.person.setExempt(exemptRow.value.id, {
      attendanceExempt: exemptForm.enabled ? 1 : 0,
      exemptStart: exemptForm.enabled ? exemptForm.start : null,
      exemptEnd: exemptForm.enabled ? (exemptForm.end || null) : null,
      exemptReason: exemptForm.enabled ? exemptForm.reason : null
    })
    let msg = exemptForm.enabled
      ? '已设置免考勤，免考勤期间不计入应出勤与考核'
      : '已取消免考勤，恢复参与考勤考核'
    if (isSuper && exemptForm.enabled && r && r.whitelistDisabled > 0) {
      msg += `；已自动停用白名单 ${r.whitelistDisabled} 条`
    }
    ElMessage.success(msg)
    exemptVisible.value = false
    loadData()
    loadStats()
    notifyChanged()
  } catch (e) { ElMessage.error('操作失败：' + (e.message || '')) }
}

// —— 批量导入花名册 ——
const importVisible = ref(false)
const importFileRef = ref(null)
const importFile = ref(null)
const importFileName = ref('')
const importing = ref(false)
const importResult = ref(null)
const openImport = () => {
  importFile.value = null
  importFileName.value = ''
  importResult.value = null
  importing.value = false
  importVisible.value = true
}
const onPickFile = (e) => {
  const f = e.target.files && e.target.files[0]
  if (!f) return
  importFile.value = f
  importFileName.value = f.name
  importResult.value = null
  e.target.value = ''
}
const doImport = async () => {
  if (!importFile.value) { ElMessage.warning('请先选择文件'); return }
  importing.value = true
  importResult.value = null
  try {
    const r = await api.person.import(importFile.value)
    importResult.value = r
    if (r.importedRows > 0) {
      ElMessage.success(`成功导入 ${r.importedRows} 人` + (r.skippedRows > 0 ? `，跳过 ${r.skippedRows} 行` : ''))
      loadData()
      notifyChanged()
    } else {
      ElMessage.warning('没有任何行被导入，请查看下方失败原因')
    }
  } catch (e) {
    // 拦截器已弹出后端返回的具体原因
  } finally { importing.value = false }
}
const closeImportAndReload = () => {
  importVisible.value = false
  query.page = 1
  loadData()
  notifyChanged()
}

// —— 导出花名册 ——
const exporting = ref(false)
const exportRoster = async () => {
  exporting.value = true
  try {
    const params = {}
    if (query.department) params.department = query.department
    const blob = await api.export.person(params)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    const d = new Date()
    const stamp = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
    a.download = `人员花名册_${stamp}.xlsx`
    a.click()
    URL.revokeObjectURL(url)
  } catch (e) {
    // 拦截器已提示
  } finally { exporting.value = false }
}

onMounted(() => {
  query.department = props.department || ''
  if (hasPerm('person.view')) loadData()
})
</script>

<template>
  <div>
    <el-alert v-if="!hasPerm('person.view')" type="warning" :closable="false"
      title="当前账号没有「查看人员档案」权限，无法查看或编辑部门下的人员。" />

    <template v-else>
      <div v-if="stats" class="person-stats">
        <el-tooltip content="总人数（在职）= 当前范围内在职在册人数，不含离职、停用、已删除，也不含已归入「数据保留人员」固定部门的人员（转入即自动登记离职）；总人数（在职） − 免考勤 = 当日应参与打卡人数。只随所选部门范围变化，不受姓名搜索、状态筛选影响" placement="top">
          <span>总人数（在职） <b class="is-active">{{ stats.active }}</b>；</span>
        </el-tooltip>
        <el-tooltip content="当前生效免考勤（在职且在免考勤区间内），点击数字查看名单及免考勤说明；总人数（在职） − 免考勤 = 当日应参与打卡人数" placement="top">
          <span>免考勤 <b class="is-exempt is-clickable" @click="openExemptList">{{ stats.exempt || 0 }}</b>；</span>
        </el-tooltip>
      </div>

      <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
        <el-input v-model="query.keyword" placeholder="姓名/考勤号码" style="width:180px" clearable @keyup.enter="loadData" />
        <el-select v-if="!deptLocked" v-model="query.department" placeholder="部门" clearable filterable style="width:180px" @change="onFilterChange">
          <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
        </el-select>
        <el-select v-model="query.statusFilter" placeholder="人员状态" clearable style="width:130px" @change="onFilterChange">
          <el-option label="在职" value="ACTIVE" />
          <el-option label="离职" value="LEAVED" />
          <el-option label="停用" value="SUSPENDED" />
        </el-select>
        <el-button type="primary" @click="loadData">查询</el-button>
        <el-button v-perm="'person.edit'" type="success" @click="openDialog()">新增人员</el-button>
        <el-button v-perm="'person.edit'" type="primary" plain @click="openImport">批量导入</el-button>
        <el-button v-perm="'person.view'" plain :loading="exporting" @click="exportRoster">导出花名册</el-button>
        <el-switch v-if="isSuper" v-model="query.includeDeleted" active-text="显示已删除" style="margin-left:auto"
          @change="onToggleDeleted" />
      </div>

      <el-alert v-if="query.includeDeleted" type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
        title="已显示被删除的人员：恢复后状态为在职，历史考勤会重新纳入统计。" />

      <el-table :data="tableData" border stripe size="small" v-loading="loading" :row-class-name="rowClass">
        <el-table-column prop="name" label="姓名" min-width="130">
          <template #default="{row}">
            <span :style="row.deleted === 1 ? 'color:#a8abb2;text-decoration:line-through' : ''">{{ row.name }}</span>
            <el-tooltip v-if="row.attendanceExempt === 1" :content="exemptTip(row)" placement="top">
              <el-tag :type="exemptActive(row) ? 'primary' : 'info'" size="small" effect="plain"
                style="margin-left:6px">{{ exemptStateText(row) }}</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column prop="attNumber" label="考勤号码" width="110" />
        <el-table-column v-if="!deptLocked" prop="department" label="部门" min-width="140" show-overflow-tooltip />
        <el-table-column label="状态" width="100">
          <template #default="{row}">
            <el-tag v-if="row.deleted === 1" type="danger" size="small" effect="plain">已删除</el-tag>
            <el-tooltip v-else-if="isArchiveRow(row)" content="已归入系统固定部门「数据保留人员」：自动登记离职，不再纳入打卡考勤统计（历史记录照常保留）" placement="top">
              <el-tag type="warning" size="small" effect="plain">归档·离职</el-tag>
            </el-tooltip>
            <el-tag v-else-if="row.status === 1" type="success" size="small">在职</el-tag>
            <el-tooltip v-else-if="row.leaveDate" :content="'离职日期 ' + row.leaveDate + '：该日期之前的历史考勤仍计入统计'" placement="top">
              <el-tag type="warning" size="small" effect="plain">离职</el-tag>
            </el-tooltip>
            <el-tag v-else type="info" size="small" effect="plain">停用</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最后一次打卡" min-width="185">
          <template #default="{row}">
            <el-tooltip v-if="lastPunchClass(row)" :content="lastPunchTip(row)" placement="top">
              <span :class="lastPunchClass(row)">{{ lastPunchText(row) }}</span>
            </el-tooltip>
            <span v-else>{{ lastPunchText(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="创建时间" min-width="160" />
        <el-table-column label="操作" min-width="310">
          <template #default="{row}">
            <div class="row-actions">
              <template v-if="row.deleted === 1">
                <el-button v-if="isSuper" v-perm="'person.edit'" link type="primary" size="small" @click="restore(row)">恢复</el-button>
              </template>
              <template v-else-if="row.status === 1">
                <el-button v-perm="'person.edit'" link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
                <el-button v-perm="'person.edit'" link type="primary" size="small" @click="openExempt(row)">免考勤</el-button>
                <el-button v-perm="'person.edit'" link type="warning" size="small" @click="openLeaveDialog(row)">离职登记</el-button>
                <el-button v-perm="'person.edit'" link size="small" @click="suspend(row)">停用</el-button>
              </template>
              <template v-else>
                <el-button v-perm="'person.edit'" link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
                <el-button v-if="!isArchiveRow(row)" v-perm="'person.edit'" link type="success" size="small" @click="enable(row)">启用</el-button>
              </template>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination style="margin-top:16px;justify-content:flex-end;display:flex"
        v-model:current-page="query.page" :page-size="query.size" :total="total"
        layout="total, prev, pager, next" @current-change="loadData" />

      <el-dialog v-model="dialogVisible" :title="form.id ? '编辑人员' : '新增人员'" width="460px">
        <el-form :model="form" label-width="80px">
          <el-form-item label="姓名"><el-input v-model="form.name" /></el-form-item>
          <el-form-item label="考勤号码">
            <el-input v-model="form.attNumber" @blur="checkAtt" />
            <el-alert v-if="!form.id" type="info" :closable="false"
              style="width:100%;margin-top:6px;padding:6px 10px;font-size:12px;line-height:1.6"
              title="考勤号以考勤机为准：请先在考勤机上录入人脸/指纹，记住设备上生成的考勤编号，再按该编号填写此处。两处不一致将导致打卡无法归属到人。" />
            <el-alert v-else type="warning" :closable="false"
              style="width:100%;margin-top:6px;padding:6px 10px;font-size:12px;line-height:1.6"
              :title="isSuper
                ? '修改考勤号后，该人的历史打卡、白名单与登录账号关联会自动一并迁移。但仍请先在考勤机上改成同一编号：设备继续按旧号推送时，系统会把旧号当成新人员自动建档。'
                : '修改考勤号后，该人的历史打卡与登录账号关联会自动一并迁移。但仍请先在考勤机上改成同一编号：设备继续按旧号推送时，系统会把旧号当成新人员自动建档。'" />
            <div v-if="attNumberTip" :style="{fontSize:'12px',marginTop:'4px',color: attNumberOccupied ? 'var(--el-color-danger)' : 'var(--el-color-success)'}">{{ attNumberTip }}</div>
          </el-form-item>
          <el-form-item label="部门">
            <div style="display:flex;gap:8px;width:100%">
              <el-select v-model="form.department" placeholder="选择部门" filterable clearable style="flex:1" allow-create>
                <el-option-group v-for="g in deptGroups" :key="g.label" :label="g.label">
                  <el-option v-for="d in g.options" :key="d" :label="d === g.label ? `${d}（一级）` : `└ ${d}`" :value="d" />
                </el-option-group>
              </el-select>
              <el-button @click="quickAddDept">新部门</el-button>
            </div>
            <el-alert v-if="isArchiveDept" type="warning" :closable="false"
              style="width:100%;margin-top:6px;padding:6px 10px;font-size:12px;line-height:1.6"
              title="「数据保留人员」为系统固定部门：保存后自动登记离职（离职日期默认当天），不再纳入打卡考勤统计，历史记录照常保留。如需当天即不纳入，请把离职日期改为前一天。" />
          </el-form-item>
          <el-form-item v-if="form.id" label="状态">
            <el-radio-group v-model="form.status">
              <el-radio :value="1" :disabled="isArchiveDept">在职</el-radio>
              <el-radio :value="0">停用</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="入职日期">
            <el-date-picker v-model="form.hireDate" type="date" value-format="YYYY-MM-DD"
              placeholder="选填，用于花名册台账" style="width:100%" />
          </el-form-item>
          <el-form-item v-if="form.id && form.status === 0" label="离职日期">
            <el-date-picker v-model="form.leaveDate" type="date" value-format="YYYY-MM-DD"
              placeholder="不填=纯停用（不计入统计）" style="width:100%" />
            <div style="font-size:12px;color:#909399;margin-top:2px">
              填写后：离职日期之前的历史考勤照常计入统计，之后的不再纳入
            </div>
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" @click="save">保存</el-button>
        </template>
      </el-dialog>

      <!-- 离职登记：需填离职日期（默认当天），日期之前的报表完整保留 -->
      <el-dialog v-model="leaveDialogVisible" title="离职登记" width="420px">
        <el-alert type="info" :closable="false" style="margin-bottom:14px;font-size:12px"
          title="登记后：离职日期之前的历史考勤照常计入统计与报表；之后的日期不再纳入统计，也不再产生缺勤记录。打卡数据永久保留。" />
        <el-form label-width="80px">
          <el-form-item label="人员">
            <span>{{ leaveRow ? leaveRow.name + '（' + leaveRow.attNumber + '）' : '' }}</span>
          </el-form-item>
          <el-form-item label="离职日期" required>
            <el-date-picker v-model="leaveDate" type="date" value-format="YYYY-MM-DD" style="width:100%" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="leaveDialogVisible = false">取消</el-button>
          <el-button type="warning" @click="confirmLeave">确认离职</el-button>
        </template>
      </el-dialog>

      <!-- 免考勤设置：经领导批准不参与日常打卡考核 -->
      <el-dialog v-model="exemptVisible" title="免考勤设置" width="480px">
        <el-alert type="info" :closable="false" style="margin-bottom:14px;font-size:12px;line-height:1.7"
          :title="'免考勤期间：不计入应出勤（日汇总、看板、异常考勤、出勤率均跳过，不产生缺卡/迟到/异常行）；在职身份与人数统计不变；偶有真实打卡记录照常保留但不参与考核。' + (isSuper ? '启用时自动停用其白名单条目。' : '')" />
        <el-form label-width="96px">
          <el-form-item label="人员">
            <span>{{ exemptRow ? exemptRow.name + '（' + exemptRow.attNumber + '）' : '' }}</span>
          </el-form-item>
          <el-form-item label="启用免考勤">
            <el-switch v-model="exemptForm.enabled" active-text="免考勤" inactive-text="正常考核" />
          </el-form-item>
          <template v-if="exemptForm.enabled">
            <el-form-item label="开始日期" required>
              <el-date-picker v-model="exemptForm.start" type="date" value-format="YYYY-MM-DD"
                style="width:100%" />
            </el-form-item>
            <el-form-item label="结束日期">
              <el-date-picker v-model="exemptForm.end" type="date" value-format="YYYY-MM-DD"
                placeholder="留空 = 长期，到期自动恢复考核" style="width:100%" />
            </el-form-item>
            <el-form-item label="批准说明">
              <el-input v-model="exemptForm.reason" type="textarea" :rows="2" maxlength="200" show-word-limit
                placeholder="选填：批准领导 / 依据 / 备注" />
            </el-form-item>
          </template>
        </el-form>
        <template #footer>
          <el-button @click="exemptVisible = false">取消</el-button>
          <el-button type="primary" @click="saveExempt">保存</el-button>
        </template>
      </el-dialog>

      <!-- 当前免考勤人员名单：点击统计条「免考勤」数字打开，直接展示每人免考勤说明 -->
      <el-dialog v-model="exemptListVisible" :title="deptLocked ? `「${query.department}」当前免考勤人员` : '当前免考勤人员'" width="880px">
        <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
          title="以下为当前范围内生效的免考勤人员（在职且今天落在免考勤区间内），直接列出每人的免考勤区间与批准说明；免考勤期间不计入应出勤与考核，在职身份与人数不变。" />
        <el-table :data="exemptList" border stripe size="small" v-loading="exemptListLoading" max-height="420">
          <el-table-column prop="name" label="姓名" width="100" />
          <el-table-column prop="attNumber" label="考勤号码" width="105" />
          <el-table-column v-if="!deptLocked" prop="department" label="部门" min-width="130" />
          <el-table-column label="免考勤区间" min-width="180">
            <template #default="{row}">{{ (row.exemptStart || '不限') + ' ~ ' + (row.exemptEnd || '长期') }}</template>
          </el-table-column>
          <el-table-column label="免考勤说明" min-width="230">
            <template #default="{row}">
              <span class="exempt-reason-full">{{ row.exemptReason || '未填写说明' }}</span>
            </template>
          </el-table-column>
        </el-table>
        <template #footer>
          <el-button @click="exemptListVisible = false">关闭</el-button>
        </template>
      </el-dialog>

      <!-- 批量导入花名册：逐行独立入库，失败行单独列出 -->
      <el-dialog v-model="importVisible" title="批量导入人员花名册" width="800px" top="6vh">
        <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px;line-height:1.7"
          title="表头需包含「姓名」和「考勤号（或工号）」，两列都按名称识别，列顺序随意；部门、入职日期、状态为可选列。部门名如果还不存在，会自动建立部门档案。" />
        <div style="display:flex;gap:12px;align-items:center;flex-wrap:wrap">
          <input ref="importFileRef" type="file" accept=".xlsx,.xls,.csv,.txt" style="display:none" @change="onPickFile" />
          <el-button type="primary" plain @click="importFileRef && importFileRef.click()">选择文件</el-button>
          <span v-if="importFileName" style="color:#606266;font-size:13px">{{ importFileName }}</span>
          <el-button type="primary" :loading="importing" :disabled="!importFile" @click="doImport">开始导入</el-button>
        </div>

        <template v-if="importResult">
          <el-descriptions :column="3" border size="small" style="margin-top:16px">
            <el-descriptions-item label="文件总行数">{{ importResult.totalRows }}</el-descriptions-item>
            <el-descriptions-item label="成功导入">
              <b :style="{ color: importResult.importedRows > 0 ? '#67c23a' : '#f56c6c' }">{{ importResult.importedRows }}</b>
            </el-descriptions-item>
            <el-descriptions-item label="跳过">{{ importResult.skippedRows }}</el-descriptions-item>
          </el-descriptions>

          <el-alert v-if="importResult.createdDepartments && importResult.createdDepartments.length"
            type="success" :closable="false" style="margin-top:12px;font-size:12px"
            :title="`自动新建部门 ${importResult.createdDepartments.length} 个：${importResult.createdDepartments.join('、')}`" />

          <el-alert v-if="importResult.importedRows === 0" type="error" :closable="false"
            style="margin-top:12px;font-size:12px"
            title="一条都没有导入。请对照下方失败原因检查：多为考勤号已被占用，或表头没被识别出来。" />

          <template v-if="importResult.errors && importResult.errors.length">
            <div style="margin-top:14px;font-size:13px;color:#606266">
              未导入明细（共 {{ importResult.errorCount }} 行，最多显示 200 行）
            </div>
            <el-table :data="importResult.errors" border stripe size="small" max-height="260" style="margin-top:8px">
              <el-table-column prop="row" label="Excel 行号" width="90" />
              <el-table-column prop="name" label="姓名" width="100" />
              <el-table-column prop="attNumber" label="考勤号" width="100" />
              <el-table-column prop="reason" label="原因" show-overflow-tooltip />
            </el-table>
          </template>
        </template>

        <template #footer>
          <el-button @click="importVisible = false">关闭</el-button>
          <el-button v-if="importResult && importResult.importedRows > 0" type="primary" @click="closeImportAndReload">
            完成，查看人员列表
          </el-button>
        </template>
      </el-dialog>
    </template>
  </div>
</template>

<style scoped>
.person-stats {
  display:flex;align-items:center;flex-wrap:wrap;gap:2px;
  padding:8px 12px;margin-bottom:12px;border-radius:6px;
  background-color:var(--el-fill-color-light);color:var(--el-text-color-regular);font-size:13px;line-height:1.6;
}
.person-stats b { font-weight:600;color:var(--el-text-color-primary);margin:0 2px; }
.person-stats b.is-active { color:var(--el-color-success); }
.person-stats b.is-leaved { color:var(--el-color-warning); }
.person-stats b.is-suspended { color:var(--el-text-color-secondary); }
.person-stats b.is-exempt { color:var(--el-color-primary); }
.person-stats b.is-clickable { cursor:pointer;text-decoration:underline dotted;text-underline-offset:3px; }
.person-stats b.is-clickable:hover { color:var(--el-color-primary-light-3); }
.person-stats b.is-deleted { color:var(--el-color-danger); }
.row-deleted td { background-color: #fafafa !important; }
.row-departed td { color: #a8abb2; }
.row-actions { display:flex;align-items:center;gap:10px; }
.row-actions .el-button { margin-left:0; }
.exempt-reason-full { white-space:normal;word-break:break-word;line-height:1.5; }
.last-punch-warn { color:var(--el-color-warning);font-weight:600; }
.last-punch-danger { color:var(--el-color-danger);font-weight:600; }
</style>

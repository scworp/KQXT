<template>
  <el-card shadow="never">
    <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
      <el-radio-group v-model="view" @change="onViewChange">
        <el-radio-button value="person">逐人明细</el-radio-button>
        <el-radio-button value="dept">部门汇总</el-radio-button>
      </el-radio-group>
      <el-select v-model="queryDept" placeholder="部门（两个视图都生效）" clearable filterable style="width:200px" @change="onDeptChange">
        <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
      </el-select>
      <template v-if="view === 'person'">
        <el-date-picker v-model="queryDate" type="date" value-format="YYYY-MM-DD" :shortcuts="dateShortcuts" @change="loadData" style="width:160px" />
        <el-select v-model="queryHandled" placeholder="处置状态" clearable style="width:110px" @change="page = 1">
          <el-option label="待处置" :value="0" />
          <el-option label="已处置" :value="1" />
        </el-select>
        <el-switch v-model="onlyAbnormal" active-text="只看异常" @change="page = 1" />
        <el-button type="primary" @click="loadData">查询</el-button>
        <el-button v-perm="'daily.view'" type="success" @click="exportVisible = true" :disabled="!queryDate">导出Excel</el-button>
      </template>
      <template v-else>
        <el-date-picker v-model="deptRange" type="daterange" value-format="YYYY-MM-DD"
          range-separator="至" start-placeholder="开始日期" end-placeholder="结束日期"
          :shortcuts="rangeShortcuts" style="width:280px" @change="loadDeptSummary" />
        <el-button type="primary" @click="loadDeptSummary">查询</el-button>
      </template>
      <span style="color:#909399;font-size:12px">实时计算，无需手动生成</span>
    </div>
    <FilterChips :items="dailyFilterChips" />

    <template v-if="view === 'dept'">
      <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px;line-height:1.7"
        title="按部门汇总区间内的人天：出勤率 = 当天有任意打卡的人数 / 应出勤人天，迟到与缺卡的人天分别计数。用于月度报表与部门间横向对比。" />
      <div v-if="deptTotals" style="display:flex;gap:24px;flex-wrap:wrap;margin-bottom:12px;font-size:13px;color:#606266">
        <span>应出勤人天 <b>{{ deptTotals.total }}</b></span>
        <span>出勤人天 <b>{{ deptTotals.attended }}</b></span>
        <span>整体出勤率 <b style="color:#67c23a">{{ deptTotals.attendanceRate }}</b></span>
        <span>迟到人次 <b style="color:#e6a23c">{{ deptTotals.late }}</b></span>
        <span>缺卡人次 <b style="color:#f56c6c">{{ deptTotals.missing }}</b></span>
        <span style="color:#909399">区间 {{ deptRange[0] }} ~ {{ deptRange[1] }}</span>
      </div>
      <el-alert v-if="archivedGroups.length" type="warning" :closable="false"
        style="margin-bottom:12px;font-size:12px;line-height:1.7"
        :title="`另有 ${archivedGroups.join('、')} 的历史打卡未纳入上表统计：这些考勤号已没有在职人员档案（人员被删除），打卡记录按历史存档保留，因此不计入出勤率。上表合计不含这部分，明细见表格最后一行。`" />
      <el-table :data="deptRows" border stripe size="small" v-loading="loading" max-height="512"
        :default-sort="{ prop: 'attendanceRateNum', order: 'ascending' }"
        :row-class-name="({ row }) => row.archivedOnly ? 'archived-row' : ''">
        <el-table-column prop="department" label="部门" min-width="200" show-overflow-tooltip>
          <template #default="{row}">
            <span>{{ row.department }}</span>
            <el-tooltip v-if="row.archivedOnly" :content="row.note" placement="top">
              <el-tag size="small" type="info" style="margin-left:6px">不计入出勤率</el-tag>
            </el-tooltip>
            <span v-if="row.archivedOnly && row.personCount" style="margin-left:6px;font-size:11px;color:#909399">
              {{ row.personCount }} 人
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="total" label="应出勤人天" width="120" sortable />
        <el-table-column label="出勤率" width="120" prop="attendanceRateNum" sortable>
          <template #default="{row}">
            <span v-if="row.archivedOnly" style="color:#909399">—</span>
            <span v-else :style="{ color: row.attendanceRateNum >= 95 ? '#67c23a' : row.attendanceRateNum >= 85 ? '#e6a23c' : '#f56c6c' }">
              {{ row.attendanceRate }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="late" label="迟到人次" width="110" sortable>
          <template #default="{row}">
            <span :style="row.archivedOnly ? 'color:#c0c4cc' : ''">{{ row.archivedOnly ? '—' : row.late }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="missing" label="缺卡人次" width="110" sortable>
          <template #default="{row}">
            <span :style="row.archivedOnly ? 'color:#c0c4cc' : ''">{{ row.archivedOnly ? '—' : row.missing }}</span>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty description="该区间内没有部门数据（可能都未配置人员或全为休息日）" />
        </template>
      </el-table>
    </template>

    <template v-else>
    <el-table :data="pagedRows" border stripe size="small" v-loading="loading" max-height="555" class="tall-rows">
      <el-table-column prop="personName" label="姓名" width="90" fixed>
        <template #default="{row}">
          <el-tooltip placement="top"
            :content="row.ruleName ? ('适用规则：' + row.ruleName + (row.ruleVersion ? ' v' + row.ruleVersion : '')) : '未匹配到任何规则，该天的异常均因此产生'">
            <span :style="row.ruleName ? '' : 'color:var(--el-color-danger)'">{{ row.personName }}</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="attNumber" label="考勤号码" width="90" />
      <el-table-column prop="department" min-width="130" show-overflow-tooltip>
        <template #header>
          <span>部门</span>
          <el-tooltip placement="top" content="按人员「当前所属部门」统计；考勤记录页显示的是打卡当时的部门，员工调岗后两处可能不同">
            <el-icon style="margin-left:2px;vertical-align:-2px;color:#909399"><QuestionFilled /></el-icon>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="date" label="日期" width="110" />
      <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="132">
        <template #header>
          <div>{{ col.name }}</div>
          <div style="font-size:11px;color:#909399;font-weight:normal">{{ fmtHM(col.start) }} - {{ fmtHM(col.end) }}</div>
        </template>
        <template #default="{row}">
          <template v-if="ptOf(row, col)">
            <el-tooltip :disabled="!ptOf(row, col).fixed"
              :content="fixTip(ptOf(row, col))" placement="top">
              <el-tag :type="ptTag(ptOf(row, col).status)" size="small" :effect="ptOf(row, col).fixed ? 'plain' : 'light'">
                {{ ptText(ptOf(row, col).status) }}{{ ptOf(row, col).fixed ? '·已修正' : '' }}
              </el-tag>
            </el-tooltip>
            <div class="pt-time">
              {{ ptOf(row, col).punchTime ? fmtHM2(ptOf(row, col).punchTime) : '' }}
              <span v-if="ptOf(row, col).lateMinutes" style="color:var(--el-color-danger)">+{{ ptOf(row, col).lateMinutes }}分</span>
            </div>
          </template>
          <span v-else style="color:#c0c4cc">-</span>
        </template>
      </el-table-column>
      <el-table-column label="迟到" width="100">
        <template #default="{row}">
          <span v-if="row.lateCount">{{ row.lateCount }} 次</span>
          <span v-if="row.lateMinutes" style="font-size:11px;color:var(--el-color-danger)"> · {{ row.lateMinutes }} 分</span>
          <span v-if="!row.lateCount && !row.lateMinutes">-</span>
        </template>
      </el-table-column>
      <el-table-column prop="missingCount" label="缺卡" width="60" />
      <el-table-column label="在岗" width="86">
        <template #default="{row}">{{ fmtDuration(row.workMinutes) }}</template>
      </el-table-column>
      <el-table-column label="处置状态" width="100">
        <template #default="{row}">
          <el-tooltip v-if="row.handled === 1" :content="`${handleTypeText(row.handleType)}：${row.handleRemark || '无备注'}`">
            <el-tag type="success" size="small">已处置</el-tag>
          </el-tooltip>
          <el-tag v-else-if="row.abnormal" type="warning" size="small">待处置</el-tag>
          <span v-else>-</span>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="暂无汇总数据（周末或未配置人员）" />
      </template>
    </el-table>
    <div v-if="filteredRows.length > pageSize" style="margin-top:12px;display:flex;justify-content:flex-end">
      <el-pagination v-model:current-page="page" :page-size="pageSize" :total="filteredRows.length"
        layout="total, prev, pager, next" background />
    </div>

    <ExportDialog v-model="exportVisible" title="导出考勤日汇总"
      :scope-text="exportScopeText" :show-range="true"
      :default-start="queryDate" :default-end="queryDate" :on-confirm="doExport" />
    </template>
  </el-card>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'
import dayjs from 'dayjs'
import ExportDialog from '../components/ExportDialog.vue'
import FilterChips from '../components/FilterChips.vue'

const route = useRoute()
const loading = ref(false)
const tableData = ref([])
const departments = ref([])
const pointCols = ref([])
const queryDate = ref(dayjs().format('YYYY-MM-DD'))
const queryDept = ref('')
const queryHandled = ref('')
const onlyAbnormal = ref(false) // 一览页保持全量视角，异常筛选交给处置状态下拉
const dailyFilterChips = computed(() => {
  const items = [{ label: '视图', value: view.value === 'dept' ? '部门汇总' : '逐人明细' }]
  if (queryDept.value) items.push({ label: '部门', value: queryDept.value })
  if (view.value === 'person') {
    if (queryDate.value) items.push({ label: '日期', value: queryDate.value })
    if (queryHandled.value === 0) items.push({ label: '处置状态', value: '待处置', type: 'warning' })
    else if (queryHandled.value === 1) items.push({ label: '处置状态', value: '已处置' })
    if (onlyAbnormal.value) items.push({ label: '范围', value: '只看异常', type: 'warning' })
  } else if (Array.isArray(deptRange.value) && deptRange.value.length === 2) {
    items.push({ label: '区间', value: `${deptRange.value[0]} ~ ${deptRange.value[1]}` })
  }
  return items
})
const page = ref(1)
const pageSize = 50

// —— 部门汇总视图 ——
// 后端 summary/dept 早已实现但此前无前端入口；这里只做展示，统计口径完全复用后端，
// 避免页面上出现第二套"出勤率"算法。
const view = ref('person')
const deptRows = ref([])
const deptRange = ref([dayjs().startOf('month').format('YYYY-MM-DD'), dayjs().format('YYYY-MM-DD')])

const rangeShortcuts = [
  { text: '本周', value: () => [dayjs().startOf('week').add(1, 'day').toDate(), new Date()] },
  { text: '本月', value: () => [dayjs().startOf('month').toDate(), new Date()] },
  { text: '上月', value: () => [dayjs().subtract(1, 'month').startOf('month').toDate(),
    dayjs().subtract(1, 'month').endOf('month').toDate()] },
  { text: '近30天', value: () => [dayjs().subtract(29, 'day').toDate(), new Date()] }
]

// 出勤率是 "97.3%" 这种字符串，排序要用数值，因此额外挂一个数值字段
const parseRate = (s) => {
  const n = parseFloat(String(s || '').replace('%', ''))
  return isNaN(n) ? 0 : n
}

// "已删除人员/无档案遗留打卡"分组：只有打卡事实，没有规则可依，不能算迟到/缺卡
const archivedGroups = computed(() =>
  deptRows.value.filter(r => r.archivedOnly).map(r => `${r.department} ${r.total} 人天`))

const deptTotals = computed(() => {
  if (!deptRows.value.length) return null
  let total = 0, attended = 0, late = 0, missing = 0
  // 只汇总正常部门：把已删除人员的人天算进应出勤会凭空拉低整体出勤率
  for (const r of deptRows.value) {
    if (r.archivedOnly) continue
    total += Number(r.total) || 0
    attended += Number(r.attended) || 0
    late += Number(r.late) || 0
    missing += Number(r.missing) || 0
  }
  return {
    total, attended, late, missing,
    // 与后端日汇总同口径：有任意打卡的人天 / 应出勤人天。
    // 旧写法的 (total-missing)/total 是"无缺卡率"，缺 1 次卡等同全天没来，会把整体出勤率算低
    attendanceRate: total > 0 ? ((attended / total) * 100).toFixed(1) + '%' : '0%'
  }
})

const loadDeptSummary = async () => {
  if (!deptRange.value || !deptRange.value[0] || !deptRange.value[1]) return
  loading.value = true
  try {
    const rows = await api.daily.summaryDept(deptRange.value[0], deptRange.value[1], queryDept.value || undefined)
    deptRows.value = (rows || []).map(r => ({
      ...r,
      // 存档分组没有出勤率：给一个极大值让默认升序排在最后，且不参与颜色分档
      attendanceRateNum: r.archivedOnly ? 9999 : parseRate(r.attendanceRate)
    }))
  } finally { loading.value = false }
}

const onViewChange = (v) => {
  if (v === 'dept') loadDeptSummary()
}

// 部门下拉两视图共用：按当前视图分发查询（此前只在明细视图生效，部门汇总选了没反应）
const onDeptChange = () => {
  if (view.value === 'dept') loadDeptSummary()
  else loadData()
}

// 看板卡片钻取带 date 参数：初始化为钻取日期
if (route.query.date && dayjs(String(route.query.date)).isValid()) {
  queryDate.value = String(route.query.date)
}

// 前端筛选（部门/处置已由后端或上方逻辑过滤，这里统一兜底）+ 分页切片
const filteredRows = computed(() => tableData.value.filter(r => !onlyAbnormal.value || r.abnormal))
const pagedRows = computed(() => filteredRows.value.slice((page.value - 1) * pageSize, page.value * pageSize))

const dateShortcuts = [
  { text: '今天', value: () => new Date() },
  { text: '昨天', value: () => dayjs().subtract(1, 'day').toDate() },
  { text: '7天前', value: () => dayjs().subtract(7, 'day').toDate() }
]

const ptText = (s) => ({ NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }[s] || s || '-')
// 色彩语义与看板/导出底色对齐：缺卡=红（最需关注）
const ptTag = (s) => ({ NORMAL: 'success', LATE: 'warning', MISSING: 'danger', REST: 'info', PENDING: 'info', EXEMPT: 'info' }[s] || 'info')
const handleTypeText = (t) => ({ CORRECT: '补卡', EXEMPT: '免责', CONFIRM: '确认异常' }[t] || t || '处置')
const colKey = (c) => `${c.periodNo}_${c.kind}`
const ptOf = (row, col) => (row._pm || {})[colKey(col)]
const fixTip = (pt) => pt.fixType || pt.fixRemark
  ? `修正：${pt.fixType || '其他'}${pt.fixRemark ? '，原因：' + pt.fixRemark : ''}${pt.fixUser ? '（' + pt.fixUser + '）' : ''}`
  : ''
const fmtHM = (t) => t ? String(t).substring(0, 5) : ''
const fmtHM2 = (t) => t ? String(t).replace('T', ' ').substring(11, 19) : ''
// 在岗时长：签到与签退都齐全的时段合计，缺失时不显示（避免看起来像"上了 0 分钟"）
const fmtDuration = (m) => {
  if (m === null || m === undefined || m <= 0) return '-'
  const h = Math.floor(m / 60), mm = m % 60
  return h > 0 ? `${h}h${mm ? mm + 'm' : ''}` : `${mm}m`
}

const loadPointColumns = async () => {
  try { pointCols.value = await api.status.points() } catch (e) { pointCols.value = [] }
}

const loadData = async () => {
  if (!queryDate.value) return
  loading.value = true
  page.value = 1
  try {
    let rows = await api.daily.byDate(queryDate.value, queryDept.value || undefined)
    if (queryHandled.value !== '' && queryHandled.value !== null && queryHandled.value !== undefined) {
      rows = rows.filter(r => (queryHandled.value === 1 ? r.handled === 1 : r.handled !== 1))
    }
    tableData.value = rows.map(r => {
      const pm = {}
      for (const p of (r.points || [])) pm[`${p.periodNo}_${p.kind}`] = p
      return { ...r, _pm: pm }
    })
    // 部门下拉为次要数据：无 person.view 权限时不请求（防 403 弹窗），仅保留「未分配部门」虚拟项
    if (hasPerm('person.view')) departments.value = await api.person.departments()
    // 没有部门的人员在报表里归一为「未分配部门」，下拉里也要有这个虚拟选项才能筛到他们
    if (!departments.value.includes('未分配部门')) departments.value.push('未分配部门')
  } finally { loading.value = false }
}

const exportVisible = ref(false)
const exportScopeText = computed(() => {
  const parts = [`部门：${queryDept.value || '全部'}`]
  parts.push(`处置：${queryHandled.value === 1 ? '已处置' : queryHandled.value === 0 ? '待处置' : '全部'}`)
  return '当前筛选 — ' + parts.join('，') + '（导出时会一并带上）'
})

const doExport = async (opts) => {
  try {
    const sd = opts.startDate || queryDate.value
    const ed = opts.endDate || sd
    const modeText = { DEPARTMENT: '按部门', PERSON: '按人员' }[opts.groupBy] || ''
    const blob = await api.export.daily({
      startDate: sd, endDate: ed,
      department: queryDept.value || '',
      handled: queryHandled.value === '' || queryHandled.value == null ? '' : queryHandled.value,
      groupBy: opts.groupBy
    })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `考勤日汇总${modeText ? '_' + modeText : ''}_${sd}_${ed}.xlsx`
    a.click()
    URL.revokeObjectURL(url)
    ElMessage.success(`导出成功（${sd === ed ? sd : sd + '~' + ed}${modeText ? '，' + modeText : ''}）`)
  } catch (e) { if (!e || !e.handled) ElMessage.error('导出失败：' + (e && (e.msg || e.message) ? (e.msg || e.message) : '请检查筛选条件')) }
}

onMounted(async () => {
  await loadPointColumns()
  await loadData()
})
</script>

<style>
.pt-time {
  font-size: 11px;
  color: #909399;
  line-height: 16px;
  margin-top: 2px;
}
/* 行高统一 50px（含时段打卡时间的行本来就是 50），配合 max-height = 表头 55 + 50×N 避免底部裁出半行 */
.tall-rows .el-table__body td.el-table__cell { height: 50px; }
/* 仅历史存档的分组（人员已删除）：整行淡化，避免被当成正常部门读数字 */
.el-table .archived-row {
  background: #fafafa;
  color: #909399;
}
</style>
<template>
  <div class="dash">
    <!-- 顶部工具条：日期 / 部门 / 异常过滤 / 待处置入口 -->
    <div class="toolbar">
      <div class="tb-group">
        <span class="tb-label">考勤日期</span>
        <el-date-picker v-model="queryDate" type="date" value-format="YYYY-MM-DD"
          :shortcuts="dateShortcuts" @change="onDateChange" style="width:150px" />
        <el-select v-model="queryDept" placeholder="全部部门" clearable filterable
          style="width:170px" @change="page = 1">
          <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
        </el-select>
        <el-switch v-model="onlyAbnormal" active-text="只看异常" />
        <span v-if="filteredRows.length !== dailyList.length" class="tb-count">
          显示 {{ filteredRows.length }} / {{ dailyList.length }} 人
        </span>
      </div>
      <div class="tb-group">
        <el-tag v-if="stats.pendingExceptions > 0" type="warning" effect="light" round>
          待处置异常 {{ stats.pendingExceptions }} 条
          <el-link type="primary" :underline="false" style="margin-left:6px;font-size:12px"
            @click="$router.push('/exception')">去处理</el-link>
        </el-tag>
        <el-button size="small" @click="loadData">刷新</el-button>
      </div>
    </div>

    <el-alert v-if="canSeeDevices && offlineDevices.length" type="warning" :closable="false" style="margin-bottom:14px">
      <template #title>
        {{ offlineDevices.length }} 台设备长时间未推送数据（机器号：{{ offlineDevices.map(d => d.machineNo).join('、') }}），可能存在漏采
        <el-link type="primary" :underline="false" style="margin-left:8px" @click="$router.push('/device')">查看设备</el-link>
      </template>
    </el-alert>

    <!-- 核心指标：出勤率主卡 + 五项分指标 -->
    <div class="kpi-row">
      <div class="kpi-main" title="点击查看出勤人员名单" @click="drill(rateCard)">
        <div class="kpi-main-head">
          <span class="kpi-label">出勤率</span>
          <span class="kpi-hint">{{ queryDate }}</span>
        </div>
        <div class="kpi-main-body">
          <div class="ring" :style="{ '--p': rateNum }">
            <span>{{ stats.attendanceRate || '0%' }}</span>
          </div>
          <div class="kpi-main-meta">
            <div class="kpi-main-num">{{ stats.attended ?? 0 }}<em>/{{ stats.total ?? 0 }}</em> 人</div>
            <div class="kpi-main-desc">应出勤人员中已出勤</div>
            <div class="kpi-delta" :style="{ color: rateCard.deltaColor }">
              <template v-if="rateCard.delta !== null">
                较前日 {{ rateCard.delta > 0 ? '↑' : rateCard.delta < 0 ? '↓' : '' }}{{ rateCard.delta > 0 ? '+' : '' }}{{ rateCard.delta }}{{ rateCard.unit }}
              </template>
              <template v-else>无环比数据</template>
            </div>
          </div>
        </div>
      </div>

      <div class="kpi-grid">
        <div class="kpi" v-for="c in subCards" :key="c.label" :title="`点击查看${c.label}人员名单`" @click="drill(c)">
          <div class="kpi-label">{{ c.label }}</div>
          <div class="kpi-value" :style="{ color: c.color || '#303133' }">{{ c.value }}</div>
          <div class="kpi-delta" :style="{ color: c.deltaColor }">
            <template v-if="c.delta !== null">
              {{ c.delta > 0 ? '↑' : c.delta < 0 ? '↓' : '' }}{{ c.delta > 0 ? '+' : '' }}{{ c.delta }}{{ c.unit || '' }}
            </template>
            <template v-else>&nbsp;</template>
          </div>
        </div>
      </div>

      <!-- 外出频率速览卡：与出勤率主卡并列的首屏第二主卡，点击跳转到本页完整排行 -->
      <div v-if="canSeeOuting" class="kpi-outing" title="点击查看部门外出与高频人员排行" @click="scrollToOuting">
        <div class="kpi-main-head">
          <span class="ko-title">外出频率 · 近 30 天</span>
          <span class="kpi-hint">截至 {{ queryDate }}</span>
        </div>
        <div class="ko-body">
          <div class="ko-num">{{ outingOverview.outingSlots || 0 }}<em>时段</em></div>
          <div class="ko-rate">{{ pct(outingOverview.rate) }}<span>整体外出率</span></div>
        </div>
        <div class="ko-meta">
          <span>高频 <b>{{ outingOverview.highFreqCount || 0 }}</b> 人</span>
          <span>涉及 <b>{{ outingOverview.deptCount || 0 }}</b> 部门</span>
          <span>人均月均 <b>{{ outingOverview.avgMonthlyPerPerson || 0 }}</b></span>
        </div>
        <div class="ko-bars" v-if="outingBars.length" title="近 30 天外出时段分布">
          <i v-for="(b, i) in outingBars" :key="i" :style="{ height: Math.max(4, b) + '%' }"></i>
        </div>
        <div class="ko-link">查看部门与高频人员排行 →</div>
      </div>
    </div>

    <!-- 趋势 + 部门出勤分布 -->
    <el-row :gutter="16" style="margin-bottom:16px">
      <el-col :xs="24" :lg="16">
        <el-card shadow="never" class="panel">
          <div class="panel-head">
            <span class="panel-title">近 30 天出勤率趋势</span>
            <span class="panel-sub">截至 {{ queryDate }}，周末与节假日自动跳过</span>
          </div>
          <div ref="trendRef" style="height:240px"></div>
        </el-card>
      </el-col>
      <el-col :xs="24" :lg="8">
        <el-card shadow="never" class="panel">
          <div class="panel-head">
            <span class="panel-title">部门出勤分布</span>
            <span class="panel-sub">点击联动筛选</span>
          </div>
          <div v-if="deptStats.length" class="dept-list">
            <div v-for="d in deptStats" :key="d.dept" class="dept-item"
              :class="{ active: queryDept === d.dept }" @click="toggleDept(d.dept)">
              <div class="dept-line">
                <span class="dept-name" :title="d.dept">{{ d.dept }}</span>
                <span class="dept-num">{{ d.attended }}/{{ d.total }} · {{ d.rate }}%</span>
              </div>
              <div class="dept-bar">
                <i :style="{ width: d.rate + '%', background: d.rate >= 90 ? '#16a34a' : d.rate >= 70 ? '#ea580c' : '#dc2626' }"></i>
              </div>
            </div>
          </div>
          <el-empty v-else description="当天暂无部门数据" :image-size="56" />
        </el-card>
      </el-col>
    </el-row>

    <!-- 外出频率统计（部门汇总 + 授权账号个人排行，紧随趋势区、人员明细之前） -->
    <DashboardOuting v-if="canSeeOuting" id="outing-stats" :anchor-date="queryDate" :department="queryDept"
      @overview="o => outingOverview = o" @stats="s => outingStatsRaw = s" @pick-dept="toggleDept" @drill="gotoOutingDrill" />

    <!-- 人员明细 -->
    <el-card shadow="never" class="panel">
      <div class="panel-head">
        <span class="panel-title">人员考勤明细</span>
        <span class="panel-sub" v-if="!isRestDay && !loadError">{{ filteredRows.length }} 人</span>
      </div>
      <div v-if="loadError">
        <el-result icon="warning" title="数据加载失败" :sub-title="loadError">
          <template #extra><el-button type="primary" @click="loadData">重试</el-button></template>
        </el-result>
      </div>
      <div v-else-if="isRestDay" style="padding:24px 0">
        <el-empty description="所选日期为休息日（周末/节假日），无考勤汇总" :image-size="80" />
      </div>
      <template v-else>
        <el-table :data="pagedRows" v-loading="loading" size="small" border max-height="505" class="tall-rows">
          <el-table-column prop="personName" label="姓名" width="100" fixed />
          <el-table-column prop="department" min-width="120" show-overflow-tooltip>
            <template #header>
              <span>部门</span>
              <el-tooltip placement="top" content="按人员「当前所属部门」统计；考勤记录页显示的是打卡当时的部门，员工调岗后两处可能不同">
                <el-icon style="margin-left:2px;vertical-align:-2px;color:#909399"><QuestionFilled /></el-icon>
              </el-tooltip>
            </template>
          </el-table-column>
          <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="126">
            <template #header>
              <div>{{ col.name }}</div>
              <div style="font-size:11px;color:#909399;font-weight:normal">{{ fmtHM(col.start) }} - {{ fmtHM(col.end) }}</div>
            </template>
            <template #default="{row}">
              <template v-if="ptOf(row, col)">
                <el-tag :type="ptTag(ptOf(row, col).status)" size="small" :effect="ptOf(row, col).fixed ? 'plain' : 'light'">
                  {{ ptText(ptOf(row, col).status) }}{{ ptOf(row, col).fixed ? '·已修正' : '' }}
                </el-tag>
                <div class="pt-time">{{ ptOf(row, col).punchTime ? fmtHM2(ptOf(row, col).punchTime) : '' }}</div>
              </template>
              <span v-else style="color:#c0c4cc">-</span>
            </template>
          </el-table-column>
          <el-table-column prop="lateCount" label="迟到" width="60" />
          <el-table-column prop="missingCount" label="缺卡" width="60" />
        </el-table>
        <div v-if="filteredRows.length > pageSize" class="pager">
          <el-pagination v-model:current-page="page" :page-size="pageSize" :total="filteredRows.length"
            layout="total, prev, pager, next" background />
        </div>
      </template>
    </el-card>

    <!-- 异常模式（个人 + 部门 + 周几 + 规则 + 设备） -->
    <el-card shadow="never" class="panel" style="margin-top:16px">
      <div class="panel-head">
        <span class="panel-title">
          异常模式提示
          <el-tooltip placement="top" :content="patternRuleTip">
            <el-icon style="margin-left:3px;vertical-align:-2px;color:#909399"><QuestionFilled /></el-icon>
          </el-tooltip>
        </span>
        <span class="panel-sub">近 30 天，截至 {{ queryDate }}{{ patterns.length ? ' · 共 ' + patterns.length + ' 条' : '' }}</span>
      </div>
      <el-table v-if="patterns.length" :data="patterns" size="small" border max-height="320">
        <el-table-column label="模式" width="108">
          <template #default="{row}">
            <el-tag :type="patternTag(row.kind)" size="small">{{ patternText(row.kind) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="subject" label="对象" min-width="170" show-overflow-tooltip />
        <el-table-column prop="detail" label="详情" min-width="320" show-overflow-tooltip />
      </el-table>
      <el-empty v-else description="未发现异常模式" :image-size="60" />
    </el-card>

    <!-- 卡片钻取：对应人员名单弹窗 -->
    <el-dialog v-model="drillVisible" :title="drillTitle" width="760px">
      <el-table v-if="drillRows.length" :data="drillRows" size="small" border max-height="405" class="tall-rows">
        <el-table-column prop="personName" label="姓名" width="100" fixed />
        <el-table-column prop="department" label="部门" min-width="120" show-overflow-tooltip />
        <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="112">
          <template #header>
            <div>{{ col.name }}</div>
            <div style="font-size:11px;color:#909399;font-weight:normal">{{ fmtHM(col.start) }} - {{ fmtHM(col.end) }}</div>
          </template>
          <template #default="{row}">
            <template v-if="ptOf(row, col)">
              <el-tag :type="ptTag(ptOf(row, col).status)" size="small" :effect="ptOf(row, col).fixed ? 'plain' : 'light'">
                {{ ptText(ptOf(row, col).status) }}{{ ptOf(row, col).fixed ? '·已修正' : '' }}
              </el-tag>
              <div class="pt-time">{{ ptOf(row, col).punchTime ? fmtHM2(ptOf(row, col).punchTime) : '' }}</div>
            </template>
            <span v-else style="color:#c0c4cc">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="lateCount" label="迟到" width="56" />
        <el-table-column prop="missingCount" label="缺卡" width="56" />
      </el-table>
      <el-empty v-else description="该类别人数为 0" :image-size="60" />
      <div style="margin-top:10px;font-size:12px;color:#909399">
        共 {{ drillRows.length }} 人 · 与卡片数字同口径（出勤=当天任一时段有打卡；缺勤=应出勤且全无打卡）
      </div>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted, nextTick } from 'vue'
import api from '../api'
import { hasPerm } from '../utils/perm'
import DashboardOuting from '../components/DashboardOuting.vue'
import { useRouter } from 'vue-router'
import dayjs from 'dayjs'
// echarts 按需引入：折线图 + 画布渲染器，控制打包体积
import * as echarts from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])

const queryDate = ref(dayjs().format('YYYY-MM-DD'))
const stats = ref({})
const prevStats = ref(null)
const dailyList = ref([])
const departments = ref([])
const offlineDevices = ref([])
// 设备在线状态是辅助信息：无 device.view 权限（含被单独 DENY）时不请求、不展示，避免看板弹"权限不足"
const canSeeDevices = hasPerm('device.view')
const canSeeOuting = hasPerm('exception.view')
const outingOverview = ref({})
// 近 30 天外出时段柱状条（复用外出统计接口返回的 trend，不额外请求）
const outingBars = computed(() => {
  const rows = (outingStatsRaw.value && outingStatsRaw.value.trend) || []
  const max = Math.max(1, ...rows.map(r => Number(r.slots) || 0))
  return rows.map(r => Math.round((Number(r.slots) || 0) / max * 100))
})
const outingStatsRaw = ref(null)
const pct = (v) => (v == null ? '0.00%' : (Number(v) * 100).toFixed(2) + '%')
const scrollToOuting = () => {
  const el = document.getElementById('outing-stats')
  if (el) el.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
const router = useRouter()
const patterns = ref([])
const pointCols = ref([])
const trendRef = ref(null)
const queryDept = ref('')
const onlyAbnormal = ref(true) // 首页默认聚焦异常人员，正常人员一键放开
const page = ref(1)
const pageSize = 20
const loadError = ref('')
const loading = ref(false)
let chart = null

const colKey = (c) => `${c.periodNo}_${c.kind}`
const ptOf = (row, col) => (row._pm || {})[colKey(col)]
const ptText = (s) => ({ NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }[s] || s || '-')
// 色彩语义与导出底色对齐：缺卡=红（最需关注）
const ptTag = (s) => ({ NORMAL: 'success', LATE: 'warning', MISSING: 'danger', REST: 'info', PENDING: 'info', EXEMPT: 'info' }[s] || 'info')
const fmtHM = (t) => t ? String(t).substring(0, 5) : ''
const fmtHM2 = (t) => t ? String(t).replace('T', ' ').substring(11, 19) : ''

// 异常模式提示：把「日报表」变成「预警」，口径与后端 AttPatternAnalyzer 一致
const patternText = (k) => ({
  CONSECUTIVE_LATE: '连续迟到', FREQUENT_MISSING: '频繁缺卡',
  DEPT_CLUSTER: '部门聚集', WEEKDAY_SPIKE: '固定周几',
  RULE_UNHEALTHY: '规则异常', DEVICE_MISSING: '设备漏采'
}[k] || k)
const patternTag = (k) => ({
  CONSECUTIVE_LATE: 'warning', FREQUENT_MISSING: 'danger',
  DEPT_CLUSTER: 'warning', WEEKDAY_SPIKE: 'warning',
  RULE_UNHEALTHY: 'danger', DEVICE_MISSING: 'danger'
}[k] || 'info')
const patternRuleTip = '个人：连续工作日迟到≥3天，或近30天全天缺卡≥3天；'
  + '部门：应出勤≥20人天，异常率高于全公司≥15个百分点；'
  + '固定周几：该周几出现≥3次、样本≥20人天，异常率高于其余工作日≥15个百分点；'
  + '规则：适用≥20人天，异常率≥80%（样本≥30），或异常率≥全公司2倍且≥30%；'
  + '设备：此前上午(06:00–11:00)有数据≥3天，之后连续≥3个有打卡数据的工作日该时段无记录。'
  + '启用白名单人员视同出勤，不参与异常模式分析；提示只用于排查，不改变任何判定与统计结果。'

const dateShortcuts = [
  { text: '今天', value: () => new Date() },
  { text: '昨天', value: () => dayjs().subtract(1, 'day').toDate() },
  { text: '7天前', value: () => dayjs().subtract(7, 'day').toDate() }
]

// 环比：异常类上升为坏（红），正常类上升为好（绿）
const deltaOf = (key, badWhenUp) => {
  if (!prevStats.value) return null
  // 出勤率是 "96.5%" 字符串：转数字算百分点差，单位 pp
  if (key === 'attendanceRate') {
    const cur = parseFloat(String(stats.value[key] ?? '').replace('%', ''))
    const prev = parseFloat(String(prevStats.value[key] ?? '').replace('%', ''))
    if (!isFinite(cur) || !isFinite(prev)) return null
    const d = Math.round((cur - prev) * 10) / 10
    return { d, unit: 'pp', color: d === 0 ? '#909399' : (d > 0 ? '#16a34a' : '#dc2626') }
  }
  if (typeof stats.value[key] !== 'number' || typeof prevStats.value[key] !== 'number') return null
  const d = stats.value[key] - prevStats.value[key]
  return { d, color: d === 0 ? '#909399' : ((d > 0) === badWhenUp ? '#dc2626' : '#16a34a') }
}
const cards = computed(() => {
  const mk = (label, key, color, kind, badWhenUp) => {
    const dl = deltaOf(key, badWhenUp)
    return { label, value: stats.value[key] ?? (key === 'attendanceRate' ? '0%' : 0), color, kind,
             unit: dl ? dl.unit : undefined,
             delta: dl ? dl.d : null, deltaColor: dl ? dl.color : '' }
  }
  return [
    mk('应出勤', 'total', '', 'total', false),
    mk('出勤', 'attended', '#2563eb', 'attended', false),
    mk('缺勤', 'absent', '#dc2626', 'absent', false),
    mk('迟到', 'late', '#ea580c', 'late', true),
    mk('出勤率', 'attendanceRate', '#16a34a', 'attended', false)
  ]
})

// 出勤率主卡：环形进度 + 环比
const rateCard = computed(() => cards.value.find(c => c.label === '出勤率') || { delta: null, deltaColor: '' })
const subCards = computed(() => cards.value.filter(c => c.label !== '出勤率'))
const rateNum = computed(() => {
  const v = parseFloat(String(stats.value.attendanceRate ?? '').replace('%', ''))
  return isFinite(v) ? Math.max(0, Math.min(100, v)) : 0
})

// 部门出勤分布：与趋势同口径（当天任一统计点有打卡即出勤），按人数降序取前 8
const deptStats = computed(() => {
  const m = new Map()
  for (const r of dailyList.value) {
    const d = r.department || '未分配部门'
    if (!m.has(d)) m.set(d, { dept: d, total: 0, attended: 0 })
    const o = m.get(d)
    o.total++
    // 出勤判「是否真实打卡」：非超管接口已隐去 punchTime 时刻，改看 punched 标记（与后端同口径）
    if ((r.points || []).some(p => p.punched ?? !!p.punchTime)) o.attended++
  }
  return [...m.values()]
    .map(o => ({ ...o, rate: o.total ? Math.round((o.attended / o.total) * 100) : 0 }))
    .sort((a, b) => b.total - a.total)
    .slice(0, 8)
})

const toggleDept = (d) => {
  queryDept.value = queryDept.value === d ? '' : d
  page.value = 1
}

// 从看板外出排行下钻到核销明细页
const gotoOutingDrill = ({ keyword, range }) => {
  router.push({
    path: '/leaveoff',
    query: { tab: 'detail', keyword: keyword || '', range: (range || []).join(',') }
  })
}

// 卡片钻取：弹出对应人员名单（与卡片同口径，直接过滤当天明细行，无需再请求）
// 口径：出勤=当天任一统计点有打卡（与 dashboardStats/趋势一致）；缺勤=应出勤且全无打卡；迟到=任一点该状态
const rowsByKind = (kind) => dailyList.value.filter(r => {
  const pts = r.points || []
  if (kind === 'total') return true
  if (kind === 'attended') return pts.some(p => p.punched ?? !!p.punchTime)
  if (kind === 'absent') return !pts.some(p => p.punched ?? !!p.punchTime)
  if (kind === 'late') return pts.some(p => p.status === 'LATE')
  return false
})

const drillVisible = ref(false)
const drillTitle = ref('')
const drillRows = ref([])
// 出勤率主卡点击列出的也是"出勤人员"（kind 已映射 attended），标题按 kind 归一
const kindLabel = { total: '应出勤', attended: '出勤', absent: '缺勤', late: '迟到' }
const drill = (c) => {
  drillTitle.value = `${kindLabel[c.kind] || c.label}人员名单 · ${queryDate.value}`
  drillRows.value = rowsByKind(c.kind)
  drillVisible.value = true
}

// 前端筛选：部门 + 只看异常（abnormal 由后端汇总行携带）
const filteredRows = computed(() => dailyList.value.filter(r =>
  (!queryDept.value || r.department === queryDept.value) &&
  (!onlyAbnormal.value || r.abnormal)
))
const pagedRows = computed(() => filteredRows.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const isRestDay = computed(() => {
  const dow = dayjs(queryDate.value).day()
  return (dow === 0 || dow === 6) && dailyList.value.length === 0 && !loadError.value
})

const onDateChange = () => { page.value = 1; loadData() }

const loadData = async () => {
  loading.value = true
  try {
    // 主数据（统计+明细+环比）并行请求，尽快渲染表格
    const [st, dayRows, prev] = await Promise.all([
      api.daily.dashboard(queryDate.value),
      api.daily.byDate(queryDate.value),
      api.daily.dashboard(dayjs(queryDate.value).subtract(1, 'day').format('YYYY-MM-DD'))
    ])
    stats.value = st
    prevStats.value = prev
    dailyList.value = dayRows.map(r => {
      const pm = {}
      for (const p of (r.points || [])) pm[`${p.periodNo}_${p.kind}`] = p
      return { ...r, _pm: pm }
    })
    loadError.value = ''
  } catch (e) {
    loadError.value = (e && (e.msg || e.message)) || '请检查网络后重试'
  } finally {
    loading.value = false
  }
  // 次要数据不阻塞主表渲染；设备/部门列表仅对有对应查看权限的账号请求（无权限不发请求防 403 弹窗）
  if (canSeeDevices) api.device.list().then(devices => { offlineDevices.value = devices.filter(d => d.online !== 1) }).catch(() => {})
  if (hasPerm('person.view')) api.person.departments().then(ds => { departments.value = ds }).catch(() => {})
  api.daily.analysis(queryDate.value).then(ps => { patterns.value = ps }).catch(() => {})
  loadTrend()
}

// 近30天出勤率：当日 (总记录-缺卡人数)/总记录，无记录（周末/未汇总）留空；锚定查询日期
const loadTrend = async () => {
  try {
    const end = dayjs(queryDate.value)
    const start = end.subtract(29, 'day')
    const rows = await api.daily.byRange(start.format('YYYY-MM-DD'), end.format('YYYY-MM-DD'))
    const byDate = {}
    for (const r of rows) {
      const d = r.date
      if (!byDate[d]) byDate[d] = { total: 0, attended: 0 }
      byDate[d].total++
      // 出勤 = 当天任一统计点有真实打卡（punched 标记；非超管接口不下发 punchTime 时刻），与后端 dashboardStats 同口径
      if ((r.points || []).some(p => p.punched ?? !!p.punchTime)) byDate[d].attended++
    }
    const days = [], rates = []
    for (let i = 0; i < 30; i++) {
      const d = start.add(i, 'day')
      const key = d.format('YYYY-MM-DD')
      days.push(key.slice(5))
      const v = byDate[key]
      rates.push(v && v.total > 0 ? +((v.attended / v.total) * 100).toFixed(1) : null)
    }
    await nextTick()
    if (!chart && trendRef.value) {
      chart = echarts.init(trendRef.value)
      window.addEventListener('resize', resizeChart)
    }
    if (chart) {
      chart.setOption({
        grid: { left: 45, right: 20, top: 20, bottom: 25 },
        tooltip: { trigger: 'axis', valueFormatter: (v) => (v == null ? '无数据' : v + '%') },
        xAxis: { type: 'category', data: days, axisLabel: { interval: 4, fontSize: 11 } },
        yAxis: { type: 'value', min: 0, max: 100, axisLabel: { formatter: '{value}%' } },
        series: [{
          type: 'line', data: rates, connectNulls: false, smooth: true,
          symbolSize: 5, lineStyle: { color: '#2563eb' }, itemStyle: { color: '#2563eb' },
          areaStyle: { color: 'rgba(37,99,235,0.08)' }
        }]
      }, true)
    }
  } catch (e) { /* 次要图表失败不打扰主流程 */ }
}

const resizeChart = () => chart && chart.resize()

onMounted(async () => {
  try { pointCols.value = await api.status.points() } catch (e) { pointCols.value = [] }
  await loadData()
})
onUnmounted(() => {
  window.removeEventListener('resize', resizeChart)
  if (chart) { chart.dispose(); chart = null }
})
</script>

<style scoped>
/* 行高统一 50px，配合 max-height = 表头 55 + 50×N 避免底部裁出半行 */
.tall-rows :deep(.el-table__body td.el-table__cell) { height: 50px; }
.dash { min-height: 100%; }

/* 顶部工具条 */
.toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 12px 16px;
  margin-bottom: 16px;
}
.tb-group { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.tb-label { font-size: 13px; color: #606266; font-weight: 600; }
.tb-count { font-size: 12px; color: #909399; }

/* 指标区：出勤主卡 + 四项分指标 + 外出速览主卡（外出与出勤同级并列） */
.kpi-row { display: grid; grid-template-columns: 290px minmax(0, 1fr) 390px; gap: 14px; margin-bottom: 16px; }
.kpi-main {
  background: #fff;
  border: 1px solid #ebeef5;
  border-left: 4px solid #2563eb;
  border-radius: 8px;
  padding: 18px 20px;
  cursor: pointer;
  transition: box-shadow .2s, transform .2s;
}
.kpi-main:hover { box-shadow: 0 4px 16px rgba(37, 99, 235, .12); transform: translateY(-1px); }
.kpi-main-head { display: flex; justify-content: space-between; align-items: baseline; }
.kpi-label { font-size: 13px; color: #909399; }
.kpi-hint { font-size: 12px; color: #c0c4cc; }
.kpi-main-body { display: flex; align-items: center; gap: 20px; margin-top: 14px; }
.ring {
  width: 96px;
  height: 96px;
  border-radius: 50%;
  flex: none;
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  background: conic-gradient(#16a34a calc(var(--p) * 1%), #eef2f7 0);
}
.ring::before { content: ''; position: absolute; inset: 9px; background: #fff; border-radius: 50%; }
.ring span { position: relative; font-size: 19px; font-weight: 700; color: #16a34a; }
.kpi-main-num { font-size: 26px; font-weight: 700; color: #303133; line-height: 1.1; }
.kpi-main-num em { font-style: normal; font-size: 14px; font-weight: 400; color: #909399; }
.kpi-main-desc { font-size: 12px; color: #909399; margin-top: 4px; }
.kpi-delta { font-size: 12px; margin-top: 6px; min-height: 16px; }

.kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 8px; }
.kpi {
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 12px 10px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  justify-content: center;
  transition: box-shadow .2s, transform .2s;
}
.kpi:hover { box-shadow: 0 4px 16px rgba(0, 0, 0, .06); transform: translateY(-1px); }
.kpi-value { font-size: 22px; font-weight: 700; margin-top: 6px; line-height: 1.1; }

/* 外出速览主卡：与出勤率主卡同高、同视觉权重，橙色主题 */
.kpi-outing {
  background: linear-gradient(135deg, #fffaf2 0%, #fff 60%);
  border: 1px solid #f3d9b1;
  border-left: 5px solid #e6a23c;
  border-radius: 8px;
  padding: 18px 20px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  transition: box-shadow .2s, transform .2s;
}
.kpi-outing:hover { box-shadow: 0 4px 18px rgba(230, 162, 60, .18); transform: translateY(-1px); }
.ko-title { font-size: 14px; font-weight: 600; color: #b45309; }
.ko-body { display: flex; align-items: baseline; gap: 16px; margin-top: 14px; }
.ko-num { font-size: 36px; font-weight: 700; color: #d97706; line-height: 1.1; }
.ko-num em { font-style: normal; font-size: 14px; font-weight: 400; color: #909399; margin-left: 4px; }
.ko-rate { font-size: 20px; font-weight: 600; color: #303133; }
.ko-rate span { display: block; font-size: 11px; font-weight: 400; color: #909399; }
.ko-meta { display: flex; flex-wrap: wrap; gap: 4px 14px; margin-top: 10px; font-size: 12px; color: #909399; }
.ko-meta b { color: #303133; font-weight: 600; }
.ko-bars { display: flex; align-items: flex-end; gap: 2px; height: 26px; margin-top: 10px; }
.ko-bars i { flex: 1; min-width: 2px; background: #f0b76a; border-radius: 1px 1px 0 0; }
.ko-link { margin-top: auto; padding-top: 8px; font-size: 12px; color: #d97706; font-weight: 600; }

/* 面板 */
.panel { border-radius: 8px; }
.panel-head { display: flex; justify-content: space-between; align-items: baseline; margin-bottom: 12px; }
.panel-title { font-size: 14px; font-weight: 600; color: #303133; }
.panel-sub { font-size: 12px; color: #909399; }

/* 部门分布 */
.dept-list { display: flex; flex-direction: column; gap: 10px; max-height: 240px; overflow: auto; }
.dept-item { cursor: pointer; padding: 4px 6px; border-radius: 4px; }
.dept-item:hover, .dept-item.active { background: #f5f7fa; }
.dept-line { display: flex; justify-content: space-between; font-size: 12px; color: #606266; margin-bottom: 4px; }
.dept-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 62%; }
.dept-num { color: #909399; flex: none; }
.dept-bar { height: 6px; background: #eef2f7; border-radius: 3px; overflow: hidden; }
.dept-bar i { display: block; height: 100%; border-radius: 3px; transition: width .3s; }

.pager { margin-top: 12px; display: flex; justify-content: flex-end; }
.pt-time { font-size: 11px; color: #909399; line-height: 16px; margin-top: 2px; }

@media (max-width: 1400px) {
  .kpi-row { grid-template-columns: 270px minmax(0, 1fr) 330px; }
  .ko-num { font-size: 32px; }
}
@media (max-width: 1100px) {
  .kpi-row { grid-template-columns: 1fr 1fr; }
  .kpi-grid { grid-column: 1 / -1; grid-row: 2; grid-template-columns: repeat(4, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .kpi-row { grid-template-columns: 1fr; }
  .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>

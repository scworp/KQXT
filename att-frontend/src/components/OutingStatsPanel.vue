<template>
  <div>
    <div class="os-filter">
      <el-date-picker v-model="query.range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width:250px" @change="loadData" />
      <el-select v-model="query.types" multiple collapse-tags collapse-tags-tooltip
        placeholder="统计类型" style="width:180px" @change="loadData">
        <el-option v-for="t in TYPE_OPTIONS" :key="t" :label="t" :value="t" />
      </el-select>
      <el-select v-model="query.department" clearable filterable placeholder="全部部门"
        style="width:180px" @change="loadData">
        <el-option v-for="d in departments" :key="d.id || d.name" :label="d.name" :value="d.name" />
      </el-select>
      <span class="os-label">月均 ≥</span>
      <el-select v-model="query.threshold" style="width:76px" @change="loadData">
        <el-option v-for="n in [2, 3, 5]" :key="n" :label="n + ' 次'" :value="n" />
      </el-select>
      <el-button type="primary" @click="loadData">查询</el-button>
      <el-button :loading="exporting" @click="exportExcel">导出 Excel</el-button>
      <span v-if="stats && stats.meta" class="os-muted">
        区间 {{ stats.meta.rangeDays }} 天 · 应出勤 {{ stats.overview.workdays }} 天 · 每日 {{ stats.overview.periodsPerDay }} 时段
      </span>
    </div>

    <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
      title="统计口径：按「人 + 日期 + 半天/时段」去重，上午、下午各计 1 次；外出率与人均月均按在职人员口径 = 在职人员外出时段数 ÷（在职人数 × 应出勤工作日 × 每日时段数），筛选部门时分母同步收窄；外出时段数/人天/排行含历史离职人员记录。 「经常外出」按月均折算次数判定。统计可见性与核销明细一致，沿用修正痕隐藏策略，个人排行仅授权账号可见。" />

    <div v-loading="loading">
      <div class="os-cards">
        <div class="os-card">
          <div class="os-card-label">外出时段数（半天）</div>
          <div class="os-card-value">{{ overview.outingSlots || 0 }}</div>
          <div class="os-card-sub">覆盖 {{ overview.outingPersonDays || 0 }} 个人天</div>
        </div>
        <div class="os-card">
          <div class="os-card-label">涉及人数</div>
          <div class="os-card-value">{{ overview.personCount || 0 }}</div>
          <div class="os-card-sub">高频 {{ overview.highFreqCount || 0 }} 人</div>
        </div>
        <div class="os-card">
          <div class="os-card-label">涉及部门</div>
          <div class="os-card-value">{{ overview.deptCount || 0 }}</div>
          <div class="os-card-sub">在职基数 {{ overview.activeHeadcount || 0 }} 人</div>
        </div>
        <div class="os-card">
          <div class="os-card-label">人均月均时段</div>
          <div class="os-card-value">{{ overview.avgMonthlyPerPerson || 0 }}</div>
          <div class="os-card-sub">日均 {{ overview.dailyAvg || 0 }} 时段</div>
        </div>
        <div class="os-card">
          <div class="os-card-label">整体外出率</div>
          <div class="os-card-value">{{ pct(overview.rate) }}</div>
          <div class="os-card-sub">类型：{{ typeSummary }}</div>
        </div>
      </div>

      <div v-if="trend.length" class="os-chart-wrap">
        <div class="os-section-title">按日外出时段数</div>
        <div ref="chartRef" class="os-chart" />
      </div>

      <div class="os-section">
        <div class="os-section-title">
          部门外出情况
          <span class="os-muted">点击部门名可筛选</span>
        </div>
        <el-table :data="deptRows" border stripe size="small" max-height="420"
          :default-sort="{ prop: 'outingSlots', order: 'descending' }">
          <el-table-column prop="department" label="部门" min-width="180">
            <template #default="{row}">
              <el-button type="primary" link size="small" @click="pickDept(row.department)">{{ row.department }}</el-button>
            </template>
          </el-table-column>
          <el-table-column prop="personCount" label="在职人数" width="90" sortable />
          <el-table-column prop="outingPersons" label="外出人数" width="90" sortable />
          <el-table-column prop="outingSlots" label="外出时段数" width="105" sortable />
          <el-table-column prop="outingPersonDays" label="外出人天" width="90" sortable />
          <el-table-column prop="avgPerPerson" label="人均时段" width="90" sortable />
          <el-table-column prop="monthlyAvg" label="月均时段" width="90" sortable />
          <el-table-column label="外出率" width="95" sortable prop="rate">
            <template #default="{row}">{{ pct(row.rate) }}</template>
          </el-table-column>
          <el-table-column prop="highFreqCount" label="高频人数" width="90" sortable />
          <el-table-column label="占比" width="90" sortable prop="share">
            <template #default="{row}">{{ pct(row.share) }}</template>
          </el-table-column>
        </el-table>
      </div>

      <div class="os-section">
        <div class="os-section-title">
          经常外出人员排行
          <span class="os-muted">按月均 ≥ {{ query.threshold }} 次标红；点击行可查看明细</span>
        </div>
        <el-alert v-if="!canSeePersons" type="warning" :closable="false" show-icon
          title="个人排行仅对持有「修正痕可见」权限的账号开放；当前账号仅可查看部门汇总。" />
        <el-table v-else :data="personRows" border stripe size="small" max-height="460"
          :default-sort="{ prop: 'outingSlots', order: 'descending' }"
          :row-class-name="rowClass" @row-click="drillPerson">
          <el-table-column prop="name" label="姓名" width="95" />
          <el-table-column prop="attNumber" label="考勤号" width="90" />
          <el-table-column prop="department" label="部门" min-width="150" show-overflow-tooltip />
          <el-table-column prop="outingSlots" label="外出时段数" width="105" sortable />
          <el-table-column prop="outingPersonDays" label="外出人天" width="90" sortable />
          <el-table-column prop="monthlyAvg" label="月均时段" width="90" sortable />
          <el-table-column label="外出率" width="95" sortable prop="rate">
            <template #default="{row}">{{ pct(row.rate) }}</template>
          </el-table-column>
          <el-table-column label="高频" width="75">
            <template #default="{row}">
              <el-tag v-if="row.highFreq" type="danger" size="small">是</el-tag>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column prop="lastDate" label="最近外出" width="110" />
          <el-table-column prop="mainReasons" label="主要事由" min-width="180" show-overflow-tooltip />
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onUnmounted, nextTick } from 'vue'
import { ElMessage } from 'element-plus'
import * as echarts from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import dayjs from 'dayjs'
import api from '../api'
import { hasPerm } from '../utils/perm'

echarts.use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])

const emit = defineEmits(['drill'])
const TYPE_OPTIONS = ['外出', '出差', '开会', '请假']
const canSeePersons = hasPerm('fix.mark.hide')

const query = reactive({
  range: [dayjs().subtract(29, 'day').format('YYYY-MM-DD'), dayjs().format('YYYY-MM-DD')],
  types: ['外出', '出差', '开会'],
  department: '',
  threshold: 3
})
const stats = ref(null)
const departments = ref([])
const loading = ref(false)
const exporting = ref(false)
const chartRef = ref(null)
let chart = null

const overview = computed(() => (stats.value && stats.value.overview) || {})
const deptRows = computed(() => (stats.value && stats.value.departments) || [])
const personRows = computed(() => (stats.value && stats.value.persons) || [])
const trend = computed(() => (stats.value && stats.value.trend) || [])
const typeSummary = computed(() => {
  const tc = overview.value.typeCounts || {}
  const parts = Object.entries(tc).map(([k, v]) => k + ' ' + v)
  return parts.length ? parts.join(' · ') : '暂无'
})

const params = () => ({
  startDate: query.range && query.range.length === 2 ? query.range[0] : undefined,
  endDate: query.range && query.range.length === 2 ? query.range[1] : undefined,
  types: query.types.join(','),
  department: query.department || undefined,
  threshold: query.threshold
})

const pct = (v) => (v == null ? '—' : (Number(v) * 100).toFixed(2) + '%')
const rowClass = ({ row }) => (row.highFreq ? 'os-high-row' : '')

const renderChart = async () => {
  await nextTick()
  if (!trend.value.length) {
    if (chart) { chart.dispose(); chart = null }
    return
  }
  if (!chart && chartRef.value) {
    chart = echarts.init(chartRef.value)
    window.addEventListener('resize', resizeChart)
  }
  if (chart) {
    chart.setOption({
      grid: { left: 42, right: 20, top: 20, bottom: 25 },
      tooltip: { trigger: 'axis' },
      xAxis: { type: 'category', data: trend.value.map(r => r.date.slice(5)), axisLabel: { interval: Math.max(0, Math.floor(trend.value.length / 10)), fontSize: 11 } },
      yAxis: { type: 'value', minInterval: 1 },
      series: [{
        type: 'line', name: '外出时段数', data: trend.value.map(r => r.slots), smooth: true, symbolSize: 5,
        lineStyle: { color: '#e6a23c' }, itemStyle: { color: '#e6a23c' },
        areaStyle: { color: 'rgba(230,162,60,0.10)' }
      }]
    }, true)
  }
}

const loadData = async () => {
  if (!query.types.length) { ElMessage.warning('请至少选择一种统计类型'); return }
  loading.value = true
  try {
    stats.value = await api.fix.outingStats(params())
    await renderChart()
  } catch (e) { /* 拦截器已提示 */ } finally { loading.value = false }
}

const exportExcel = async () => {
  exporting.value = true
  try {
    const p = params()
    const blob = await api.fix.outingStatsExport(p)
    // 参数/权限错误时后端返回 JSON（code/msg），不能当 xlsx 下载
    if (blob && blob.type && blob.type.includes('json')) {
      let msg = '导出失败'
      try { const r = JSON.parse(await blob.text()); msg = r.msg || msg } catch (e) { /* ignore */ }
      ElMessage.error(msg)
      return
    }
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    const start = p.startDate || dayjs().subtract(29, 'day').format('YYYY-MM-DD')
    const end = p.endDate || dayjs().format('YYYY-MM-DD')
    a.download = '外出频率统计_' + start + '_' + end + '.xlsx'
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
  } catch (e) { /* 拦截器已提示 */ } finally { exporting.value = false }
}

const pickDept = (name) => {
  query.department = name
  loadData()
}

const drillPerson = (row) => {
  emit('drill', { keyword: row.name || row.attNumber, range: query.range })
}

const resizeChart = () => chart && chart.resize()
const loadDepartments = async () => {
  try {
    const list = await api.department.list()
    departments.value = Array.isArray(list) ? list : []
  } catch (e) { departments.value = [] }
}

onMounted(async () => { await loadDepartments(); await loadData() })
onUnmounted(() => {
  window.removeEventListener('resize', resizeChart)
  if (chart) { chart.dispose(); chart = null }
})
</script>

<style scoped>
.os-filter { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 12px; }
.os-label { font-size: 12px; color: #606266; }
.os-muted { font-size: 12px; color: #909399; margin-left: 6px; }
.os-cards { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 10px; margin-bottom: 14px; }
.os-card { border: 1px solid #ebeef5; border-radius: 6px; padding: 12px 14px; background: #fafafa; }
.os-card-label { font-size: 12px; color: #909399; }
.os-card-value { font-size: 24px; font-weight: 600; color: #303133; line-height: 1.4; }
.os-card-sub { font-size: 11px; color: #909399; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.os-section-title { font-size: 14px; font-weight: 600; color: #303133; margin: 12px 0 8px; }
.os-chart-wrap { border: 1px solid #ebeef5; border-radius: 6px; padding: 6px 12px 12px; }
.os-chart { height: 200px; width: 100%; }
.os-section { margin-top: 8px; }
:deep(.os-high-row) { background: #fef0f0; }
@media (max-width: 1200px) { .os-cards { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
</style>

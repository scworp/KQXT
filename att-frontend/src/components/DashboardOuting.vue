<template>
  <el-card shadow="never" class="panel outing-panel" style="margin-top:16px">
    <div class="panel-head">
      <span class="panel-title">外出频率统计</span>
      <span class="panel-sub">近 30 天，截至 {{ anchorDate }} · 按「人 + 日期 + 半天/时段」去重</span>
    </div>

    <div class="do-toolbar">
      <el-select v-model="types" multiple collapse-tags collapse-tags-tooltip
        placeholder="统计类型" style="width:180px" @change="loadData">
        <el-option v-for="t in TYPE_OPTIONS" :key="t" :label="t" :value="t" />
      </el-select>
      <span class="do-label">月均 ≥</span>
      <el-select v-model="threshold" style="width:78px" @change="loadData">
        <el-option v-for="n in [2, 3, 5]" :key="n" :label="n + ' 次'" :value="n" />
      </el-select>
      <el-button size="small" :loading="loading" @click="loadData">刷新</el-button>
      <el-button size="small" :loading="exporting" @click="exportExcel">导出 Excel</el-button>
      <el-link type="primary" :underline="false" style="font-size:12px;margin-left:auto"
        @click="goFullStats">完整统计 →</el-link>
    </div>

    <div v-loading="loading">
      <div class="do-cards">
        <div class="do-card"><span class="do-card-label">外出时段数</span><b>{{ overview.outingSlots || 0 }}</b><small>{{ overview.outingPersonDays || 0 }} 人天</small></div>
        <div class="do-card"><span class="do-card-label">涉及人数</span><b>{{ overview.personCount || 0 }}</b><small>高频 {{ overview.highFreqCount || 0 }} 人</small></div>
        <div class="do-card"><span class="do-card-label">涉及部门</span><b>{{ overview.deptCount || 0 }}</b><small>在职 {{ overview.activeHeadcount || 0 }} 人</small></div>
        <div class="do-card"><span class="do-card-label">人均月均</span><b>{{ overview.avgMonthlyPerPerson || 0 }}</b><small>日均 {{ overview.dailyAvg || 0 }}</small></div>
        <div class="do-card"><span class="do-card-label">整体外出率</span><b>{{ pct(overview.rate) }}</b><small>{{ typeSummary }}</small></div>
      </div>

      <el-alert v-if="!hasData" type="info" :closable="false" show-icon style="margin:4px 0 12px"
        title="所选区间暂无外出/出差/开会核销数据；通过「请假/外出核销 → 导入外出/请假表」或「集体外出登记」录入后，此处将自动汇总。" />

      <div v-if="trendRows.length" class="do-trend">
        <div class="do-sub-title">近 30 天外出时段趋势<span class="do-muted">按外出发生日统计</span></div>
        <div class="do-trend-bars">
          <div v-for="t in trendRows" :key="t.date" class="do-trend-item" :title="`${t.date}：${t.slots} 时段 / ${t.persons} 人`">
            <i :style="{ height: Math.max(3, trendHeight(t.slots)) + '%' }"></i>
            <span>{{ t.date.slice(5) }}</span>
          </div>
        </div>
      </div>

      <el-row :gutter="16">
        <el-col :xs="24" :lg="12">
          <div class="do-sub-title">
            部门外出情况
            <span class="do-muted">按外出时段数排序 · 点击部门联动筛选</span>
          </div>
          <el-table v-if="deptRows.length" :data="deptRows" size="small" border max-height="420"
            :default-sort="{ prop: 'outingSlots', order: 'descending' }">
            <el-table-column label="部门" min-width="130" show-overflow-tooltip>
              <template #default="{row}">
                <el-button type="primary" link size="small" @click="pickDept(row.department)">{{ row.department }}</el-button>
              </template>
            </el-table-column>
            <el-table-column prop="outingSlots" label="时段数" width="74" sortable />
            <el-table-column prop="outingPersons" label="人数" width="68" sortable />
            <el-table-column prop="monthlyAvg" label="月均" width="68" sortable />
            <el-table-column label="外出率" width="84" sortable prop="rate">
              <template #default="{row}">{{ pct(row.rate) }}</template>
            </el-table-column>
            <el-table-column prop="highFreqCount" label="高频" width="62" sortable />
          </el-table>
          <el-empty v-else description="暂无部门外出数据" :image-size="56" />
        </el-col>

        <el-col :xs="24" :lg="12">
          <div class="do-sub-title">
            经常外出人员排行
            <span class="do-muted">月均 ≥ {{ threshold }} 次标红 · 点击查看明细</span>
          </div>
          <el-alert v-if="!canSeePersons" type="info" :closable="false" show-icon
            title="个人排行仅对持有「修正痕可见」权限的账号开放；当前账号仅可查看部门汇总。" />
          <el-table v-else-if="personRows.length" :data="personRows" size="small" border max-height="420"
            :default-sort="{ prop: 'outingSlots', order: 'descending' }"
            :row-class-name="rowClass" @row-click="drillPerson">
            <el-table-column prop="name" label="姓名" width="84" />
            <el-table-column prop="department" label="部门" min-width="120" show-overflow-tooltip />
            <el-table-column prop="outingSlots" label="时段数" width="74" sortable />
            <el-table-column prop="monthlyAvg" label="月均" width="68" sortable />
            <el-table-column label="高频" width="62">
              <template #default="{row}">
                <el-tag v-if="row.highFreq" type="danger" size="small">是</el-tag>
                <span v-else>—</span>
              </template>
            </el-table-column>
            <el-table-column prop="lastDate" label="最近外出" width="98" />
          </el-table>
          <el-empty v-else description="暂无高频外出人员" :image-size="56" />
        </el-col>
      </el-row>
    </div>
  </el-card>
</template>

<script setup>
import { ref, computed, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import dayjs from 'dayjs'
import api from '../api'
import { hasPerm } from '../utils/perm'

const props = defineProps({
  anchorDate: { type: String, default: '' },
  department: { type: String, default: '' }
})
const emit = defineEmits(['overview', 'stats', 'pick-dept', 'drill'])
const router = useRouter()

const TYPE_OPTIONS = ['外出', '出差', '开会', '请假']
const canSeePersons = hasPerm('fix.mark.hide')

const types = ref(['外出', '出差', '开会'])
const threshold = ref(3)
const stats = ref(null)
const loading = ref(false)
const exporting = ref(false)

const overview = computed(() => (stats.value && stats.value.overview) || {})
const deptRows = computed(() => (stats.value && stats.value.departments) || [])
const personRows = computed(() => (stats.value && stats.value.persons) || [])
const trendRows = computed(() => (stats.value && stats.value.trend) || [])
const trendMax = computed(() => Math.max(1, ...trendRows.value.map(t => Number(t.slots) || 0)))
const trendHeight = (slots) => Math.round((Number(slots) || 0) / trendMax.value * 100)
const hasData = computed(() => (overview.value.outingSlots || 0) > 0)
const dateRange = computed(() => {
  const end = props.anchorDate || dayjs().format('YYYY-MM-DD')
  return [dayjs(end).subtract(29, 'day').format('YYYY-MM-DD'), end]
})
const typeSummary = computed(() => {
  const tc = overview.value.typeCounts || {}
  const parts = Object.entries(tc).map(([k, v]) => k + ' ' + v)
  return parts.length ? parts.join(' · ') : '暂无'
})
const pct = (v) => (v == null ? '—' : (Number(v) * 100).toFixed(2) + '%')
const rowClass = ({ row }) => (row.highFreq ? 'do-high-row' : '')

const params = () => ({
  startDate: dateRange.value[0],
  endDate: dateRange.value[1],
  types: types.value.join(','),
  department: props.department || undefined,
  threshold: threshold.value
})

const loadData = async () => {
  if (!types.value.length) return
  loading.value = true
  try {
    stats.value = await api.fix.outingStats(params())
    emit('overview', overview.value)
    emit('stats', stats.value)
  } catch (e) { /* 拦截器已提示 */ } finally { loading.value = false }
}

const exportExcel = async () => {
  exporting.value = true
  try {
    const blob = await api.fix.outingStatsExport(params())
    // 参数/权限错误时后端按项目约定返回 JSON（code/msg），不能当 xlsx 下载
    if (blob && blob.type && blob.type.includes('json')) {
      let msg = '导出失败'
      try { const r = JSON.parse(await blob.text()); msg = r.msg || msg } catch (e) { /* ignore */ }
      ElMessage.error(msg)
      return
    }
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = '外出频率统计_' + dateRange.value[0] + '_' + dateRange.value[1] + '.xlsx'
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
  } catch (e) { /* 拦截器已提示 */ } finally { exporting.value = false }
}

const pickDept = (name) => emit('pick-dept', name)
const drillPerson = (row) => emit('drill', { keyword: row.name || row.attNumber, range: dateRange.value })
const goFullStats = () => router.push({ path: '/leaveoff', query: { tab: 'stats', range: dateRange.value.join(',') } })

watch(() => [props.anchorDate, props.department], () => loadData())
loadData()
</script>

<style scoped>
.outing-panel { border: 1px solid #f3d9b1; border-left: 5px solid #e6a23c; background: linear-gradient(180deg, #fffaf2 0%, #fff 180px); }
:deep(.outing-panel .panel-title) { font-size: 16px; color: #b45309; }
.do-toolbar { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin-bottom: 12px; }
.do-label { font-size: 12px; color: #606266; }
.do-muted { font-size: 12px; color: #909399; margin-left: 6px; font-weight: normal; }
.do-cards { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 10px; margin-bottom: 14px; }
.do-card { border: 1px solid #f0e2cc; border-radius: 6px; padding: 12px 14px; background: #fff; display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; }
.do-card-label { font-size: 13px; color: #909399; }
.do-card b { font-size: 24px; font-weight: 700; color: #d97706; }
.do-card small { font-size: 11px; color: #909399; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.do-sub-title { font-size: 14px; font-weight: 600; color: #303133; margin: 4px 0 8px; }
.do-trend { margin-bottom: 14px; }
.do-trend-bars { display: flex; align-items: flex-end; gap: 3px; height: 76px; padding-top: 4px; border-bottom: 1px solid #ebeef5; }
.do-trend-item { flex: 1; min-width: 0; height: 100%; display: flex; flex-direction: column; justify-content: flex-end; align-items: center; }
.do-trend-item i { display: block; width: 100%; max-width: 22px; background: #f0b76a; border-radius: 2px 2px 0 0; }
.do-trend-item span { font-size: 9px; color: #c0c4cc; margin-top: 2px; white-space: nowrap; }
:deep(.do-high-row) { background: #fef0f0; }
@media (max-width: 1100px) { .do-cards { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 640px) { .do-cards { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>

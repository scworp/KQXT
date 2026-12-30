<template>
  <el-card shadow="never">
    <el-tabs v-model="activeTab">
      <el-tab-pane label="核销明细" name="detail">
    <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
      <el-date-picker v-model="query.range" type="daterange" value-format="YYYY-MM-DD"
        start-placeholder="开始日期" end-placeholder="结束日期" style="width:260px" @change="loadData" />
      <el-input v-model="query.keyword" placeholder="姓名 / 考勤号" clearable style="width:180px"
        @keyup.enter="loadData" @clear="loadData" />
      <el-button type="primary" @click="loadData">查询</el-button>
      <el-button v-perm="'exception.fix'" type="primary" plain :loading="tplLoading" @click="downloadTemplate">下载模板</el-button>
      <el-button v-perm="'exception.fix'" type="warning" plain @click="panelRef && panelRef.openImport()">导入外出/请假表</el-button>
      <el-button v-perm="'exception.fix'" type="success" plain @click="panelRef && panelRef.openOutgoing()">集体外出登记</el-button>
      <span v-if="canFix" style="color:#909399;font-size:12px">核销记录来自人工修正，撤销会写入操作审计</span>
      <span v-else style="color:#909399;font-size:12px">已确认的请假、外出、开会、出差等出勤记录</span>
    </div>

    <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
      :title="canFix
        ? '「核销」即把缺卡/迟到的人工修正记录（请假、外出、开会、出差等）视为有效出勤。此处可查看所有核销记录并逐条撤销；导入外出/请假表与集体外出登记与「异常考勤」页共用同一入口。'
        : '此处可查看已确认的请假、外出、开会、出差等出勤记录，可按日期区间、姓名或考勤号查询核对。'" />

    <el-table :data="pagedRows" v-loading="loading" border stripe size="small" max-height="560">
      <el-table-column prop="attNumber" label="考勤号" width="90" />
      <el-table-column label="姓名" width="100">
        <template #default="{row}">{{ nameOf(row.attNumber) }}</template>
      </el-table-column>
      <el-table-column prop="date" label="日期" width="110" />
      <el-table-column label="统计点" width="90">
        <template #default="{row}">{{ pointText(row) }}</template>
      </el-table-column>
      <el-table-column prop="fixType" label="类型" width="80">
        <template #default="{row}">{{ row.fixType || '其他' }}</template>
      </el-table-column>
      <el-table-column prop="remark" label="原因" min-width="160" show-overflow-tooltip />
      <el-table-column :label="canFix ? '修正人' : '经办人'" width="100">
        <template #default="{row}">{{ row.fixUser || '-' }}</template>
      </el-table-column>
      <el-table-column :label="canFix ? '修正时间' : '经办时间'" width="150">
        <template #default="{row}">{{ fmtTime(row.fixTime) }}</template>
      </el-table-column>
      <el-table-column v-if="canFix" label="操作" width="90" fixed="right">
        <template #default="{row}">
          <el-button v-perm="'exception.fix'" type="danger" link size="small"
            @click="revoke(row)">撤销</el-button>
        </template>
      </el-table-column>
    </el-table>

    <div style="display:flex;justify-content:flex-end;margin-top:12px">
      <el-pagination background layout="total, sizes, prev, pager, next"
        :total="filtered.length" v-model:current-page="query.page" v-model:page-size="query.size"
        :page-sizes="[20, 50, 100]" />
    </div>
      </el-tab-pane>

      <el-tab-pane label="外出频率统计" name="stats" lazy>
        <OutingStatsPanel @drill="onDrill" />
      </el-tab-pane>
    </el-tabs>

    <!-- 导入表 + 集体外出：与异常页共用组件（仅持有考勤修正权限时挂载） -->
    <LeaveWriteOffPanel v-if="canFix" ref="panelRef" @done="loadData" />
  </el-card>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import api from '../api'
import LeaveWriteOffPanel from '../components/LeaveWriteOffPanel.vue'
import OutingStatsPanel from '../components/OutingStatsPanel.vue'
import { hasPerm } from '../utils/perm'

// 考勤修正权限（默认仅超管）：无此权限的账号只做查看核对，页面文案与列名不出现"修正/撤销"等超管功能痕迹
const canFix = hasPerm('exception.fix')
const route = useRoute()
const activeTab = ref('detail')

const query = reactive({
  range: [dayjs().subtract(29, 'day').format('YYYY-MM-DD'), dayjs().format('YYYY-MM-DD')],
  keyword: '', page: 1, size: 20
})

// 从外出统计下钻到核销明细
const onDrill = ({ keyword, range }) => {
  query.keyword = keyword || ''
  if (range && range.length === 2) query.range = range
  query.page = 1
  activeTab.value = 'detail'
}
const rows = ref([])
const personMap = ref({})
const loading = ref(false)
const panelRef = ref(null)
const tplLoading = ref(false)

// 下载外出/请假标准模板（带 Token，走 axios blob 响应）
const downloadTemplate = async () => {
  tplLoading.value = true
  try {
    const blob = await api.fix.template()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = '外出请假导入模板.xlsx'
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
  } catch (e) { /* 拦截器已提示 */ }
  finally { tplLoading.value = false }
}

const loadData = async () => {
  loading.value = true
  try {
    const s = query.range && query.range.length === 2 ? query.range[0] : null
    const e = query.range && query.range.length === 2 ? query.range[1] : null
    const list = await api.fix.list(s, e)
    rows.value = Array.isArray(list) ? list : (list || [])
  } catch (e) { /* 拦截器已提示 */ } finally { loading.value = false }
}

const loadPersons = async () => {
  try {
    const ps = await api.person.list() || []
    const m = {}
    for (const p of ps) m[p.attNumber] = p.name
    personMap.value = m
  } catch (e) { /* 无 person.view 权限时仅显示考勤号 */ }
}

const nameOf = (attNumber) => personMap.value[attNumber] || '—'

const filtered = computed(() => {
  const kw = (query.keyword || '').trim().toLowerCase()
  if (!kw) return rows.value
  return rows.value.filter(r =>
    String(r.attNumber || '').toLowerCase().includes(kw) ||
    (personMap.value[r.attNumber] || '').toLowerCase().includes(kw))
})

const pagedRows = computed(() => {
  const start = (query.page - 1) * query.size
  return filtered.value.slice(start, start + query.size)
})

const pointText = (row) => {
  const pn = row.periodNo || (row.period === 'morning' ? 1 : row.period === 'afternoon' ? 2 : '')
  const k = row.kind || (String(row.period || '').endsWith('*') ? '全时段' : '')
  const kText = k === 'IN' ? '签到' : k === 'OUT' ? '签退' : k || '-'
  return pn ? `时段${pn} ${kText}` : kText
}

const fmtTime = (t) => t ? String(t).replace('T', ' ').substring(0, 19) : ''

const revoke = async (row) => {
  const pn = row.periodNo || (row.period === 'morning' ? 1 : row.period === 'afternoon' ? 2 : null)
  if (!pn) { ElMessage.warning('该记录为旧格式，无法精确定位统计点，请在考勤记录页撤销'); return }
  const who = nameOf(row.attNumber)
  try {
    await ElMessageBox.confirm(
      `确认撤销 ${who}（${row.attNumber}）${row.date} ${pointText(row)} 的核销？撤销后该统计点恢复原判定，操作将写入审计。`,
      '撤销核销', { type: 'warning', confirmButtonText: '确认撤销', cancelButtonText: '取消' })
  } catch (e) { return }
  try {
    await api.fix.cancel(row.attNumber, row.date, pn, row.kind || '*')
    ElMessage.success('已撤销核销')
    loadData()
  } catch (e) { /* 拦截器已提示 */ }
}

onMounted(() => {
  // 支持从考勤看板外出统计带条件跳转（tab / keyword / range）
  const rq = route.query
  if (rq.tab === 'stats' || rq.tab === 'detail') activeTab.value = rq.tab
  if (rq.keyword) query.keyword = String(rq.keyword)
  if (rq.range && String(rq.range).split(',').length === 2) query.range = String(rq.range).split(',')
  loadPersons(); loadData()
})
</script>

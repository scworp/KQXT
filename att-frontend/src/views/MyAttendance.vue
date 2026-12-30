<template>
  <div v-if="notBound">
    <el-card shadow="never">
      <el-empty :description="notBoundText" />
    </el-card>
  </div>

  <div v-else>
    <el-card shadow="never">
      <div class="filter-bar my-filter">
        <span class="my-filter__label">查询区间</span>
        <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD"
          start-placeholder="开始日期" end-placeholder="结束日期" style="width:260px" />
        <el-button type="primary" @click="loadData">查询</el-button>
        <span class="my-filter__hint">默认近30天</span>
      </div>

      <div class="my-stats">
        <div class="my-stat">
          <span class="my-stat__label">有记录天数</span>
          <span class="my-stat__value">{{ dailyList.length }}</span>
        </div>
        <div class="my-stat">
          <span class="my-stat__label">迟到次数</span>
          <span class="my-stat__value is-late">{{ totals.late }}</span>
        </div>
        <div class="my-stat">
          <span class="my-stat__label">缺卡次数</span>
          <span class="my-stat__value is-missing">{{ totals.missing }}</span>
        </div>
      </div>

      <el-table :data="dailyList" border stripe size="small" v-loading="loading" max-height="360">
        <el-table-column prop="date" label="日期" width="136" align="center">
          <template #default="{row}">
            <span>{{ row.date }}</span>
            <el-tooltip v-if="row.exemptOnDay" :content="exemptTip(row)" placement="top">
              <el-tag size="small" type="info" effect="plain" style="margin-left:4px">免考勤</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="128" align="center">
          <template #header>
            <div class="my-th__name">{{ col.name }}</div>
            <div class="my-th__range">{{ fmtHM(col.start) }} - {{ fmtHM(col.end) }}</div>
          </template>
          <template #default="{row}">
            <template v-if="ptOf(row, col)">
              <el-tooltip :disabled="!ptOf(row, col).fixed && ptOf(row, col).status !== 'EXEMPT'"
                :content="ptOf(row, col).status === 'EXEMPT' ? exemptTip(row) : fixTip(ptOf(row, col))" placement="top">
                <el-tag :type="ptTag(ptOf(row, col).status)" size="small" :effect="ptOf(row, col).fixed ? 'plain' : 'light'">
                  {{ ptText(ptOf(row, col).status) }}{{ ptOf(row, col).fixed ? '·已修正' : '' }}
                </el-tag>
              </el-tooltip>
              <div class="pt-time">{{ ptOf(row, col).punchTime ? fmtHM2(ptOf(row, col).punchTime) : '' }}</div>
            </template>
            <span v-else style="color:#c0c4cc">-</span>
          </template>
        </el-table-column>
        <el-table-column prop="lateCount" label="迟到" width="64" align="center" />
        <el-table-column prop="missingCount" label="缺卡" width="64" align="center" />
        <el-table-column label="处置状态" width="100" align="center">
          <template #default="{row}">
            <el-tooltip v-if="row.handled === 1" :content="`${handleTypeText(row.handleType)}：${row.handleRemark || '无备注'}`">
              <el-tag type="success" size="small">已处置</el-tag>
            </el-tooltip>
            <el-tag v-else-if="row.abnormal" type="warning" size="small">待处置</el-tag>
            <span v-else>-</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="72" align="center">
          <template #default="{row}">
            <el-button size="small" link @click="openExplain(row)">解释</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never" class="my-records-card">
      <div class="my-section">
        <span class="my-section__title">我的打卡流水</span>
        <span class="my-section__meta">按查询区间筛选，最近 {{ records.length }} 条（最多 300 条）</span>
      </div>
      <el-table :data="records" border stripe size="small" v-loading="loading" max-height="360">
        <el-table-column prop="punchTime" label="打卡时间" min-width="170">
          <template #default="{row}">{{ fmtDateTime(row.punchTime) }}</template>
        </el-table-column>
        <el-table-column label="考勤动作" min-width="120">
          <template #default="{row}">{{ punchTypeText(row.punchType) }}</template>
        </el-table-column>
        <el-table-column label="机器号" min-width="100">
          <template #default="{row}">{{ row.machineNo || '-' }}</template>
        </el-table-column>
        <el-table-column label="来源" min-width="120">
          <template #default="{row}">
            <el-tag :type="row.source === 'EXEMPT' ? 'danger' : 'info'" size="small" effect="plain">
              {{ sourceText(row.source) }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 员工自助：不用问管理员，也能看到这一天的判定依据 -->
    <ExplainDialog v-model="explainVisible" :row="explainRow" />
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import api from '../api'
import dayjs from 'dayjs'
import ExplainDialog from '../components/ExplainDialog.vue'

const explainVisible = ref(false)
const explainRow = ref(null)
const openExplain = (row) => {
  explainRow.value = row
  explainVisible.value = true
}

const loading = ref(false)
const dailyList = ref([])
const records = ref([])
const pointCols = ref([])
// 账号未关联考勤号时直接展示说明，避免请求报「未关联人员」的红色提示
const user = (() => {
  try { return JSON.parse(localStorage.getItem('att_user') || '{}') } catch (e) { return {} }
})()
const notBound = !user.attNumber
const notBoundText = user.role === 'ADMIN'
  ? '管理员账号无需关联考勤号，本页用于员工自助查询个人考勤。如需查看某人的考勤，请到「考勤记录 / 日汇总」页面。'
  : '当前账号未关联考勤人员，无法自助查询。请联系管理员在「用户管理」中为该账号关联考勤号码。'
const range = ref([dayjs().subtract(29, 'day').format('YYYY-MM-DD'), dayjs().format('YYYY-MM-DD')])

const ptText = (s) => ({ NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }[s] || s || '-')
const ptTag = (s) => ({ NORMAL: 'success', LATE: 'warning', MISSING: 'info', REST: 'info', PENDING: 'info', EXEMPT: 'info' }[s] || 'info')
const fixTip = (pt) => pt.fixType || pt.fixRemark
  ? `修正：${pt.fixType || '其他'}${pt.fixRemark ? '，原因：' + pt.fixRemark : ''}${pt.fixUser ? '（' + pt.fixUser + '）' : ''}`
  : ''
const exemptTip = (row) => {
  const range = row.exemptRange || '长期（不限起止日期）'
  const reason = row.exemptReason ? `；说明：${row.exemptReason}` : ''
  return `免考勤（${range}），不参与打卡考核${reason}`
}
const punchTypeText = (s) => ({ MORNING_IN: '上午签到', MORNING_OUT: '上午下班', AFTERNOON_IN: '下午签到', AFTERNOON_OUT: '下午下班' }[s] || s || '-')
const sourceText = (s) => ({ DEVICE: '设备', EXEMPT: '视同出勤', AUTO: '自动(历史)', MANUAL: '手动导入', SUPPLEMENT: '补卡', ZK_API: '外部考勤' }[s] || (s ? s : '-'))
const handleTypeText = (t) => ({ CORRECT: '补卡', EXEMPT: '免责', CONFIRM: '确认异常' }[t] || t || '处置')
const colKey = (c) => `${c.periodNo}_${c.kind}`
const ptOf = (row, col) => (row._pm || {})[colKey(col)]
const fmtHM = (t) => t ? String(t).substring(0, 5) : ''
const fmtHM2 = (t) => t ? String(t).replace('T', ' ').substring(11, 19) : ''
const fmtDateTime = (t) => t ? String(t).replace('T', ' ') : '-'

const totals = computed(() => ({
  late: dailyList.value.reduce((a, d) => a + (d.lateCount || 0), 0),
  missing: dailyList.value.reduce((a, d) => a + (d.missingCount || 0), 0)
}))

const loadData = async () => {
  loading.value = true
  try {
    const [s, e] = range.value || []
    const rows = await api.my.daily(s, e)
    dailyList.value = rows.map(r => {
      const pm = {}
      for (const p of (r.points || [])) pm[`${p.periodNo}_${p.kind}`] = p
      return { ...r, _pm: pm }
    })
    records.value = await api.my.records(s, e)
  } finally { loading.value = false }
}

const loadPointColumns = async () => {
  try { pointCols.value = await api.status.points() } catch (e) { pointCols.value = [] }
}

onMounted(async () => {
  if (notBound) return
  await loadPointColumns()
  await loadData()
})
</script>

<style scoped>
.my-filter {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.my-filter__label { font-weight: 600; }
.my-filter__hint { color: #909399; font-size: 12px; }

/* 统计条：三项紧凑排一行（替代三张厚重小卡），数字与标签同一基线 */
.my-stats {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 12px;
}
.my-stat {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 14px;
  background: #f8fafc;
  border: 1px solid #eef1f5;
  border-radius: 8px;
}
.my-stat__label { font-size: 13px; color: #909399; white-space: nowrap; }
.my-stat__value {
  font-size: 22px;
  font-weight: 700;
  line-height: 1.25;
  color: #303133;
  font-variant-numeric: tabular-nums;
}
.my-stat__value.is-late { color: #ea580c; }
.my-stat__value.is-missing { color: #dc2626; }

.my-th__name { font-weight: 600; }
.my-th__range { margin-top: 2px; font-size: 11px; font-weight: normal; color: #909399; line-height: 1.4; }
.pt-time { margin-top: 2px; font-size: 11px; line-height: 16px; color: #909399; }

.my-records-card { margin-top: 12px; }
.my-section { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; margin-bottom: 8px; }
.my-section__title { font-size: 14px; font-weight: 600; }
.my-section__meta { font-size: 12px; color: #909399; }

/* 手机端：三块仍为一行三列，块内「标签在上、数字在下」，字数再多也不挤 */
@media (max-width: 640px) {
  .my-stats { gap: 8px; }
  .my-stat { flex-direction: column; align-items: flex-start; gap: 2px; padding: 8px 10px; }
  .my-stat__label { font-size: 12px; }
  .my-stat__value { font-size: 20px; }
}
</style>
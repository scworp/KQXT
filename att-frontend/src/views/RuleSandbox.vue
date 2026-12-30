<template>
  <div class="sandbox-page">
    <el-alert type="info" :closable="false" show-icon style="margin-bottom:14px"
      title="规则沙盘 · 试算不落库">
      <div style="font-size:12px;line-height:1.7">
        用假设打卡时刻试跑当前规则与候选规则，看看「迟到宽限改成 10 分钟」会怎样。
        试算只改内存里的参数，<b>不会保存规则、不会改打卡记录、不写审计日志</b>；确认后再去「考勤规则」页正式修改。
      </div>
    </el-alert>

    <el-card shadow="never" style="margin-bottom:14px">
      <el-form :model="query" label-position="top" size="small">
        <el-row :gutter="12">
          <el-col :xs="24" :sm="10">
            <el-form-item label="试算人员">
              <el-select v-model="query.attNumber" filterable remote clearable reserve-keyword
                :remote-method="searchPersons" :loading="personLoading"
                placeholder="输入姓名或考勤号搜索" style="width:100%">
                <el-option v-for="o in personOptions" :key="o.value" :label="o.label" :value="o.value" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :xs="14" :sm="6">
            <el-form-item label="试算日期">
              <el-date-picker v-model="query.date" type="date" value-format="YYYY-MM-DD"
                placeholder="选择日期" style="width:100%" />
            </el-form-item>
          </el-col>
          <el-col :xs="10" :sm="8">
            <el-form-item label="&nbsp;">
              <el-button type="primary" :loading="loadingCtx" style="width:100%" @click="loadContext">
                载入当天规则
              </el-button>
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <div v-if="context" class="ctx-line">
        已载入：<b>{{ context.personName }}</b>（{{ context.attNumber }}）
        <span v-if="context.department">· {{ context.department }}</span>
        · 当前规则：<b>{{ context.rule ? context.rule.ruleName : '无生效规则' }}</b>
        <span v-if="context.rule && context.rule.version"> v{{ context.rule.version }}</span>
        · 当天真实打卡 {{ context.actualCount }} 笔
        <el-tag v-if="context.holiday" size="small" type="info" style="margin-left:6px">休息日</el-tag>
      </div>
    </el-card>

    <el-row :gutter="14" v-if="context">
      <el-col :xs="24" :lg="11">
        <el-card shadow="never" class="config-card">
          <template #header>
            <div class="card-header">
              <span>① 假设打卡</span>
              <el-button link type="primary" size="small" @click="clearPunches">清空</el-button>
            </div>
          </template>

          <div class="punch-line">
            <el-time-picker v-model="punchInput" format="HH:mm" value-format="HH:mm:ss"
              placeholder="如 09:08" size="small" style="width:150px" />
            <el-button size="small" @click="addPunch">加入</el-button>
            <el-checkbox v-model="useActual" size="small" style="margin-left:8px">
              叠加当天真实打卡（{{ context.actualCount }} 笔）
            </el-checkbox>
          </div>
          <div class="punch-tags">
            <el-tag v-for="(p, i) in punches" :key="p + i" closable size="small"
              @close="punches.splice(i, 1)">{{ hhmm(p) }}</el-tag>
            <span v-if="!punches.length && !useActual" class="hint">至少加一个时刻，或勾选真实打卡</span>
          </div>
          <div v-if="useActual && context.actualPunches.length" class="hint" style="margin-top:8px">
            真实卡：{{ context.actualPunches.map(hhmm).join('、') }}
          </div>

          <el-divider content-position="left">② 候选规则参数</el-divider>
          <div class="param-line">
            <span class="param-label">规则名</span>
            <el-input v-model="candidateRule.ruleName" size="small" placeholder="沙盘规则（未落库）"
              style="max-width:260px" />
          </div>
          <div class="preset-line">
            <span class="hint">快捷：</span>
            <el-button size="small" @click="applyGrace(0)">宽限 0</el-button>
            <el-button size="small" @click="applyGrace(5)">宽限 5</el-button>
            <el-button size="small" @click="applyGrace(10)">宽限 10</el-button>
            <el-button size="small" @click="resetCandidate">还原当前规则</el-button>
          </div>

          <div v-for="(p, i) in periods" :key="i" class="period-card">
            <div class="period-head">
              <el-input v-model="p.periodName" size="small" style="width:120px" placeholder="时段名" />
              <el-switch v-model="p.noJudge" :active-value="1" :inactive-value="0" size="small"
                active-text="免打卡" style="margin-left:8px" />
              <div style="flex:1"></div>
              <el-button v-if="periods.length > 1" link type="danger" size="small"
                @click="periods.splice(i, 1)">删除</el-button>
            </div>
            <el-row :gutter="8" style="margin-top:8px">
              <el-col :xs="12" :sm="6">
                <div class="field-label">签到起</div>
                <el-time-picker v-model="p.inStart" format="HH:mm" value-format="HH:mm:ss"
                  size="small" style="width:100%" :disabled="p.noJudge === 1" />
              </el-col>
              <el-col :xs="12" :sm="6">
                <div class="field-label">签到止（迟到线）</div>
                <el-time-picker v-model="p.inEnd" format="HH:mm" value-format="HH:mm:ss"
                  size="small" style="width:100%" :disabled="p.noJudge === 1" />
              </el-col>
              <el-col :xs="12" :sm="6">
                <div class="field-label">签退起</div>
                <el-time-picker v-model="p.outStart" format="HH:mm" value-format="HH:mm:ss"
                  size="small" style="width:100%" :disabled="p.noJudge === 1" />
              </el-col>
              <el-col :xs="12" :sm="6">
                <div class="field-label">签退止</div>
                <el-time-picker v-model="p.outEnd" format="HH:mm" value-format="HH:mm:ss"
                  size="small" style="width:100%" :disabled="p.noJudge === 1" />
              </el-col>
            </el-row>
            <el-row :gutter="8" style="margin-top:8px">
              <el-col :xs="12" :sm="6">
                <div class="field-label">迟到宽限（分钟）</div>
                <el-input-number v-model="p.lateGraceMin" :min="0" :max="240" :step="5" size="small"
                  controls-position="right" style="width:100%" />
              </el-col>
              <el-col :xs="12" :sm="6">
                <div class="field-label">补匹配上限（分钟）</div>
                <el-select v-model="p.lateMatchMaxMin" size="small" clearable style="width:100%"
                  placeholder="120（默认）">
                  <el-option v-for="m in matchOptions" :key="m" :label="m + ' 分钟'" :value="m" />
                </el-select>
              </el-col>
            </el-row>
          </div>
          <el-button size="small" style="margin-top:8px" @click="addPeriod">+ 添加时段（最多 2 个）</el-button>

          <div style="margin-top:16px">
            <el-button type="primary" :loading="simulating" style="width:100%" @click="simulate">
              开始试算（只读）
            </el-button>
          </div>
        </el-card>
      </el-col>

      <el-col :xs="24" :lg="13">
        <div v-if="!result" class="empty-result">
          <el-empty description="设置假设打卡与候选参数后，点「开始试算」" :image-size="90" />
        </div>
        <template v-else>
          <el-card shadow="never" style="margin-bottom:14px">
            <template #header>
              <div class="card-header">
                <span>③ 试算结果</span>
                <el-button link type="primary" size="small" @click="explainVisible = true">查看判定解释</el-button>
              </div>
            </template>

            <el-alert v-if="context.holiday" type="info" :closable="false" style="margin-bottom:12px"
              title="该日为休息日：两侧都判 REST，宽限等参数不会改变结果" />
            <el-alert v-else-if="!result.changes.length" type="success" :closable="false"
              style="margin-bottom:12px" title="当前规则与候选规则的判定结果一致" />
            <el-alert v-else type="warning" :closable="false" style="margin-bottom:12px"
              :title="`有 ${result.changes.length} 个统计点会变化，详见下方明细`" />

            <el-row :gutter="10">
              <el-col v-for="side in sides" :key="side.key" :xs="24" :sm="12">
                <div class="result-block">
                  <div class="result-title">
                    <span>{{ side.title }}</span>
                    <el-tag :type="statusTag(summaryOf(side.row))" size="small">
                      {{ summaryOf(side.row) }}
                    </el-tag>
                  </div>
                  <div class="result-meta">
                    规则：{{ side.row.ruleName || '无生效规则' }}
                    <span v-if="side.row.ruleVersion"> v{{ side.row.ruleVersion }}</span>
                  </div>
                  <el-table :data="side.row.points || []" border size="small" class="result-table">
                    <el-table-column label="统计点" prop="name" min-width="92" />
                    <el-table-column label="窗口" min-width="112">
                      <template #default="{ row }">{{ hhmm(row.start) }}–{{ hhmm(row.end) }}</template>
                    </el-table-column>
                    <el-table-column label="打卡" width="66">
                      <template #default="{ row }">{{ hhmm(row.punchTime) }}</template>
                    </el-table-column>
                    <el-table-column label="状态" width="76">
                      <template #default="{ row }">
                        <el-tag :type="statusTag(row.status)" size="small">{{ statusText(row.status) }}</el-tag>
                      </template>
                    </el-table-column>
                    <el-table-column label="迟到分" width="68">
                      <template #default="{ row }">{{ row.lateMinutes || 0 }}</template>
                    </el-table-column>
                    <el-table-column label="判定依据" min-width="220">
                      <template #default="{ row }"><span class="reason">{{ row.reason }}</span></template>
                    </el-table-column>
                  </el-table>
                  <div class="result-foot">
                    迟到 {{ side.row.lateCount || 0 }} 次 · 缺卡 {{ side.row.missingCount || 0 }} 次
                    · 迟到合计 {{ side.row.lateMinutes || 0 }} 分钟
                    · 在岗 {{ side.row.workMinutes || 0 }} 分钟
                  </div>
                </div>
              </el-col>
            </el-row>
          </el-card>

          <el-card v-if="result.changes.length" shadow="never">
            <template #header>变化明细</template>
            <el-table :data="result.changes" border size="small">
              <el-table-column prop="point" label="统计点" min-width="100" />
              <el-table-column label="当前规则" min-width="170">
                <template #default="{ row }">
                  {{ row.from }} <span v-if="row.fromLateMinutes">（迟到 {{ row.fromLateMinutes }} 分）</span>
                </template>
              </el-table-column>
              <el-table-column label="沙盘规则" min-width="170">
                <template #default="{ row }">
                  {{ row.to }} <span v-if="row.toLateMinutes">（迟到 {{ row.toLateMinutes }} 分）</span>
                </template>
              </el-table-column>
              <el-table-column prop="reason" label="沙盘口径" min-width="260" />
            </el-table>
          </el-card>
        </template>
      </el-col>
    </el-row>

    <ExplainDialog v-model="explainVisible" :row="result ? result.after : null" />
  </div>
</template>

<script setup>
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import dayjs from 'dayjs'
import api from '../api'
import ExplainDialog from '../components/ExplainDialog.vue'

const query = ref({ attNumber: '', date: dayjs().format('YYYY-MM-DD') })
const personOptions = ref([])
const personLoading = ref(false)
const loadingCtx = ref(false)
const simulating = ref(false)
const context = ref(null)
const candidateRule = ref({ ruleName: '沙盘规则（未落库）' })
const periods = ref([])
const punches = ref([])
const punchInput = ref(null)
const useActual = ref(false)
const result = ref(null)
const explainVisible = ref(false)

const matchOptions = [0, 30, 60, 90, 120, 180, 240, 360, 720]

const sides = computed(() => (result.value ? [
  { key: 'before', title: '当前规则（基线）', row: result.value.before },
  { key: 'after', title: '候选规则（沙盘）', row: result.value.after }
] : []))

const hhmm = (v) => {
  if (!v) return '—'
  const s = String(v).replace('T', ' ')
  return s.length > 10 ? s.slice(11, 16) : s.slice(0, 5)
}
const statusText = (s) => ({
  NORMAL: '正常', LATE: '迟到', MISSING: '缺卡',
  REST: '休息', PENDING: '待打卡'
}[s] || s)
const statusTag = (s) => ({
  NORMAL: 'success', LATE: 'danger', MISSING: 'warning',
  REST: 'info', PENDING: 'info'
}[s] || 'info')
const summaryOf = (row) => {
  if (!row) return '—'
  if (row.holiday) return '休息'
  if (row.lateCount) return '迟到'
  if (row.missingCount) return '缺卡'
  return '正常'
}

const searchPersons = async (keyword) => {
  if (!keyword) return
  personLoading.value = true
  try {
    const list = await api.rule.scopePersons({ keyword })
    const exists = new Set(personOptions.value.map(o => o.value))
    personOptions.value = [...personOptions.value, ...list.filter(o => !exists.has(o.value))]
  } finally {
    personLoading.value = false
  }
}

const applyContext = (ctx) => {
  context.value = ctx
  periods.value = (ctx.periods && ctx.periods.length)
    ? ctx.periods.map(p => ({ ...p }))
    : [{ periodName: '上午', inStart: '08:00:00', inEnd: '09:00:00', outStart: null,
      outEnd: null, noJudge: 0, lateGraceMin: 0, lateMatchMaxMin: null }]
  candidateRule.value = {
    ...(ctx.rule || {}),
    id: null,
    ruleName: ctx.rule ? ctx.rule.ruleName + '（沙盘副本）' : '沙盘规则（未落库）'
  }
  punches.value = []
  punchInput.value = null
  useActual.value = false
  result.value = null
}

const loadContext = async () => {
  if (!query.value.attNumber || !query.value.date) {
    ElMessage.warning('请先选择人员与日期'); return
  }
  loadingCtx.value = true
  try {
    applyContext(await api.rule.sandboxContext(query.value.attNumber, query.value.date))
  } finally {
    loadingCtx.value = false
  }
}

const resetCandidate = () => { if (context.value) applyContext(context.value) }
const applyGrace = (min) => { periods.value.forEach(p => { p.lateGraceMin = min }) }
const clearPunches = () => { punches.value = []; punchInput.value = null }
const addPunch = () => {
  if (!punchInput.value) { ElMessage.warning('请先选择打卡时刻'); return }
  const v = String(punchInput.value).slice(0, 8)
  if (!punches.value.includes(v)) punches.value.push(v)
  punches.value.sort()
  punchInput.value = null
}
const addPeriod = () => {
  if (periods.value.length >= 2) { ElMessage.warning('当前判定模型最多支持 2 个时段'); return }
  periods.value.push({
    periodName: '时段' + (periods.value.length + 1), inStart: null, inEnd: null,
    outStart: null, outEnd: null, noJudge: 0, lateGraceMin: 0, lateMatchMaxMin: null
  })
}

const simulate = async () => {
  if (!context.value) { ElMessage.warning('请先载入当天规则'); return }
  if (!punches.value.length && !useActual.value) {
    ElMessage.warning('请至少添加一个假设打卡时刻，或勾选叠加真实打卡'); return
  }
  if (!periods.value.length) { ElMessage.warning('候选规则至少要有一个时段'); return }
  simulating.value = true
  try {
    result.value = await api.rule.sandboxSimulate({
      attNumber: query.value.attNumber,
      date: query.value.date,
      punches: punches.value,
      useActual: useActual.value,
      candidateRule: { ...candidateRule.value, id: null },
      candidatePeriods: periods.value.map((p, i) => ({ ...p, id: null, ruleId: null, periodNo: i + 1 }))
    })
    ElMessage.success('试算完成，未写入任何数据')
  } finally {
    simulating.value = false
  }
}
</script>

<style scoped>
.ctx-line { margin-top:10px; font-size:12px; color:var(--el-text-color-regular); line-height:1.7; }
.card-header { display:flex; align-items:center; justify-content:space-between; font-weight:600; }
.punch-line { display:flex; align-items:center; flex-wrap:wrap; gap:8px; }
.punch-tags { display:flex; align-items:center; flex-wrap:wrap; gap:6px; margin-top:10px; min-height:24px; }
.param-line { display:flex; align-items:center; gap:10px; margin-bottom:10px; }
.param-label { font-size:12px; color:var(--el-text-color-regular); white-space:nowrap; }
.preset-line { display:flex; align-items:center; flex-wrap:wrap; gap:6px; margin-bottom:12px; }
.period-card { border:1px solid var(--el-border-color-lighter); border-radius:8px; padding:10px; margin-bottom:10px; }
.period-head { display:flex; align-items:center; }
.field-label { font-size:11px; color:var(--el-text-color-secondary); margin-bottom:4px; }
.hint { font-size:11px; color:var(--el-text-color-secondary); }
.empty-result { border:1px dashed var(--el-border-color); border-radius:8px; padding:32px 8px; background:var(--el-fill-color-blank); }
.result-block { border:1px solid var(--el-border-color-lighter); border-radius:8px; padding:10px; height:100%; background:var(--el-fill-color-blank); }
.result-title { display:flex; align-items:center; justify-content:space-between; font-weight:600; font-size:13px; margin-bottom:6px; }
.result-meta { font-size:11px; color:var(--el-text-color-secondary); margin-bottom:8px; }
.result-table { font-size:11px; }
.result-foot { margin-top:8px; font-size:11px; color:var(--el-text-color-regular); }
.reason { font-size:11px; line-height:1.6; color:var(--el-text-color-regular); }
</style>

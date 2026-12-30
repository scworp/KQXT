<template>
  <el-card shadow="never" class="wl-page">
    <div class="wl-head">
      <div>
        <span class="wl-title">白名单管理</span>
        <span class="wl-sub">有同步数据才生成 · 与真实打卡同批次出现</span>
      </div>
      <el-button link type="primary" size="small" @click="showHelp = !showHelp">
        {{ showHelp ? '收起机制说明' : '机制说明' }}
      </el-button>
    </div>

    <el-collapse-transition>
      <el-alert v-show="showHelp" type="info" :closable="false" class="wl-help">
        <div class="wl-help__line">1. 仅当外部同步、设备推送或手动导入产生新的真实打卡后，白名单才生成对应时段的视同出勤卡（约 2 秒防抖 + 5 分钟补齐）；当天无新同步数据不凭空生成。</div>
        <div class="wl-help__line">2. 23:30 日终兜底仅在当天已有真实同步数据时执行；手动「生成打卡」只补已结束的签到时段，且只能生成今天及以前。</div>
        <div class="wl-help__line">3. 随机打卡时间范围可在下方「随机时间范围设置」中自定义，<b>必须落在当前生效打卡规则的签到/签退窗内</b>；条目级随机窗口可单独覆盖，留空则使用全局设置。</div>
      </el-alert>
    </el-collapse-transition>

    <div class="wl-toolbar">
      <div class="wl-toolbar__left">
        <el-button v-perm="'whitelist.edit'" type="primary" @click="openDialog()">新增白名单</el-button>
        <el-button v-perm="'whitelist.edit'" @click="openWindowDialog">随机时间范围设置</el-button>
      </div>
      <div class="wl-toolbar__right">
        <span class="wl-label">生成日期</span>
        <el-date-picker v-model="genStart" type="date" value-format="YYYY-MM-DD" placeholder="开始日期" style="width:142px" :disabled-date="disableFuture" />
        <span class="wl-sep">至</span>
        <el-date-picker v-model="genEnd" type="date" value-format="YYYY-MM-DD" placeholder="结束日期" style="width:142px" :disabled-date="disableFuture" />
        <el-button @click="setToday">今天</el-button>
        <el-button @click="setThisMonth">本月</el-button>
        <el-button v-perm="'whitelist.edit'" type="success" @click="runAll" :loading="running" :disabled="!genStart || !genEnd">生成打卡</el-button>
      </div>
    </div>

    <!-- 随机时间范围概览：规则允许范围与实际生效范围一目了然 -->
    <div class="wl-window-bar">
      <div class="wl-window-bar__head">
        <span class="wl-window-bar__title">随机打卡时间范围</span>
        <span class="wl-window-bar__rule">依据规则：{{ windowInfo.ruleName || '加载中…' }}</span>
        <el-button v-perm="'whitelist.edit'" link type="primary" size="small" @click="openWindowDialog">调整范围</el-button>
      </div>
      <div class="wl-window-grid">
        <div v-for="s in windowInfo.slots" :key="s.slot" class="wl-window-chip"
          :class="{ 'is-off': !s.configurable, 'is-custom': s.configured, 'is-warn': s.outOfRange }">
          <span class="wl-window-chip__label">{{ s.label }}</span>
          <span class="wl-window-chip__time">{{ s.configurable ? `${s.start} ~ ${s.end}` : '规则未配窗' }}</span>
          <span class="wl-window-chip__bound">{{ !s.configurable ? '不生成该时段卡' : (s.outOfRange ? `超出规则 ${s.allowedStart}~${s.allowedEnd}，生成时自动截断` : `规则 ${s.allowedStart}~${s.allowedEnd}`) }}</span>
        </div>
      </div>
    </div>

    <el-table :data="tableData" border stripe size="small" v-loading="loading" class="wl-table">
      <el-table-column prop="personName" label="姓名" width="100" />
      <el-table-column prop="attNumber" label="考勤号码" width="100" />
      <el-table-column label="覆盖时段" min-width="90">
        <template #default="{row}">{{ coverText(row.coverPeriod) }}</template>
      </el-table-column>
      <el-table-column label="随机窗口" min-width="170">
        <template #default="{row}">
          <el-tooltip v-if="row.randomStart && row.randomEnd" placement="top"
            content="条目级自定义偏好窗：优先于全局设置，与各时段规则窗取交集后生效；起止须成对填写">
            <span class="wl-custom-tag">{{ row.randomStart }} ~ {{ row.randomEnd }} <em>自定义</em></span>
          </el-tooltip>
          <span v-else class="wl-muted">跟随全局范围</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="80">
        <template #default="{row}">
          <el-tag :type="row.enabled === 1 ? 'success' : 'info'" size="small">{{ row.enabled === 1 ? '启用' : '停用' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" min-width="240" class-name="wl-ops">
        <template #default="{row}">
          <el-button v-perm="'whitelist.edit'" link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
          <el-button v-perm="'whitelist.edit'" link :type="row.enabled === 1 ? 'warning' : 'success'" size="small" @click="toggle(row)">{{ row.enabled === 1 ? '停用' : '启用' }}</el-button>
          <el-button v-perm="'whitelist.edit'" link type="primary" size="small" @click="runOne(row)">本人生成</el-button>
          <el-button v-perm="'whitelist.edit'" link type="danger" size="small" @click="del(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 白名单条目编辑 -->
    <el-dialog v-model="dialogVisible" :title="form.id ? '编辑白名单' : '新增白名单'" width="500px">
      <el-form :model="form" label-width="92px">
        <el-form-item label="人员">
          <el-select v-model="form.personId" filterable placeholder="选择人员" style="width:100%" @change="onPersonChange">
            <el-option v-for="p in persons" :key="p.id" :label="p.name + ' (' + p.attNumber + ')'" :value="p.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="覆盖时段">
          <el-select v-model="form.coverPeriod" style="width:100%">
            <el-option label="全天（上午+下午）" value="ALL" />
            <el-option label="仅上午" value="MORNING" />
            <el-option label="仅下午" value="AFTERNOON" />
          </el-select>
        </el-form-item>
        <el-form-item label="自定义随机窗">
          <div style="display:flex;align-items:center;gap:8px;width:100%">
            <el-time-picker v-model="form.randomStart" format="HH:mm" value-format="HH:mm:ss" placeholder="起（可留空）" style="flex:1" />
            <span>~</span>
            <el-time-picker v-model="form.randomEnd" format="HH:mm" value-format="HH:mm:ss" placeholder="止（可留空）" style="flex:1" />
          </div>
        </el-form-item>
        <div class="wl-dialog-tip">
          留空即使用页面上方「随机打卡时间范围」的全局设置（已按打卡规则约束）。自定义窗为统一偏好窗，与各时段规则窗取交集后生效；起止须同时填写且起早于止。
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 全局随机时间范围设置（受打卡规则硬约束） -->
    <el-dialog v-model="windowDialogVisible" title="白名单随机打卡时间范围设置" width="640px">
      <el-alert type="info" :closable="false" class="wl-win-alert">
        所有时段必须落在当前生效规则「{{ windowInfo.ruleName }}」的签到/签退窗内，超出范围无法保存；留空表示恢复该时段默认窗。规则未配置签退窗的时段不生成下班卡，也无需设置。
      </el-alert>
      <div class="wl-win-list">
        <div v-for="s in winForm" :key="s.slot" class="wl-win-row" :class="{ 'is-off': !s.configurable }">
          <span class="wl-win-row__label">{{ s.label }}</span>
          <span class="wl-win-row__bound">{{ s.configurable ? `规则 ${s.allowedStart} ~ ${s.allowedEnd}` : '规则未配该窗' }}</span>
          <template v-if="s.configurable">
            <el-time-picker v-model="s.start" format="HH:mm" value-format="HH:mm" placeholder="起" style="width:106px" />
            <span class="wl-sep">~</span>
            <el-time-picker v-model="s.end" format="HH:mm" value-format="HH:mm" placeholder="止" style="width:106px" />
            <el-button link type="primary" size="small" @click="resetSlot(s)">恢复默认</el-button>
          </template>
          <span v-else class="wl-win-row__off">规则未配该窗，不生成</span>
        </div>
      </div>
      <template #footer>
        <el-button @click="windowDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingWindows" @click="saveWindows">保存设置</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'
import dayjs from 'dayjs'

const loading = ref(false)
const running = ref(false)
const savingWindows = ref(false)
const showHelp = ref(false)
const tableData = ref([])
const persons = ref([])
const dialogVisible = ref(false)
const windowDialogVisible = ref(false)
const genStart = ref(dayjs().format('YYYY-MM-DD'))
const genEnd = ref(dayjs().format('YYYY-MM-DD'))
const windowInfo = reactive({ ruleId: null, ruleName: '', slots: [] })
const winForm = ref([])
const form = reactive({ id: null, personId: null, personName: '', attNumber: '', coverPeriod: 'ALL', randomStart: null, randomEnd: null, enabled: 1 })

const setToday = () => {
  genStart.value = dayjs().format('YYYY-MM-DD')
  genEnd.value = dayjs().format('YYYY-MM-DD')
}
const setThisMonth = () => {
  genStart.value = dayjs().startOf('month').format('YYYY-MM-DD')
  genEnd.value = dayjs().format('YYYY-MM-DD')
}
const disableFuture = (d) => d.getTime() > Date.now()
const coverText = (c) => ({ ALL: '全天', MORNING: '上午', AFTERNOON: '下午' }[c] || c)

const loadWindows = async () => {
  const res = await api.whitelist.randomWindows()
  windowInfo.ruleId = res.ruleId
  windowInfo.ruleName = res.ruleName
  windowInfo.slots = res.slots || []
}

const loadData = async () => {
  loading.value = true
  try {
    const [list] = await Promise.all([api.whitelist.list(), loadWindows()])
    tableData.value = list
    if (hasPerm('person.view')) persons.value = await api.person.list()
  } finally { loading.value = false }
}

const openWindowDialog = async () => {
  await loadWindows()
  winForm.value = windowInfo.slots.map(s => ({
    slot: s.slot, label: s.label, configurable: s.configurable,
    allowedStart: s.allowedStart, allowedEnd: s.allowedEnd,
    defaultStart: s.defaultStart, defaultEnd: s.defaultEnd,
    start: s.configurable ? s.start : null, end: s.configurable ? s.end : null
  }))
  windowDialogVisible.value = true
}

const resetSlot = (s) => { s.start = s.defaultStart; s.end = s.defaultEnd }

const saveWindows = async () => {
  const body = {}
  for (const s of winForm.value) {
    if (!s.configurable) continue
    if (Boolean(s.start) !== Boolean(s.end)) {
      ElMessage.warning(`${s.label}：起止时间须同时填写，或同时留空恢复默认`)
      return
    }
    if (!s.start) { body[s.slot] = ''; continue }
    if (s.start >= s.end) { ElMessage.warning(`${s.label}：开始时间必须早于结束时间`); return }
    if (s.start < s.allowedStart || s.end > s.allowedEnd) {
      ElMessage.warning(`${s.label}须在打卡规则 ${s.allowedStart} ~ ${s.allowedEnd} 内`)
      return
    }
    body[s.slot] = `${s.start}-${s.end}`
  }
  savingWindows.value = true
  try {
    const res = await api.whitelist.saveRandomWindows(body)
    windowInfo.ruleId = res.ruleId
    windowInfo.ruleName = res.ruleName
    windowInfo.slots = res.slots || []
    ElMessage.success('随机时间范围已保存')
    windowDialogVisible.value = false
  } finally { savingWindows.value = false }
}

const onPersonChange = (id) => {
  const p = persons.value.find(x => x.id === id)
  if (p) { form.personName = p.name; form.attNumber = p.attNumber }
}

const openDialog = (row) => {
  if (row) Object.assign(form, row)
  else Object.assign(form, { id: null, personId: null, personName: '', attNumber: '', coverPeriod: 'ALL', randomStart: null, randomEnd: null, enabled: 1 })
  dialogVisible.value = true
}

const save = async () => {
  if (!form.personId) { ElMessage.warning('请选择人员'); return }
  if (Boolean(form.randomStart) !== Boolean(form.randomEnd)) {
    ElMessage.warning('自定义随机窗起止须同时填写，或同时留空'); return
  }
  if (form.randomStart && form.randomStart >= form.randomEnd) {
    ElMessage.warning('自定义随机窗起必须早于止'); return
  }
  if (form.id) await api.whitelist.update(form)
  else await api.whitelist.save(form)
  ElMessage.success('保存成功')
  dialogVisible.value = false
  loadData()
}

const toggle = async (row) => {
  await api.whitelist.toggle(row.id, row.enabled === 1 ? 0 : 1)
  ElMessage.success('状态已更新')
  loadData()
}

const del = async (row) => {
  await ElMessageBox.confirm('确认删除该白名单？', '提示', { type: 'warning' })
  await api.whitelist.delete(row.id)
  ElMessage.success('已删除')
  loadData()
}

const runAll = async () => {
  if (!genStart.value || !genEnd.value) return
  if (genStart.value > genEnd.value) { ElMessage.warning('开始日期不能晚于结束日期'); return }
  running.value = true
  try {
    const res = await api.whitelist.runRange(genStart.value, genEnd.value, null)
    showRunResult(res)
  } finally { running.value = false }
}

const runOne = async (row) => {
  if (!genStart.value || !genEnd.value) { ElMessage.warning('请先选择生成日期范围'); return }
  const res = await api.whitelist.runRange(genStart.value, genEnd.value, row.id)
  showRunResult(res)
}

const showRunResult = (res) => {
  const range = res.startDate === res.endDate ? res.startDate : `${res.startDate} ~ ${res.endDate}`
  const noOutTip = res.noOutWindow > 0
    ? `，另有 ${res.noOutWindow} 个时段规则未配签退窗，按判定口径不生成下班卡` : ''
  const inactiveTip = res.inactive > 0
    ? `；有 ${res.inactive} 个白名单条目对应的人员已离职或停用，已跳过（建议停用该条目）` : ''
  const exemptTip = res.exempt > 0
    ? `；有 ${res.exempt} 个白名单条目对应的人员已设置免考勤，已跳过（免考勤与白名单互斥，建议停用该条目）` : ''
  const skipTip = inactiveTip + exemptTip
  const pendingTip = '（未到时间的时段由同步触发或 23:30 条件兜底补生成）'
  let msg
  if (res.days !== undefined) {
    if (res.workdays === 0) {
      msg = `${range} 全部为休息日，未生成打卡`
    } else {
      msg = `${range}（${res.workdays}个工作日，跳过休息日${res.holidayDays}天）：生成 ${res.created} 条` +
        (res.skipped > 0 ? `，已有打卡跳过 ${res.skipped} 条` : '') +
        (res.overwritten > 0 ? `，覆盖异常卡（迟到）${res.overwritten} 条` : '') +
        (res.pending > 0 ? `，${res.pending} 个时段未到时间已跳过${pendingTip}` : '') +
        noOutTip + skipTip
    }
  } else {
    if (res.holiday) { msg = '所选日期为休息日，不生成打卡' }
    else {
      msg = `已生成 ${res.created} 条打卡记录` +
        (res.skipped > 0 ? `（${res.skipped} 个时段已有打卡，跳过）` : '') +
        (res.overwritten > 0 ? `，覆盖异常卡（迟到）${res.overwritten} 条` : '') +
        (res.pending > 0 ? `（${res.pending} 个时段未到时间已跳过${pendingTip}）` : '') +
        noOutTip + skipTip
    }
  }
  ElMessage.success(msg)
}

onMounted(loadData)
</script>

<style scoped>
.wl-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.wl-title { font-size: 16px; font-weight: 600; color: var(--el-text-color-primary); }
.wl-sub { margin-left: 10px; font-size: 12px; color: var(--el-text-color-secondary); }
.wl-help { margin-bottom: 14px; }
.wl-help__line { line-height: 1.8; font-size: 12px; }

.wl-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.wl-toolbar__left, .wl-toolbar__right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.wl-label { font-size: 13px; color: var(--el-text-color-regular); }
.wl-sep { color: var(--el-text-color-placeholder); }

.wl-window-bar { border: 1px solid var(--el-border-color-lighter); border-radius: 6px; background: var(--el-fill-color-lighter); padding: 12px 14px; margin-bottom: 14px; }
.wl-window-bar__head { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; }
.wl-window-bar__title { font-size: 13px; font-weight: 600; }
.wl-window-bar__rule { font-size: 12px; color: var(--el-text-color-secondary); flex: 1; }
.wl-window-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); gap: 8px; }
.wl-window-chip { display: flex; flex-direction: column; gap: 2px; padding: 8px 10px; border-radius: 4px; background: var(--el-bg-color); border: 1px solid var(--el-border-color-lighter); }
.wl-window-chip.is-custom { border-left: 3px solid var(--el-color-primary); }
.wl-window-chip.is-warn { border-left: 3px solid var(--el-color-warning); }
.wl-window-chip.is-off { opacity: .6; }
.wl-window-chip__label { font-size: 12px; color: var(--el-text-color-secondary); }
.wl-window-chip__time { font-size: 13px; font-weight: 600; color: var(--el-text-color-primary); }
.wl-window-chip__bound { font-size: 11px; color: var(--el-text-color-placeholder); }

.wl-ops :deep(.el-button + .el-button) { margin-left: 10px; }
.wl-custom-tag em { font-style: normal; font-size: 11px; color: var(--el-color-primary); margin-left: 4px; }
.wl-muted { color: var(--el-text-color-secondary); }
.wl-dialog-tip { font-size: 12px; color: var(--el-text-color-secondary); line-height: 1.7; padding: 0 0 4px 92px; }
.wl-win-alert { margin-bottom: 12px; }
.wl-win-list { display: flex; flex-direction: column; gap: 8px; }
.wl-win-row { display: flex; align-items: center; gap: 10px; padding: 8px 10px; border: 1px solid var(--el-border-color-lighter); border-radius: 4px; }
.wl-win-row.is-off { background: var(--el-fill-color-lighter); opacity: .75; }
.wl-win-row__label { width: 68px; flex: none; font-weight: 600; font-size: 13px; }
.wl-win-row__bound { flex: 1; font-size: 12px; color: var(--el-text-color-secondary); }
.wl-win-row__off { font-size: 12px; color: var(--el-text-color-placeholder); }
</style>

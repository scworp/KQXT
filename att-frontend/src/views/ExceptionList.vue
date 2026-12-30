<template>
  <el-card shadow="never">
    <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
      <el-date-picker v-model="query.date" type="date" value-format="YYYY-MM-DD" :shortcuts="dateShortcuts" @change="loadData" style="width:160px" />
      <el-select v-model="query.department" placeholder="部门" clearable filterable style="width:180px" @change="loadData">
        <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
      </el-select>
      <el-select v-model="query.status" placeholder="异常类型" clearable style="width:120px" @change="loadData">
        <el-option label="迟到" value="LATE" />
        <el-option label="缺卡" value="MISSING" />
      </el-select>
      <el-select v-model="query.handled" placeholder="处置状态" style="width:110px" @change="loadData">
        <el-option label="待处置" :value="0" />
        <el-option label="已处置" :value="1" />
        <el-option label="全部" value="" />
      </el-select>
      <el-button type="primary" @click="loadData">查询</el-button>
      <el-button v-perm="'exception.view'" type="success" @click="exportVisible = true" :disabled="!query.date">导出Excel</el-button>
      <el-button v-perm="'exception.fix'" type="warning" plain @click="leavePanelRef && leavePanelRef.openImport()">导入外出/请假表</el-button>
      <el-button v-perm="'exception.fix'" type="success" plain @click="leavePanelRef && leavePanelRef.openOutgoing()">集体外出登记</el-button>
      <el-button v-perm="'daily.handle'" type="primary" :disabled="!selected.length"
        @click="openBatch">
        批量处置{{ selected.length ? '（' + selected.length + '）' : '' }}
      </el-button>
      <span style="color:#909399;font-size:12px">实时计算，无需手动生成</span>
    </div>
    <FilterChips :items="exceptionFilterChips" />
    <el-table ref="tableRef" :data="tableData" border stripe size="small" v-loading="loading"
      @selection-change="onSelChange">
      <el-table-column type="selection" width="44" fixed />
      <el-table-column prop="personName" label="姓名" width="90" fixed />
      <el-table-column prop="attNumber" label="考勤号码" width="90" />
      <el-table-column prop="department" min-width="130" show-overflow-tooltip>
        <template #header>
          <span>部门</span>
          <el-tooltip placement="top" content="按人员「当前所属部门」统计；考勤记录页显示的是打卡当时的部门，员工调岗后两处可能不同">
            <el-icon style="margin-left:2px;vertical-align:-2px;color:#909399"><QuestionFilled /></el-icon>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="date" label="日期" width="105" />
      <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="128">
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
      <el-table-column label="处置" width="100">
        <template #default="{row}">
          <el-tooltip v-if="row.handled === 1" :content="`${handleTypeText(row.handleType)}：${row.handleRemark || '无备注'}（${fmtDateTime(row.handleTime)}）`">
            <el-tag type="success" size="small">已处置</el-tag>
          </el-tooltip>
          <el-tag v-else type="warning" size="small">待处置</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="135" fixed="right">
        <template #default="{row}">
          <el-button v-perm="'daily.handle'" v-if="row.handled !== 1" size="small" type="primary" link @click="openHandle(row)">处置</el-button>
          <el-button v-perm="'daily.handle'" v-else size="small" type="warning" link @click="unhandleRow(row)">撤销</el-button>
          <el-button size="small" link @click="openExplain(row)">解释</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="暂无符合条件的异常记录" />
      </template>
    </el-table>
    <el-pagination style="margin-top:16px;justify-content:flex-end;display:flex"
      v-model:current-page="query.page" :page-size="query.size" :total="total"
      layout="total, prev, pager, next" @current-change="loadData" />

    <el-dialog v-model="handleVisible" title="异常处置" width="560px">
      <div v-if="handleRow" style="margin-bottom:12px;color:#606266;font-size:13px">
        {{ handleRow.personName }}（{{ handleRow.attNumber }}） {{ handleRow.date }}
        <span v-if="handleRow.ruleName" style="margin-left:8px;color:#909399">
          规则：{{ handleRow.ruleName }}<template v-if="handleRow.ruleVersion != null"> v{{ handleRow.ruleVersion }}</template>
        </span>
      </div>
      <el-alert v-if="handleHint" type="info" :closable="false" :title="handleHint"
        style="margin-bottom:12px;font-size:12px;line-height:1.7" />
      <el-form label-width="80px">
        <el-form-item label="处置方式">
          <el-radio-group v-model="handleForm.type">
            <el-radio value="CORRECT">补卡</el-radio>
            <el-radio value="EXEMPT">免责</el-radio>
            <el-radio value="CONFIRM">确认异常</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="修正统计点" v-if="handleForm.type !== 'CONFIRM'">
          <el-checkbox-group v-model="handleSelected">
            <el-checkbox v-for="pt in abnormalPoints" :key="ptKey(pt)" :value="ptKey(pt)">
              {{ pt.name }}（{{ ptText(pt.status) }}{{ pt.punchTime ? ' ' + fmtHM2(pt.punchTime) : '' }}）
              <span class="pt-basis">{{ basisText(pt) }}</span>
            </el-checkbox>
          </el-checkbox-group>
          <div style="color:#909399;font-size:12px;width:100%">勾选的统计点将记为正常</div>
        </el-form-item>
        <el-form-item label="原因备注">
          <div class="reason-presets">
            <el-button v-for="t in reasonPresets" :key="t" size="small" plain
              @click="handleForm.remark = t">{{ t }}</el-button>
          </div>
          <el-input v-model="handleForm.remark" type="textarea" :rows="2" placeholder="如：设备故障漏打卡，已核实" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="handleVisible = false">取消</el-button>
        <el-button type="primary" @click="submitHandle">提交</el-button>
      </template>
    </el-dialog>

    <!-- 批量处置：对选中的每个人天执行同一处置方式 -->
    <el-dialog v-model="batchVisible" title="批量处置异常" width="600px">
      <el-alert type="info" :closable="false" style="margin-bottom:14px;font-size:12px;line-height:1.7"
        :title="`已选 ${batchRows.length} 条记录。将把每条记录里的全部异常统计点按下方方式统一处置；已处置过的记录会自动跳过。`" />
      <el-alert v-if="batchHasNoPunch" type="warning" :closable="false" style="margin-bottom:12px;font-size:12px;line-height:1.7"
        title="其中存在「当天完全没有打卡」的记录：这类更像请假/外出，批量「补卡」会造出打卡记录。建议先单独按「免责」处置，其余再批量补卡。" />
      <el-form label-width="80px">
        <el-form-item label="处置方式">
          <el-radio-group v-model="batchForm.type">
            <el-radio value="CORRECT">补卡</el-radio>
            <el-radio value="EXEMPT">免责</el-radio>
            <el-radio value="CONFIRM">确认异常</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="原因备注">
          <div class="reason-presets">
            <el-button v-for="t in reasonPresets" :key="t" size="small" plain
              @click="batchForm.remark = t">{{ t }}</el-button>
          </div>
          <el-input v-model="batchForm.remark" type="textarea" :rows="2"
            placeholder="如：9月设备故障漏打卡，已核实补录" />
        </el-form-item>
        <el-form-item label="处置对象">
          <div style="max-height:180px;overflow:auto;font-size:12px;line-height:1.9;color:#606266">
            <div v-for="(r, i) in batchRows" :key="i">
              {{ r.personName }}（{{ r.attNumber }}）{{ r.date }}
              <span style="color:#909399">
                — {{ (r.points || []).filter(p => isAbnormal(p.status)).map(p => ptText(p.status)).join('、') || '无异常点' }}
              </span>
            </div>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="batchVisible = false">取消</el-button>
        <el-button type="primary" :loading="batchSubmitting" @click="submitBatch">确认处置</el-button>
      </template>
    </el-dialog>

    <ExportDialog v-model="exportVisible" title="导出异常考勤"
      :scope-text="exportScopeText" :show-range="true"
      :default-start="query.date" :default-end="query.date" :on-confirm="doExport" />

    <!-- 请假/外出核销：导入表 + 集体外出登记，与「请假/外出核销」菜单共用同一组件 -->
    <LeaveWriteOffPanel ref="leavePanelRef" :default-date="query.date" @done="loadData" />

    <!-- 判定解释：把这一天的迟到/缺卡怎么算出来的，写成能直接发给员工的话 -->
    <ExplainDialog v-model="explainVisible" :row="explainRow" />
  </el-card>
</template>

<script setup>
import { ref, reactive, computed, onMounted, nextTick } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'
import { usePageList } from '../composables/usePageList'
import dayjs from 'dayjs'
import ExportDialog from '../components/ExportDialog.vue'
import ExplainDialog from '../components/ExplainDialog.vue'
import FilterChips from '../components/FilterChips.vue'
import LeaveWriteOffPanel from '../components/LeaveWriteOffPanel.vue'

// 请假/外出核销面板（导入表 + 集体外出登记），与核销菜单页共用
const leavePanelRef = ref(null)

const route = useRoute()
const departments = ref([])
const pointCols = ref([])
const query = reactive({ page: 1, size: 20, date: dayjs().format('YYYY-MM-DD'), department: '', status: '', handled: 0 })
const exceptionFilterChips = computed(() => {
  const items = []
  if (query.date) items.push({ label: '日期', value: query.date })
  if (query.department) items.push({ label: '部门', value: query.department })
  if (query.status) items.push({ label: '异常类型', value: ({ LATE: '迟到', MISSING: '缺卡' }[query.status] || query.status) })
  if (query.handled === 0) items.push({ label: '处置状态', value: '待处置', type: 'warning' })
  else if (query.handled === 1) items.push({ label: '处置状态', value: '已处置' })
  else items.push({ label: '处置状态', value: '全部' })
  return items
})

// 分页/加载/错误处理统一走 composable；统计点按 periodNo_kind 建索引表供表格列直接取用
const { loading, rows: tableData, total, load } = usePageList(
  query,
  () => api.daily.page({ ...query, handled: query.handled === '' ? undefined : query.handled }),
  {
    transform: (res) => (res.records || []).map(r => {
      const pm = {}
      for (const p of (r.points || [])) pm[`${p.periodNo}_${p.kind}`] = p
      return { ...r, _pm: pm }
    }),
    // 次要下拉：无 person.view 权限不发请求（防 403 弹窗）
    onLoaded: async () => { if (hasPerm('person.view')) departments.value = await api.person.departments() }
  })
// 未选日期不发请求（日汇总按天取数，空日期会全表扫）
// 处置/撤销后整表重载：保留滚动位置，避免连着处置几个人时每次都被弹回表格顶部
let savedScroll = 0
const loadData = () => {
  if (!query.date) return
  savedScroll = window.scrollY || 0
  return load().finally(() => nextTick(() => window.scrollTo(0, savedScroll)))
}

// 按钮可见性一律由 v-perm 按权限点判定（exception.fix / daily.handle 互不覆盖）

const dateShortcuts = [
  { text: '今天', value: () => new Date() },
  { text: '昨天', value: () => dayjs().subtract(1, 'day').toDate() },
  { text: '7天前', value: () => dayjs().subtract(7, 'day').toDate() }
]

const ptText = (s) => ({ NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }[s] || s || '-')
const ptTag = (s) => ({ NORMAL: 'success', LATE: 'warning', MISSING: 'info', REST: 'info', PENDING: 'info', EXEMPT: 'info' }[s] || 'info')
const isAbnormal = (s) => ['LATE', 'MISSING'].includes(s)
const handleTypeText = (t) => ({ CORRECT: '补卡', EXEMPT: '免责', CONFIRM: '确认异常' }[t] || t || '处置')
const colKey = (c) => `${c.periodNo}_${c.kind}`
const ptKey = (p) => `${p.periodNo}_${p.kind}`
const ptOf = (row, col) => (row._pm || {})[colKey(col)]
const fmtHM = (t) => t ? String(t).substring(0, 5) : ''
const fmtHM2 = (t) => t ? String(t).replace('T', ' ').substring(11, 19) : ''
const fmtDateTime = (t) => t ? String(t).replace('T', ' ') : ''

// 处置弹窗
const handleVisible = ref(false)
const handleRow = ref(null)
const abnormalPoints = ref([])
const handleSelected = ref([])
const handleForm = reactive({ type: 'CORRECT', remark: '' })
const handleHint = ref('')

// 高频备注一键填入，避免每次手打（也会让审计里的原因更统一、可统计）
const reasonPresets = [
  '设备故障漏打卡，已核实',
  '外出/出差未刷卡，已核实',
  '请假已审批',
  '忘带卡，已核实',
  '班次调整，已确认'
]

/**
 * 处置建议：按异常形态给出默认方式与勾选范围。
 * 原实现一律「补卡 + 全选」，会把真实迟到也改成正常、把全天缺勤造出一条假打卡；
 * 这里只做建议，管理员随时可以改，最终仍以人的确认为准。
 */
const suggestFor = (row) => {
  const pts = (row.points || []).filter(p => isAbnormal(p.status))
  const missing = pts.filter(p => p.status === 'MISSING')
  const late = pts.filter(p => p.status === 'LATE')
  const punched = (row.points || []).some(p => p.punched ?? !!p.punchTime)
  if (!pts.length) {
    return { type: 'CONFIRM', selected: [], hint: '该天已无异常统计点，选「确认异常」即可关闭。' }
  }
  if (!punched) {
    return {
      type: 'EXEMPT', selected: pts.map(ptKey),
      hint: `当天没有任何打卡（缺卡 ${missing.length} 个点）：更像请假/外出/停工，默认「免责」；确属到岗未刷卡再改「补卡」。`
    }
  }
  if (missing.length && late.length) {
    return {
      type: 'CORRECT', selected: missing.map(ptKey),
      hint: `迟到 ${late.length} 个点属真实迟到，已保留不勾选；仅对缺卡点补卡。若迟到有审批依据，请手动勾选对应点。`
    }
  }
  if (missing.length) {
    return {
      type: 'CORRECT', selected: missing.map(ptKey),
      hint: '部分时段有打卡、部分缺卡：默认只对缺卡点补卡，其余状态不受影响。'
    }
  }
  return {
    type: 'CONFIRM', selected: [],
    hint: '只有迟到、没有缺卡：默认「确认异常」；已审批的迟到可改「免责」并勾选该点。'
  }
}

// 判定依据：把窗口与超出分钟数摆在勾选项旁边，处置时不用再回忆规则
const basisText = (pt) => {
  const win = pt.start || pt.end ? `窗口 ${fmtHM(pt.start)}–${fmtHM(pt.end)}` : ''
  if (pt.status === 'LATE' && pt.lateMinutes != null) return `${win}，超出 ${pt.lateMinutes} 分钟`
  return win
}

const openHandle = (row) => {
  handleRow.value = row
  abnormalPoints.value = (row.points || []).filter(p => isAbnormal(p.status))
  const s = suggestFor(row)
  handleSelected.value = s.selected
  handleHint.value = s.hint
  Object.assign(handleForm, { type: s.type, remark: '' })
  handleVisible.value = true
}

const submitHandle = async () => {
  if (handleForm.type !== 'CONFIRM' && !handleSelected.value.length) {
    ElMessage.warning('请勾选要修正的统计点，或改为"确认异常"')
    return
  }
  const points = handleSelected.value.map(k => {
    const [periodNo, kind] = k.split('_')
    return { periodNo: Number(periodNo), kind }
  })
  await api.daily.handle({
    attNumber: handleRow.value.attNumber,
    date: handleRow.value.date,
    type: handleForm.type,
    remark: handleForm.remark,
    points: handleForm.type === 'CONFIRM' ? [] : points
  })
  ElMessage.success('处置成功')
  handleVisible.value = false
  loadData()
}

/**
 * 撤销处置：恢复待处置并回滚本次处置写入的修正（后端按 handle_ref 精确删除）。
 * 撤销原因可选，但会写进操作审计——误处置通常伴随"谁改的、为什么"的追责场景。
 */
const unhandleRow = async (row) => {
  let reason = ''
  try {
    const { value } = await ElMessageBox.prompt(
      `将撤销 ${row.personName}（${row.attNumber}）${row.date} 的处置：` +
      `${handleTypeText(row.handleType)}${row.handleRemark ? '（' + row.handleRemark + '）' : ''}。\n` +
      '补卡/免责写入的修正记录会一并回滚，记录恢复为待处置，之后可重新处置。',
      '撤销处置',
      {
        type: 'warning', confirmButtonText: '确认撤销', cancelButtonText: '取消',
        inputPlaceholder: '撤销原因（可选，写入操作审计）', inputValue: '', inputValidator: () => true
      })
    reason = value || ''
  } catch (e) { return }
  try {
    const r = await api.daily.unhandle({ id: row.id, attNumber: row.attNumber, date: row.date, remark: reason })
    ElMessage.success(r && r.revertedFixes ? `已撤销，回滚修正 ${r.revertedFixes} 条` : '已撤销处置')
    if (r && r.legacy) {
      ElMessage.warning('该处置早于本次升级，修正记录未能自动回滚，请在「考勤记录」页撤销对应修正', { duration: 6000 })
    }
  } catch (e) { /* 拦截器已提示 */ }
  loadData()
}

// —— 批量处置 ——
// 逐行调用与单条处置完全相同的接口，保证口径一致（不另开批量接口，避免两套判定逻辑）。
// 某行失败不影响其余行，最终汇总成功/失败条数；请求带 silent，避免失败时弹窗刷屏。
const tableRef = ref(null)
const selected = ref([])
const batchVisible = ref(false)
const batchSubmitting = ref(false)
const batchForm = reactive({ type: 'CORRECT', remark: '' })
const batchRows = computed(() => selected.value.filter(r => r.handled !== 1))
// 批量处置的已知陷阱：全天无卡的记录用「补卡」会造出假打卡
const batchHasNoPunch = computed(() =>
  batchRows.value.some(r => !(r.points || []).some(p => p.punched ?? !!p.punchTime)))

// ---- 判定解释 ----
const explainVisible = ref(false)
const explainRow = ref(null)
const openExplain = (row) => {
  explainRow.value = row
  explainVisible.value = true
}

const onSelChange = (rows) => { selected.value = rows }

const openBatch = () => {
  if (!selected.value.length) { ElMessage.warning('请先勾选要处置的记录'); return }
  if (!batchRows.value.length) { ElMessage.warning('勾选的记录都已处置，无需重复操作'); return }
  Object.assign(batchForm, { type: 'CORRECT', remark: '' })
  batchVisible.value = true
}

const submitBatch = async () => {
  const rows = batchRows.value
  if (!rows.length) return
  batchSubmitting.value = true
  let ok = 0
  const fails = []
  for (const r of rows) {
    const points = (r.points || []).filter(p => isAbnormal(p.status))
      .map(p => ({ periodNo: p.periodNo, kind: p.kind }))
    if (batchForm.type !== 'CONFIRM' && !points.length) {
      fails.push(`${r.personName} ${r.date}：没有可修正的异常统计点`)
      continue
    }
    try {
      await api.daily.handle({
        attNumber: r.attNumber,
        date: r.date,
        type: batchForm.type,
        remark: batchForm.remark,
        points: batchForm.type === 'CONFIRM' ? [] : points
      }, { silent: true })
      ok++
    } catch (e) {
      fails.push(`${r.personName} ${r.date}：${(e && (e.msg || e.message)) || '处置失败'}`)
    }
  }
  batchSubmitting.value = false
  batchVisible.value = false
  if (fails.length === 0) {
    ElMessage.success(`已处置 ${ok} 条记录`)
  } else {
    ElMessageBox.alert(
      `成功 ${ok} 条，失败 ${fails.length} 条。\n\n${fails.slice(0, 10).join('\n')}` +
      (fails.length > 10 ? `\n…另有 ${fails.length - 10} 条失败` : ''),
      '批量处置结果', { type: ok > 0 ? 'warning' : 'error', confirmButtonText: '知道了' })
  }
  loadData()
}

const loadPointColumns = async () => {
  try { pointCols.value = await api.status.points() } catch (e) { pointCols.value = [] }
}

const exportVisible = ref(false)
const exportScopeText = computed(() => {
  const parts = [`部门：${query.department || '全部'}`]
  parts.push(`异常类型：${query.status || '全部'}`)
  parts.push(`处置：${query.handled === 1 ? '已处置' : query.handled === 0 ? '待处置' : '全部'}`)
  return '当前筛选 — ' + parts.join('，') + '（导出时会一并带上）'
})

const doExport = async (opts) => {
  try {
    const sd = opts.startDate || query.date
    const ed = opts.endDate || sd
    const modeText = { DEPARTMENT: '按部门', PERSON: '按人员' }[opts.groupBy] || ''
    const blob = await api.export.exception({
      startDate: sd, endDate: ed,
      department: query.department || '',
      handled: query.handled === '' || query.handled == null ? '' : query.handled,
      groupBy: opts.groupBy
    })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `异常考勤${modeText ? '_' + modeText : ''}_${sd}_${ed}.xlsx`
    a.click()
    URL.revokeObjectURL(url)
    ElMessage.success(`导出成功（${sd === ed ? sd : sd + '~' + ed}${modeText ? '，' + modeText : ''}）`)
  } catch (e) { if (!e || !e.handled) ElMessage.error('导出失败：' + (e && (e.msg || e.message) ? (e.msg || e.message) : '请检查筛选条件')) }
}

onMounted(async () => {
  if (route.query.date) query.date = route.query.date
  if (route.query.status) {
    // 统一转大写：后端按 LATE/MISSING 精确匹配，小写会导致筛选结果恒为空
    query.status = String(route.query.status).toUpperCase()
    query.handled = ''
  }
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
.pt-basis {
  font-size: 11px;
  color: #909399;
  margin-left: 4px;
}
.reason-presets {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}
.reason-presets .el-button {
  margin-left: 0;
}
</style>
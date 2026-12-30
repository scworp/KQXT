<template>
  <!-- 导入外出/请假表：解析 → 预览 → 管理员确认后批量核销（以请假/外出记录为准修正为正常） -->
  <el-dialog v-model="importVisible" title="导入外出/请假表（自动匹配核销）" width="820px" top="6vh">
    <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
      title="上传 Excel/CSV 统计表，按「姓名/考勤号码 + 日期」匹配，分两套口径核销：①请假按「上午/下午（半天）/全天」整段免责、不追究迟到，时段外仍应正常打卡；②外出/出差/开会按开始/结束时间精确到时间点核销，正常上下班为上午 09:00–12:00、下午 13:30–17:00，返回时仍在上下班范围内（早于 17:00 应签退、上午返回早于 13:30 应签到）不核销，按正常打卡处理。已有正常打卡的点一律保留真实打卡。" />
    <div style="margin-bottom:12px;display:flex;gap:12px;align-items:center;flex-wrap:wrap">
      <input ref="importFileRef" type="file" accept=".xlsx,.xls,.csv,.txt" style="display:none" @change="onPickFile" />
      <el-button type="primary" plain @click="importFileRef && importFileRef.click()">选择文件</el-button>
      <el-button type="primary" plain :loading="tplLoading" @click="downloadTemplate">下载标准模板</el-button>
      <span v-if="importFileName" style="color:#606266;font-size:13px">{{ importFileName }}</span>
      <el-button type="primary" :loading="importing" @click="doParse">解析预览</el-button>
    </div>
    <div style="font-size:12px;color:#909399;margin-bottom:8px;line-height:1.6">
      表头要求：包含「姓名」或「考勤号码/工号」+「日期」列；可选列：<strong>部门（重名消歧）</strong>、结束日期、<strong>开始时间 / 结束时间（HH:mm）</strong>、<strong>时段/请假时长（上午/下午/全天，请假据此区分半天与全天并整段免责；未填时按起止时刻推断）</strong>、类型、事由/原因。
      建议先<strong>下载标准模板</strong>，按模板列填写后上传（删除示例行），可避免表头不匹配导致解析失败。
    </div>
    <template v-if="parsed">
      <el-alert :type="parsed.unmatched > 0 ? 'warning' : 'success'" :closable="false" style="margin-bottom:10px"
        :title="parsed.message" />
      <el-table :data="parsed.rows" border stripe size="small" max-height="320">
        <el-table-column prop="personName" label="姓名" width="90">
          <template #default="{row}">{{ row.personName || row.name }}</template>
        </el-table-column>
        <el-table-column prop="attNumber" label="考勤号码" width="90">
          <template #default="{row}">{{ row.attNumber || row.attNumberInput }}</template>
        </el-table-column>
        <el-table-column label="部门" width="130">
          <template #default="{row}">{{ row.department || row.deptInput || '-' }}</template>
        </el-table-column>
        <el-table-column prop="date" label="日期" width="105">
          <template #default="{row}">{{ row.date || row.dateInput }}</template>
        </el-table-column>
        <el-table-column prop="endDate" label="结束日期" width="105" />
        <el-table-column prop="startTime" label="开始时间" width="85" />
        <el-table-column prop="endTime" label="结束时间" width="85" />
        <el-table-column prop="slot" label="时段" width="70" />
        <el-table-column prop="fixType" label="类型" width="70" />
        <el-table-column prop="remark" label="原因" min-width="140" show-overflow-tooltip />
        <el-table-column label="匹配结果" width="160">
          <template #default="{row}">
            <el-tag v-if="row.statusOk" type="success" size="small">可核销</el-tag>
            <el-tag v-else type="danger" size="small">{{ row.status }}</el-tag>
          </template>
        </el-table-column>
      </el-table>
    </template>
    <template #footer>
      <el-button @click="importVisible = false">取消</el-button>
      <el-button type="primary" :loading="applying" :disabled="!parsed || !parsed.matched" @click="applyFix">
        确认核销（{{ parsed ? parsed.matched : 0 }} 行）
      </el-button>
    </template>
  </el-dialog>

  <!-- 集体外出登记：多人 × 多天一键视同出勤，并清理白名单自动卡 -->
  <el-dialog v-model="outgoingVisible" title="集体外出登记" width="580px">
    <el-alert type="info" :closable="false" style="margin-bottom:14px;font-size:12px"
      title="单位集体外出/团建：登记后当天判定为视同出勤（不判迟到/缺卡），并清理当天自动生成的视同出勤卡，避免「别人都外出、却显示在岗」的假数据。" />
    <el-form label-width="90px">
      <el-form-item label="外出人员">
        <el-select v-model="outgoingForm.attNumbers" multiple filterable collapse-tags
          collapse-tags-tooltip placeholder="搜索并选择人员（可多选）" style="width:100%">
          <el-option v-for="p in personOptions" :key="p.attNumber"
            :label="`${p.name}（${p.attNumber}）${p.department ? ' · ' + p.department : ''}`"
            :value="p.attNumber" />
        </el-select>
        <div style="font-size:12px;color:#909399;margin-top:2px">
          可选 {{ personOptions.length }} 人；已选 {{ outgoingForm.attNumbers.length }} 人
        </div>
      </el-form-item>
      <el-form-item label="日期范围">
        <el-date-picker v-model="outgoingForm.range" type="daterange" value-format="YYYY-MM-DD"
          start-placeholder="开始日期" end-placeholder="结束日期" style="width:100%" />
      </el-form-item>
      <el-form-item label="外出事由">
        <el-input v-model="outgoingForm.reason" maxlength="100" show-word-limit
          placeholder="必填，如：单位组织外出团建活动" />
      </el-form-item>
      <el-form-item label="自动生成卡">
        <el-checkbox v-model="outgoingForm.deleteWhitelistPunch">
          同时清理当天自动生成的视同出勤打卡（仅删「视同出勤」卡，真实设备卡保留）
        </el-checkbox>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="outgoingVisible = false">取消</el-button>
      <el-button type="primary" :loading="outgoingSaving" @click="submitOutgoing">确认登记</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, reactive } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import api from '../api'
import { hasPerm } from '../utils/perm'

const props = defineProps({
  // 默认日期（异常页传当前查询日期；核销页传空或当天）
  defaultDate: { type: String, default: '' }
})
const emit = defineEmits(['done'])

// ---- 导入外出/请假表 ----
const importVisible = ref(false)
const importing = ref(false)
const applying = ref(false)
const tplLoading = ref(false)
const parsed = ref(null)
const importFile = ref(null)
const importFileName = ref('')
const importFileRef = ref(null)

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

const openImport = () => {
  parsed.value = null
  importFile.value = null
  importFileName.value = ''
  importVisible.value = true
}

const onPickFile = (e) => {
  const f = e.target.files[0] || null
  importFile.value = f
  importFileName.value = f ? f.name : ''
  parsed.value = null
  e.target.value = ''
}

const doParse = async () => {
  if (!importFile.value) { ElMessage.warning('请先选择文件'); return }
  importing.value = true
  try {
    parsed.value = await api.fix.parse(importFile.value)
  } catch (e) { /* 拦截器已提示 */ } finally { importing.value = false }
}

// 按「人 × 日期」展开跨天行；具体核销哪些统计点由后端按起止时刻与规则逐点判定（SMART）
const expandRows = (rows) => {
  const out = []
  for (const r of rows || []) {
    if (!r.statusOk) continue
    const end = r.endDate && r.endDate >= r.date ? r.endDate : r.date
    const dEnd = dayjs(end)
    let guard = 0
    for (let cur = dayjs(r.date); !cur.isAfter(dEnd, 'day') && guard++ < 367; cur = cur.add(1, 'day')) {
      out.push({
        attNumber: r.attNumber,
        date: cur.format('YYYY-MM-DD'),
        endDate: end,
        startTime: r.startTime || '',
        endTime: r.endTime || '',
        slot: r.slot || '全天',
        slotInput: r.slotInput || '',
        fixType: r.fixType,
        remark: r.remark
      })
    }
  }
  return out
}

const applyFix = async () => {
  if (!parsed.value) return
  const rows = expandRows(parsed.value.rows)
  if (!rows.length) { ElMessage.warning('没有可核销的行'); return }
  try {
    await ElMessageBox.confirm(
      `将把 ${parsed.value.matched} 行匹配结果分口径核销：请假按上午/下午（半天）或全天整段免责、不追究迟到（时段外仍应正常打卡）；外出/出差/开会按起止时刻精确到点，返回时仍在上下班范围内（早于 17:00 应签退、上午早于 13:30 应签到）的点不核销。已有正常打卡的点一律保留。确认执行？`,
      '确认精确核销', { type: 'warning', confirmButtonText: '确认核销', cancelButtonText: '取消' })
  } catch (e) { return }
  applying.value = true
  try {
    const res = await api.fix.batch(rows, 'SMART')
    ElMessage.success((res && res.message) || '精确核销完成')
    importVisible.value = false
    emit('done')
  } catch (e) { /* 拦截器已提示 */ } finally { applying.value = false }
}

// ---- 集体外出登记 ----
const outgoingVisible = ref(false)
const outgoingSaving = ref(false)
const personOptions = ref([])
const outgoingForm = reactive({ attNumbers: [], range: [], reason: '', deleteWhitelistPunch: true })

const openOutgoing = async () => {
  outgoingForm.attNumbers = []
  outgoingForm.range = props.defaultDate ? [props.defaultDate, props.defaultDate] : []
  outgoingForm.reason = ''
  outgoingForm.deleteWhitelistPunch = true
  outgoingVisible.value = true
  if (!personOptions.value.length && hasPerm('person.view')) {
    try {
      personOptions.value = (await api.person.list()) || []
    } catch (e) {
      ElMessage.error('人员列表加载失败，请稍后重试')
    }
  }
}

const submitOutgoing = async () => {
  if (!outgoingForm.attNumbers.length) { ElMessage.warning('请选择外出人员'); return }
  if (!outgoingForm.range || outgoingForm.range.length !== 2) { ElMessage.warning('请选择日期范围'); return }
  if (!outgoingForm.reason.trim()) { ElMessage.warning('外出事由必填'); return }
  outgoingSaving.value = true
  try {
    const r = await api.fix.outgoing({
      attNumbers: outgoingForm.attNumbers,
      startDate: outgoingForm.range[0],
      endDate: outgoingForm.range[1],
      reason: outgoingForm.reason.trim(),
      deleteWhitelistPunch: outgoingForm.deleteWhitelistPunch
    })
    outgoingVisible.value = false
    ElMessage.success((r && r.message) || '集体外出登记完成')
    emit('done')
  } finally { outgoingSaving.value = false }
}

defineExpose({ openImport, openOutgoing })
</script>

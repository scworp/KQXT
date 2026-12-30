<template>
  <el-card shadow="never">
    <el-alert type="info" :closable="false" style="margin-bottom:16px"
      :title="'周六、周日默认自动识别为休息日，无需录入；此处仅登记工作日的节假日，或周末的调休上班。' + (hasPerm('holiday.edit') ? '可一键同步国家法定节假日（含调休上班日）。' : '')" />
    <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
      <el-date-picker v-model="month" type="month" value-format="YYYY-MM" @change="loadData" style="width:160px" />
      <el-button v-perm="'holiday.edit'" type="success" @click="openDialog()">新增休息日</el-button>
      <el-divider direction="vertical" />
      <el-tooltip placement="bottom" effect="light">
        <template #content>
          一键同步当年国家法定节假日（含调休上班日）。<br />
          每年 11 月起系统会在凌晨自动同步下一年，无需手动操作；<br />
          其他年份（如补历史数据）可用「导入本地 JSON」登记。
        </template>
        <el-button v-perm="'holiday.edit'" type="primary" :loading="syncing" @click="syncHolidays">同步国家节假日</el-button>
      </el-tooltip>
      <el-button v-perm="'holiday.edit'" @click="openImport()">导入本地 JSON</el-button>
      <span v-if="yearStats.total" style="font-size:12px;color:#909399">
        今年已登记 {{ yearStats.total }} 条（节假日 {{ yearStats.holiday }} / 调休上班 {{ yearStats.work }}）
      </span>
      <input ref="fileInput" type="file" accept=".json,application/json" style="display:none" @change="onFileChange" />
    </div>
    <el-table :data="tableData" border stripe size="small" v-loading="loading">
      <template #empty>
        <el-empty :image-size="60"
          :description="hasPerm('holiday.edit') ? '本月没有节假日 / 调休上班记录。同步的国家节假日只会在对应月份显示（如春节在 2 月、国庆在 10 月）。' : '本月没有节假日 / 调休上班记录。'" />
      </template>
      <el-table-column prop="date" label="日期" width="120" />
      <el-table-column label="类型" width="100">
        <template #default="{row}">
          <el-tag :type="row.type === 'WORK' ? 'warning' : row.type === 'HOLIDAY' ? 'danger' : 'info'" size="small">{{ typeText(row.type) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" />
      <el-table-column label="操作" width="80">
        <template #default="{row}">
          <el-button v-perm="'holiday.edit'" size="small" type="danger" @click="del(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" title="新增休息日" width="420px">
      <el-form :model="form" label-width="80px">
        <el-form-item label="日期"><el-date-picker v-model="form.date" type="date" value-format="YYYY-MM-DD" style="width:100%" /></el-form-item>
        <el-form-item label="类型">
          <el-select v-model="form.type" style="width:100%">
            <el-option label="休息日" value="REST" />
            <el-option label="节假日" value="HOLIDAY" />
            <el-option label="调休上班（周末照常考勤）" value="WORK" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="importVisible" title="导入本地节假日 JSON" width="480px">
      <el-alert type="info" :closable="false" style="margin-bottom:12px"
        title="用于无外网的政务环境：从 holiday-cn 下载对应年份的 JSON 文件后在此上传。文件需包含 days 数组（date / isOffDay / name 字段）。" />
      <el-button @click="fileInput && fileInput.click()">选择 JSON 文件</el-button>
      <span v-if="importFile" style="margin-left:12px;color:#606266">{{ importFile.name }}</span>
      <template #footer>
        <el-button @click="importVisible = false">取消</el-button>
        <el-button type="primary" :loading="importing" :disabled="!importFile" @click="doImport">导入</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { ref, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import dayjs from 'dayjs'
import { hasPerm } from '../utils/perm'

const loading = ref(false)
const tableData = ref([])
const month = ref(dayjs().format('YYYY-MM'))
const dialogVisible = ref(false)
const form = reactive({ date: '', type: 'REST', remark: '' })

// 同步国家节假日：不再提供年份选择，一键同步当年（每年 11 月起系统自动同步下一年；其他年份走「导入本地 JSON」）
const syncing = ref(false)
const importing = ref(false)
const importVisible = ref(false)
const importFile = ref(null)
const fileInput = ref(null)
// 该年份已登记的统计，让"同步成功"在当前月没数据时也能被看见
const yearStats = ref({ total: 0, holiday: 0, work: 0 })

const typeText = (t) => ({ REST: '休息日', HOLIDAY: '节假日', WORK: '调休上班' }[t] || t)

const loadStats = async () => {
  try {
    const y = dayjs().year()
    const all = await api.holiday.list()
    const ys = (all || []).filter(x => (x.date || '').startsWith(String(y)))
    yearStats.value = {
      total: ys.length,
      holiday: ys.filter(x => x.type === 'HOLIDAY').length,
      work: ys.filter(x => x.type === 'WORK').length
    }
  } catch (e) { /* 统计失败不影响主流程 */ }
}

// 同步/导入的是"整年"，页面看的是"月"：当前月没数据时自动跳到该年第一个有记录的月份，
// 否则用户会以为同步没生效（2026-12 恰好无节假日，就是这个错觉）
const jumpIfCurrentMonthEmpty = async (year) => {
  await loadData()
  if (tableData.value.length > 0) return
  const all = await api.holiday.list()
  const dates = (all || [])
    .filter(x => (x.date || '').startsWith(String(year)))
    .map(x => x.date).sort()
  if (dates.length) {
    month.value = dates[0].slice(0, 7)
    await loadData()
  }
}

const syncHolidays = async () => {
  const y = dayjs().year()
  await ElMessageBox.confirm(
    `确认同步 ${y} 年国家法定节假日？已存在的日期会自动跳过，不会覆盖手动登记的记录。`,
    '同步确认', { type: 'info', confirmButtonText: '开始同步' })
  syncing.value = true
  try {
    const r = await api.holiday.sync(y)
    ElMessage.success(r.summary || `同步完成：新增 ${r.inserted} 条`)
    await jumpIfCurrentMonthEmpty(y)
    loadStats()
  } finally { syncing.value = false }
}

const openImport = () => {
  importFile.value = null
  importVisible.value = true
}

const onFileChange = (e) => {
  importFile.value = e.target.files[0] || null
}

const doImport = async () => {
  if (!importFile.value) return
  importing.value = true
  try {
    const r = await api.holiday.importFile(importFile.value)
    ElMessage.success(r.summary || `导入完成：新增 ${r.inserted} 条`)
    importVisible.value = false
    await jumpIfCurrentMonthEmpty(dayjs().year())
    loadStats()
  } finally { importing.value = false }
}

const loadData = async () => {
  if (!month.value) return
  const [y, m] = month.value.split('-').map(Number)
  loading.value = true
  try { tableData.value = await api.holiday.byMonth(y, m) } finally { loading.value = false }
}

const openDialog = () => {
  Object.assign(form, { date: '', type: 'REST', remark: '' })
  dialogVisible.value = true
}

const save = async () => {
  if (!form.date) { ElMessage.warning('请选择日期'); return }
  await api.holiday.save(form)
  ElMessage.success('保存成功')
  dialogVisible.value = false
  loadData()
}

const del = async (row) => {
  await ElMessageBox.confirm('确认删除？', '提示', { type: 'warning' })
  await api.holiday.delete(row.id)
  ElMessage.success('已删除')
  loadData()
}

onMounted(() => { loadData(); loadStats() })
</script>

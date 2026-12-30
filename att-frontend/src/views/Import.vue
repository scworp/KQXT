<template>
  <el-card shadow="never">
    <el-alert title="手动导入说明" type="info" :closable="false" style="margin-bottom:16px">
      当设备与系统无法正常对接时，从终端导出 Excel/CSV 文件后在此手动导入。
      系统自动兼容中控终端 12 列格式（部门/姓名/考勤号码/日期时间/记录状态/机器号/编号/工种代码/比对方式/卡号/是否有口罩/体温），
      也支持导入本系统导出的打卡记录（按表头名称识别，不依赖列顺序），自动去重并触发规则判定。
      导入完成后会自动与库内设备推送的原始记录（source=DEVICE）对账，列出「设备有卡但文件没有 / 文件有卡但设备没有」的差异。
    </el-alert>

    <el-alert type="warning" :closable="false" style="margin-bottom:16px;font-size:12px">
      单次上限 20 万行，建议单文件不超过 5 万行以保证响应速度。
      文件较大时请等待进度条完成，<b>不要重复点击上传</b>。
    </el-alert>

    <el-upload ref="uploadRef" v-perm="'import.record'"
      drag
      action=""
      :auto-upload="false"
      :show-file-list="true"
      :limit="1"
      :on-change="onFileChange"
      :on-exceed="onExceed"
      accept=".xls,.xlsx,.csv,.txt"
      :disabled="uploading || previewing"
    >
      <el-icon class="el-icon--upload"><upload-filled /></el-icon>
      <div class="el-upload__text">拖拽文件到此处，或<em>点击选择</em></div>
      <template #tip>
        <div class="el-upload__tip">支持 .xls / .xlsx / .csv / .txt，单文件 ≤ 50MB；选择后先预检解析结果与样例，确认后才写入数据库</div>
      </template>
    </el-upload>

    <div v-if="previewing" style="margin-top:12px;color:#909399;font-size:13px">正在解析文件并生成预检结果，请稍候…</div>

    <el-dialog v-model="previewVisible" title="导入前预检（尚未写入数据库）" width="780px"
      :close-on-click-modal="false" @close="onPreviewDialogClose">
      <template v-if="previewData">
        <el-descriptions :column="2" border size="small" style="margin-bottom:10px">
          <el-descriptions-item label="文件">{{ previewData.filename }}</el-descriptions-item>
          <el-descriptions-item label="识别格式">{{ previewData.format }}</el-descriptions-item>
          <el-descriptions-item label="可解析数据行">{{ previewData.totalRows }}</el-descriptions-item>
          <el-descriptions-item label="必填字段预检">
            <el-tag :type="previewData.parseOk ? 'success' : 'warning'" size="small">
              {{ previewData.parseOk ? '考勤号/打卡时间完整' : '存在缺失字段行' }}
            </el-tag>
          </el-descriptions-item>
        </el-descriptions>
        <el-alert v-if="!previewData.parseOk" type="warning" :closable="false" style="margin-bottom:10px"
          :title="`缺考勤号 ${previewData.missingAttNumber} 行、缺打卡时间 ${previewData.missingPunchTime} 行、缺姓名 ${previewData.missingName} 行；缺考勤号/打卡时间的行导入时会被跳过。`" />
        <div style="font-size:12px;color:#909399;margin-bottom:6px">
          以下为前 {{ previewData.sampleRows.length }} 行样例（表头按名称自动识别，确认无误后点「确认导入」才会真正写入）：
        </div>
        <el-table :data="previewData.sampleRows" size="small" border max-height="320">
          <el-table-column prop="rowNo" label="#" width="50" />
          <el-table-column prop="name" label="姓名" width="95" show-overflow-tooltip />
          <el-table-column prop="attNumber" label="考勤号码" width="95" />
          <el-table-column prop="punchTime" label="打卡时间" width="165" />
          <el-table-column prop="department" label="部门" min-width="130" show-overflow-tooltip />
          <el-table-column prop="recordStatus" label="状态" width="85" />
        </el-table>
      </template>
      <template #footer>
        <el-button @click="cancelPreview">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="confirmImport">确认导入</el-button>
      </template>
    </el-dialog>

    <div v-if="uploading" style="margin-top:16px">
      <el-progress :percentage="percent" :status="percent >= 100 ? 'success' : undefined" />
      <div style="font-size:12px;color:#909399;margin-top:6px">
        {{ percent >= 100 ? '文件已上传，正在解析并写入数据库，请勿关闭页面…' : '正在上传…' }}
      </div>
    </div>

    <div style="margin-top:16px;text-align:center" v-if="result">
      <el-descriptions :column="2" border title="导入结果">
        <el-descriptions-item label="批次号">{{ result.batchNo }}</el-descriptions-item>
        <el-descriptions-item label="总行数">{{ result.totalRows }}</el-descriptions-item>
        <el-descriptions-item label="成功导入">
          <b :style="{ color: result.importedRows > 0 ? '#67c23a' : '#f56c6c' }">{{ result.importedRows }}</b>
        </el-descriptions-item>
        <el-descriptions-item label="跳过合计">{{ result.skippedRows }}</el-descriptions-item>
        <el-descriptions-item label="其中：重复">{{ result.duplicateRows || 0 }}</el-descriptions-item>
        <el-descriptions-item label="其中：字段缺失/异常">{{ result.invalidRows || 0 }}</el-descriptions-item>
        <el-descriptions-item label="姓名兜底归属">{{ result.nameMatchedRows || 0 }}（考勤号没匹配到人、按姓名唯一匹配到系统已有人员）</el-descriptions-item>
        <el-descriptions-item label="同名待核对">{{ result.nameAmbiguousRows || 0 }}（系统里有多个同名人员，已按源数据建人，请人工核对部门）</el-descriptions-item>
      </el-descriptions>

      <!-- I5：未自动归属行的姓名相近候选（已按源数据建人入库，点选后才改归属；不选不丢数据） -->
      <div v-if="groups.length" class="unmatched-box">
        <div class="unmatched-title">
          <b>姓名相近候选</b>
          <span class="unmatched-hint">以下考勤号在系统里没有档案，已按源数据新建人员并入库（不会丢数据）；如确认是已有人员请点选归属，否则保持不动即可。</span>
        </div>
        <div v-for="g in groups" :key="g.attNumber" class="unmatched-item">
          <div class="unmatched-head">
            <span>
              考勤号 <b>{{ g.attNumber }}</b> · {{ g.personName }}<span v-if="g.department"> · {{ g.department }}</span>
              <span class="unmatched-meta">（有效 {{ g.rowCount }} 行，已入库 {{ g.importedRows }} 条）</span>
            </span>
            <el-tag v-if="resolved[g.attNumber]" type="success" size="small">
              已归属到 {{ resolved[g.attNumber].toPersonName }}（{{ resolved[g.attNumber].toAttNumber }}）
              · 移动 {{ resolved[g.attNumber].movedRecords }} 条<template v-if="resolved[g.attNumber].mergedDuplicates">、合并重复 {{ resolved[g.attNumber].mergedDuplicates }} 条</template>
            </el-tag>
          </div>
          <div v-if="!resolved[g.attNumber]" class="unmatched-cands">
            <el-button v-for="c in g.candidates" :key="c.attNumber" size="small" plain type="primary"
              :loading="reassigning === g.attNumber + '|' + c.attNumber"
              @click="applyReassign(g, c)">
              {{ c.personName }}（{{ c.attNumber }}）· {{ c.department || '未分配部门' }}
              <el-tag size="small" :type="reasonTag(c.reason)" style="margin-left:6px">{{ c.reason }}</el-tag>
            </el-button>
            <span class="unmatched-meta">都不是？保持新建人员即可，无需操作</span>
          </div>
        </div>
      </div>

      <!-- 导入后自动对账：本次文件有效打卡 vs 设备推送原始记录（source=DEVICE），只读比对 -->
      <template v-if="rc">
        <div v-if="rc.status === 'COMPARED'" class="reconcile-box">
          <div class="reconcile-head">
            <span><b>自动对账</b>（本次文件 vs 设备原始记录）</span>
            <el-tag :type="(rc.deviceOnlyCount + rc.fileOnlyCount) ? 'warning' : 'success'" size="small">
              {{ (rc.deviceOnlyCount + rc.fileOnlyCount) ? `存在 ${rc.deviceOnlyCount + rc.fileOnlyCount} 条差异` : '完全一致' }}
            </el-tag>
          </div>
          <div class="reconcile-sum">
            文件有效打卡 {{ rc.fileRows }} 条、设备原始记录 {{ rc.deviceRows }} 条，对上 {{ rc.matchedRows }} 条
            （同一人时间相差 ≤60 秒视为同一笔）；
            <b>设备有卡、文件没有 {{ rc.deviceOnlyCount }} 条</b>；
            <b>文件有卡、设备没有 {{ rc.fileOnlyCount }} 条</b>
            <span v-if="rc.fileUncoveredDays" class="reconcile-muted">
              （另有 {{ rc.fileUncoveredDays }} 天没有设备原始记录，这些天的文件行不判差异）
            </span>
          </div>
          <template v-if="rc.deviceOnlyCount">
            <div class="reconcile-sub">
              设备有卡、文件没有（{{ rc.deviceOnlyCount }} 条<span v-if="rc.deviceOnly.length < rc.deviceOnlyCount">，显示前 {{ rc.deviceOnly.length }} 条</span>）：
              设备推送过这些打卡但文件里没有——导出范围可能不完整（漏日期/漏设备/筛选条件），建议补导。
            </div>
            <el-table :data="rc.deviceOnly" size="small" border max-height="220">
              <el-table-column prop="personName" label="姓名" width="100" show-overflow-tooltip />
              <el-table-column prop="attNumber" label="考勤号码" width="96" />
              <el-table-column prop="punchTime" label="设备打卡时间" width="160" />
              <el-table-column prop="machineNo" label="机器号" width="76" />
              <el-table-column prop="department" label="部门" min-width="110" show-overflow-tooltip />
            </el-table>
          </template>
          <template v-if="rc.fileOnlyCount">
            <div class="reconcile-sub" style="margin-top:10px">
              文件有卡、设备没有（{{ rc.fileOnlyCount }} 条<span v-if="rc.fileOnly.length < rc.fileOnlyCount">，显示前 {{ rc.fileOnly.length }} 条</span>）：
              这些打卡在设备原始记录里找不到——可能来自未接入推送的设备、设备漏推或文件被修改，请核对。
            </div>
            <el-table :data="rc.fileOnly" size="small" border max-height="220">
              <el-table-column prop="personName" label="姓名" width="100" show-overflow-tooltip />
              <el-table-column prop="attNumber" label="考勤号码" width="96" />
              <el-table-column prop="punchTime" label="文件打卡时间" width="160" />
              <el-table-column prop="machineNo" label="机器号" width="76" />
              <el-table-column prop="department" label="部门" min-width="110" show-overflow-tooltip />
            </el-table>
          </template>
        </div>
        <el-alert v-else-if="rc.status === 'NO_DEVICE_DATA'" type="info" :closable="false" style="margin-top:12px"
          :title="`自动对账：${rc.startDate} ~ ${rc.endDate} 内没有设备推送的原始记录（source=DEVICE），本次未执行对账（不影响导入结果）。`" />
        <el-alert v-else-if="rc.status === 'NO_FILE_ROWS'" type="info" :closable="false" style="margin-top:12px"
          title="自动对账：本次没有可对账的有效打卡行，未执行对账。" />
      </template>

      <!-- 0 导入时给出明确结论，避免"提示成功但一条没进"的困惑 -->
      <el-alert v-if="result.importedRows === 0" :closable="false" type="error" style="margin-top:12px"
        :title="zeroReason(result)" />

      <!-- 导入成功但数据不在默认查询区间时，明确告诉用户去哪个日期看 -->
      <el-alert v-if="result.importedRows > 0 && result.dataStartDate" :closable="false" type="success"
        style="margin-top:12px"
        :title="`本批数据日期范围：${result.dataStartDate} ~ ${result.dataEndDate}。若在「考勤记录」页看不到，请把日期切到该区间（页面默认只查最近 7 天）。`">
        <el-button size="small" type="primary" style="margin-top:6px" @click="gotoRecords">
          去考勤记录查看该区间
        </el-button>
      </el-alert>

      <el-alert v-if="result.revivedPersons > 0" type="warning" :closable="false" style="margin-top:12px"
        :title="`已恢复 ${result.revivedPersons} 名此前被删除的人员（其考勤号码曾被占用，现已重新启用）`" />

      <div v-if="result.qualityIssues && result.qualityIssues.length" style="margin-top:12px">
        <el-alert type="warning" :closable="false" :title="`数据质检：${result.qualityIssues.length} 条提示（字段缺失/时间异常的行已跳过；考勤号归属说明仅供参考）`">
          <div v-for="(q, i) in result.qualityIssues" :key="'q'+i" style="font-size:12px;margin-top:4px">{{ q }}</div>
        </el-alert>
      </div>
      <div v-if="result.errors && result.errors.length" style="margin-top:12px">
        <el-text type="warning">异常行（{{ result.errors.length }} 条，最多显示前 200 条）:</el-text>
        <div v-for="(e, i) in result.errors" :key="i" style="font-size:12px;color:#909399;margin-top:4px">{{ e }}</div>
      </div>

      <!-- 误导入救援：整批撤销只删本批写入的记录 -->
      <div v-if="result.importedRows > 0" style="margin-top:14px">
        <el-alert type="info" :closable="false" style="margin-bottom:8px;font-size:12px"
          title="导入后发现文件或日期选错，可整批撤销：只删除本批新增的记录，设备实时上传与其他批次的数据不受影响；人员档案、人工修正记录会保留。" />
        <el-button type="danger" plain :loading="rollingBack" @click="rollbackBatch(result.batchNo, result.importedRows)">
          撤销本批导入（{{ result.importedRows }} 条）
        </el-button>
      </div>
    </div>
  </el-card>

  <el-card shadow="never" style="margin-top:16px">
    <template #header>
      <div style="display:flex;align-items:center;justify-content:space-between">
        <span>可撤销的导入批次</span>
        <el-button size="small" link :loading="batchLoading" @click="loadBatches">刷新</el-button>
      </div>
    </template>
    <div style="font-size:12px;color:#909399;line-height:1.7;margin-bottom:10px">
      {{ isSuper ? '列出全部账号上传的手动导入批次。' : '仅列出本账号上传的手动导入批次。' }}撤销按批次号删除该批写入的打卡记录；
      同一人同一天若还有设备实时上传或其他批次的数据，不会被误删。
    </div>
    <el-table :data="batches" size="small" border empty-text="暂无手动导入批次">
      <el-table-column prop="batchNo" label="批次号" min-width="165" show-overflow-tooltip />
      <el-table-column prop="recordCount" label="记录数" width="85" align="right" />
      <el-table-column prop="personCount" label="人数" width="70" align="right" />
      <el-table-column label="数据日期" min-width="185">
        <template #default="{ row }">
          {{ (row.dataStart || '').slice(0, 10) }} ~ {{ (row.dataEnd || '').slice(0, 10) }}
        </template>
      </el-table-column>
      <el-table-column prop="importTime" label="导入时间" min-width="150" />
      <el-table-column label="导入人" width="90">
        <template #default="{ row }">{{ row.importUser || '-' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="80" fixed="right">
        <template #default="{ row }">
          <el-button v-perm="'import.record'" size="small" type="danger" link
            @click="rollbackBatch(row.batchNo, row.recordCount)">撤销</el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm, currentUser } from '../utils/perm'
const isSuper = currentUser().role === 'ADMIN'

const router = useRouter()
const result = ref(null)
// 导入后自动对账结果（后端返回；没有时为空）
const rc = computed(() => (result.value && result.value.reconcile) || null)
// I5：未自动归属分组与本次已处理的归属结果（key=占位考勤号）
const groups = computed(() => (result.value && result.value.unmatchedGroups) || [])
const resolved = ref({})
const reassigning = ref('')
const reasonTag = (r) => ({ '同名': 'warning', '同音': 'primary', '姓名包含': 'success', '形近（相差1字）': 'info' }[r] || 'info')

// 点选候选后确认归属：只移动本批该考勤号的记录；取消不改任何数据
const applyReassign = async (g, c) => {
  if (!result.value || !result.value.batchNo || reassigning.value) return
  try {
    await ElMessageBox.confirm(
      `将把本批次中「考勤号 ${g.attNumber} · ${g.personName}」导入的 ${g.importedRows} 条记录改归属到 ` +
      `${c.personName}（${c.attNumber}，${c.department || '未分配部门'}）。只移动本批次记录：` +
      '占位考勤号其他批次的记录、设备上传与其他人员数据不受影响；目标已有同一时刻打卡的会按重复合并；' +
      '占位人员若再无任何记录将被停用（软删除）。',
      `确认归属到 ${c.personName}（${c.attNumber}）`,
      { confirmButtonText: '确认归属', cancelButtonText: '取消', type: 'warning' }
    )
  } catch (e) { return }
  reassigning.value = g.attNumber + '|' + c.attNumber
  try {
    const r = await api.record.reassignImport({
      batchNo: result.value.batchNo,
      fromAttNumber: g.attNumber,
      toAttNumber: c.attNumber
    })
    resolved.value = { ...resolved.value, [g.attNumber]: r }
    let msg = `已归属到 ${r.toPersonName}（${r.toAttNumber}）：移动 ${r.movedRecords} 条`
    if (r.mergedDuplicates) msg += `，合并重复 ${r.mergedDuplicates} 条`
    if (r.personDeleted) msg += '；占位人员已无记录，已停用'
    ElMessage.success(msg)
    loadBatches()
  } catch (e) { /* 拦截器已提示 */ } finally { reassigning.value = '' }
}
const uploading = ref(false)
const percent = ref(0)
// 导入前预检：选文件后先解析展示样例，确认后再真正入库
const uploadRef = ref(null)
const previewing = ref(false)
const previewVisible = ref(false)
const previewData = ref(null)
const pendingFile = ref(null)
const batches = ref([])
const batchLoading = ref(false)
const rollingBack = ref(false)

// 无权限不发请求：全局拦截器会把 403 弹成「权限不足」，页面 catch 拦不住
const loadBatches = async () => {
  if (!hasPerm('import.record')) return
  batchLoading.value = true
  try {
    batches.value = (await api.record.importBatches(20)) || []
  } catch (e) {
    ElMessage.warning('批次列表加载失败：' + (e.message || '未知错误'))
  } finally {
    batchLoading.value = false
  }
}

// 撤销整批导入：先逐字输入批次号确认，再填原因（可留空）
const rollbackBatch = async (batchNo, count) => {
  if (!batchNo || rollingBack.value) return
  try {
    await ElMessageBox.prompt(
      `将删除该批次导入的 ${count} 条打卡记录。设备实时上传、其他批次的数据不受影响；` +
      `人员档案与人工修正记录会保留。此操作会写入审计且不可自动恢复。`,
      '撤销导入批次',
      {
        confirmButtonText: '下一步', cancelButtonText: '取消', type: 'warning',
        inputPlaceholder: batchNo,
        inputValidator: (v) => v === batchNo || '请输入完整批次号以确认'
      }
    )
    const { value: reason } = await ElMessageBox.prompt(
      '撤销原因（会写入操作审计，便于日后追溯；可留空直接确定）',
      '撤销原因',
      { confirmButtonText: '确认撤销', cancelButtonText: '取消', inputPlaceholder: '如：导错文件 / 日期选错' }
    )
    rollingBack.value = true
    const r = await api.record.rollbackBatch(batchNo, reason || '')
    let msg = `已撤销：删除 ${r.deletedRecords} 条记录`
    if (r.clearedDailyMarkers) msg += `，清理 ${r.clearedDailyMarkers} 条失效的处置标记`
    if (r.remainingFixes) msg += `；另有 ${r.remainingFixes} 条人工修正保留，请到异常处置页复核`
    ElMessage.success(msg)
    if (result.value && result.value.batchNo === batchNo) result.value = null
    loadBatches()
  } catch (e) {
    // 取消（关闭弹窗/点取消）不是错误
    if (e !== 'cancel' && e !== 'close' && !(e instanceof Error && /cancel|close/i.test(e.message || ''))) {
      ElMessage.error('撤销失败：' + (e.message || '未知错误'))
    }
  } finally {
    rollingBack.value = false
  }
}

onMounted(loadBatches)

// 0 导入时给出可执行的原因判断
const zeroReason = (r) => {
  const dup = r.duplicateRows || 0
  const bad = r.invalidRows || 0
  if (dup > 0 && bad === 0) {
    return `这 ${dup} 条记录已全部存在于库中（同人同时间判重），本次没有新增。`
  }
  if (bad > 0 && dup === 0) {
    return `这 ${bad} 条记录缺少「考勤号码」或「打卡时间」，无法归属到人员，请检查源文件对应列是否为空。`
  }
  if (dup > 0 && bad > 0) {
    return `跳过 ${dup} 条重复记录、${bad} 条字段缺失记录，均未能入库。`
  }
  return '没有可导入的新记录，请查看下方质检与异常行提示。'
}

const gotoRecords = () => {
  const r = result.value
  if (!r || !r.dataStartDate) return
  router.push({ path: '/record', query: { startDate: r.dataStartDate, endDate: r.dataEndDate } })
}

const onExceed = () => {
  ElMessage.warning('一次只能导入一个文件，请先移除已选文件')
}

const clearUpload = () => {
  try { if (uploadRef.value) uploadRef.value.clearFiles() } catch (e) { /* ignore */ }
}

const cancelPreview = () => {
  previewVisible.value = false
  pendingFile.value = null
  previewData.value = null
  clearUpload()
}

const onPreviewDialogClose = () => {
  // 用户点 X/ESC 关闭：未确认导入则清理待导入文件，允许重新选择同一文件
  if (pendingFile.value) cancelPreview()
}

const doImport = async (rawFile) => {
  result.value = null
  resolved.value = {}
  uploading.value = true
  percent.value = 0
  try {
    result.value = await api.record.import(rawFile, (e) => {
      if (e.total) percent.value = Math.min(99, Math.round((e.loaded / e.total) * 100))
    })
    percent.value = 100
    const r = result.value
    if (!r || r.importedRows === 0) {
      ElMessage.warning(`解析到 ${r ? r.totalRows : 0} 行，但没有新记录入库（可能全部重复或表头不匹配）`)
    } else {
      ElMessage.success(`导入完成：新增 ${r.importedRows} 条，跳过 ${r.skippedRows} 条`)
    }
    loadBatches()
  } catch (e) {
    ElMessage.error('导入失败: ' + (e.message || '未知错误'))
  } finally {
    uploading.value = false
    clearUpload()
  }
}

const confirmImport = async () => {
  const f = pendingFile.value
  if (!f) return
  pendingFile.value = null
  previewData.value = null
  previewVisible.value = false
  await doImport(f)
}

const onFileChange = async (file) => {
  if (uploading.value || previewing.value) return
  const name = (file.name || '').toLowerCase()
  if (!/\.(xls|xlsx|csv|txt)$/.test(name)) {
    ElMessage.error('仅支持 .xls / .xlsx / .csv / .txt')
    clearUpload()
    return
  }
  if (file.size && file.size > 50 * 1024 * 1024) {
    ElMessage.error('文件超过 50MB，请拆分后再导入')
    clearUpload()
    return
  }
  const raw = file.raw || file
  pendingFile.value = raw
  previewing.value = true
  try {
    previewData.value = await api.record.previewImport(raw)
    previewVisible.value = true
  } catch (e) {
    pendingFile.value = null
    previewData.value = null
    clearUpload()
  } finally {
    previewing.value = false
  }
}
</script>

<style scoped>
.reconcile-box {
  margin-top: 12px;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  padding: 12px;
  background: #fafbfc;
}
.reconcile-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px; font-size: 13px; }
.reconcile-sum { font-size: 12px; color: #606266; line-height: 1.8; }
.reconcile-muted { color: #909399; }
.reconcile-sub { font-size: 12px; color: #b88230; line-height: 1.7; margin: 8px 0 6px; }
.unmatched-box {
  margin-top: 12px;
  border: 1px solid #f3d19e;
  background: #fdf6ec;
  border-radius: 6px;
  padding: 12px;
}
.unmatched-title { font-size: 13px; color: #303133; margin-bottom: 8px; line-height: 1.7; }
.unmatched-hint { font-size: 12px; color: #909399; margin-left: 6px; }
.unmatched-item { padding: 8px 0; border-top: 1px dashed #f0d9b5; }
.unmatched-item:first-of-type { border-top: none; padding-top: 0; }
.unmatched-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 6px; font-size: 13px; color: #303133; }
.unmatched-meta { font-size: 12px; color: #909399; font-weight: normal; }
.unmatched-cands { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-top: 8px; }
.unmatched-cands .el-button { margin-left: 0; }
</style>

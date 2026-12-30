<script setup>
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'

/**
 * 通用导出配置弹窗：选择分类方式（及可选的日期区间）后回调 confirm(options)。
 * showRange=true 时显示日期区间选择，用于日汇总/异常等单日查询页的区间导出。
 *
 * 说明：Vue 的 emit 不返回 Promise，父组件传 :on-confirm="异步函数" 才能让
 * 导出按钮的 loading 状态与"完成后关闭弹窗"真正生效（@confirm 写法 loading 会立即结束）。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  title: { type: String, default: '导出 Excel' },
  scopeText: { type: String, default: '' },
  showRange: { type: Boolean, default: false },
  defaultStart: { type: String, default: '' },
  defaultEnd: { type: String, default: '' },
  onConfirm: { type: Function, default: null },
  // 打卡记录页专用：是否显示导出口径选择（按天汇总 / 逐条流水）
  showMode: { type: Boolean, default: false },
  defaultMode: { type: String, default: 'DAY' }
})
const emit = defineEmits(['update:modelValue', 'confirm'])

const groupBy = ref('NONE')
const rangeStart = ref('')
const rangeEnd = ref('')
const exportMode = ref('SIMPLE')
const exporting = ref(false)
const options = [
  { value: 'NONE', label: '不分类', desc: '所有数据放在一个工作表' },
  { value: 'DEPARTMENT', label: '按部门分类', desc: '每个部门一个工作表，适合归档上报' },
  { value: 'PERSON', label: '按人员分类', desc: '每人一个工作表，超过 50 人时请改用按部门' }
]
const modeOptions = [
  { value: 'SIMPLE', label: '考勤一览（推荐）', desc: '每人每天一行：日期、星期、姓名、考勤号码、部门、各时段打卡（与页面列一致，规则加时段自动加列）、出勤状态；状态按颜色区分，一眼看清谁缺勤/迟到；需要选择日期区间' },
  { value: 'DAY', label: '按天汇总（明细版）', desc: '每人每天一行，含各时段状态、迟到/缺卡次数与处置状态，适合归档核对；需要选择日期区间' }
  // 「逐条流水（FLOW）」已按需求隐藏（2026-12-23），后端 /api/export/record?mode=FLOW 仍保留；
  // 需要时把下一行加回即可：
  // { value: 'FLOW', label: '逐条流水', desc: '每次打卡一行，含该时段考勤状态（需选日期区间），用于明细核对或回导' }
]

watch(() => props.modelValue, (open) => {
  if (open) {
    groupBy.value = 'NONE'
    rangeStart.value = props.defaultStart || ''
    rangeEnd.value = props.defaultEnd || ''
    exportMode.value = props.defaultMode || 'DAY'
  }
})

const close = () => emit('update:modelValue', false)
const confirm = async () => {
  if (props.showRange && rangeStart.value && rangeEnd.value && rangeStart.value > rangeEnd.value) {
    ElMessage.error('开始日期不能晚于结束日期，请调整后重试')
    return
  }
  if (props.showMode && ['DAY', 'SIMPLE'].includes(exportMode.value) && (!rangeStart.value || !rangeEnd.value)) {
    ElMessage.error('需要选择开始与结束日期')
    return
  }
  exporting.value = true
  try {
    // 日期区间在两种情况下会被填写并需要提交：
    // 1) showRange（日汇总/异常页的区间导出）
    // 2) showMode 且选了按天汇总（打卡记录页的 DAY 口径，弹窗内选择区间）
    // 之前只判断 showRange，导致打卡记录页按天汇总填了日期却在提交时被丢成空值。
    const includeRange = props.showRange || (props.showMode && ['DAY', 'SIMPLE'].includes(exportMode.value))
    const opts = {
      groupBy: groupBy.value,
      startDate: includeRange ? rangeStart.value : '',
      endDate: includeRange ? rangeEnd.value : '',
      mode: exportMode.value
    }
    if (typeof props.onConfirm === 'function') {
      await props.onConfirm(opts)
      close()
    } else {
      emit('confirm', opts)
    }
  } finally {
    exporting.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="modelValue" :title="title" width="500px" @update:model-value="emit('update:modelValue', $event)">
    <div v-if="scopeText" style="margin-bottom:14px;padding:8px 12px;background:var(--el-fill-color-light);border-radius:6px;font-size:12px;color:var(--el-text-color-regular)">
      {{ scopeText }}
    </div>
    <div v-if="showMode" style="margin-bottom:16px">
      <div style="font-size:13px;margin-bottom:8px">导出口径</div>
      <el-radio-group v-model="exportMode" class="opt-group">
        <el-radio v-for="m in modeOptions" :key="m.value" :value="m.value" class="opt-item">
          <span class="opt-label">{{ m.label }}</span>
          <div class="opt-desc">{{ m.desc }}</div>
        </el-radio>
      </el-radio-group>
    </div>
    <div v-if="showMode && ['DAY', 'SIMPLE'].includes(exportMode)" style="margin-bottom:16px">
      <div style="font-size:13px;margin-bottom:8px">导出日期区间</div>
      <el-date-picker v-model="rangeStart" type="date" value-format="YYYY-MM-DD" placeholder="开始日期" style="width:180px" />
      <span style="margin:0 6px;color:var(--el-text-color-secondary)">至</span>
      <el-date-picker v-model="rangeEnd" type="date" value-format="YYYY-MM-DD" placeholder="结束日期" style="width:180px" />
      <div style="font-size:12px;color:var(--el-text-color-secondary);margin-top:6px">需要选择区间（单次最长 1 年）</div>
    </div>
    <div v-if="showRange" style="margin-bottom:16px">
      <div style="font-size:13px;margin-bottom:8px">导出日期区间</div>
      <el-date-picker v-model="rangeStart" type="date" value-format="YYYY-MM-DD" placeholder="开始日期" style="width:180px" />
      <span style="margin:0 6px;color:var(--el-text-color-secondary)">至</span>
      <el-date-picker v-model="rangeEnd" type="date" value-format="YYYY-MM-DD" placeholder="结束日期（留空=同开始日）" style="width:210px" />
      <div style="font-size:12px;color:var(--el-text-color-secondary);margin-top:6px">留空表示沿用页面当前筛选；单次最多 1 年</div>
    </div>
    <div style="font-size:13px;margin-bottom:8px">分类方式</div>
    <el-radio-group v-model="groupBy" class="opt-group">
      <el-radio v-for="o in options" :key="o.value" :value="o.value" class="opt-item">
        <span class="opt-label">{{ o.label }}</span>
        <div class="opt-desc">{{ o.desc }}</div>
      </el-radio>
    </el-radio-group>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :loading="exporting" @click="confirm">导出</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
/* el-radio 默认 white-space: nowrap，长说明文字会撑出弹窗覆盖背景表格，这里逐层放开换行并限宽 */
.opt-group {
  display: flex;
  flex-direction: column;
  gap: 10px;
  align-items: stretch;
}
:deep(.el-radio.opt-item) {
  margin: 0;
  width: 100%;
  height: auto;
  white-space: normal;
  align-items: flex-start;
}
:deep(.el-radio.opt-item .el-radio__input) {
  margin-top: 2px;
  flex-shrink: 0;
}
:deep(.el-radio.opt-item .el-radio__label) {
  width: 100%;
  min-width: 0;
  white-space: normal;
  line-height: 1.4;
  padding-left: 8px;
}
.opt-label {
  font-size: 13px;
}
.opt-desc {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.45;
  white-space: normal;
  word-break: break-word;
  margin-top: 2px;
}
</style>

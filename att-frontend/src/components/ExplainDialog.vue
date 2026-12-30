<template>
  <el-dialog :model-value="modelValue" title="考勤判定解释" width="600px" top="8vh"
    @update:model-value="(v) => emit('update:modelValue', v)">
    <div style="font-size:12px;color:#909399;line-height:1.7;margin-bottom:10px">
      依据当前规则与打卡记录实时生成。可直接复制发给员工，说明「为什么这么算」。
    </div>
    <el-input :model-value="text" type="textarea" :rows="14" readonly
      style="font-family:ui-monospace,Menlo,Consolas,monospace" />
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">关闭</el-button>
      <el-button type="primary" @click="copy">复制文字</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed } from 'vue'
import { ElMessage } from 'element-plus'
import { buildExplanation } from '../utils/explain'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  row: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue'])

const text = computed(() => (props.row ? buildExplanation(props.row) : ''))

// http 环境下 navigator.clipboard 不可用（内网多为 http），需保留 execCommand 兜底，
// 否则点了复制没有任何反馈，用户只能手动选中。
const copy = async () => {
  const value = text.value
  if (!value) return
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(value)
    } else {
      const ta = document.createElement('textarea')
      ta.value = value
      ta.setAttribute('readonly', '')
      ta.style.position = 'fixed'
      ta.style.left = '-9999px'
      document.body.appendChild(ta)
      ta.select()
      document.execCommand('copy')
      document.body.removeChild(ta)
    }
    ElMessage.success('已复制，可直接粘贴发送')
  } catch (e) {
    ElMessage.warning('复制失败，请手动选中文字复制')
  }
}
</script>

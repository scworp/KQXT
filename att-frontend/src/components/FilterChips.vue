<template>
  <div v-if="items && items.length" class="active-filter-bar">
    <span class="af-label">当前条件</span>
    <el-tag v-for="(it, i) in items" :key="i" :type="it.type || 'info'" size="small" effect="plain" class="af-tag">
      <span v-if="it.label" class="af-key">{{ it.label }}：</span>{{ it.value }}
    </el-tag>
  </div>
</template>

<script setup>
// 列表页统一「已选条件」展示条：只读展示，不负责修改/清空（由各页筛选控件维护）
defineProps({
  items: { type: Array, default: () => [] }
})
</script>

<style scoped>
.active-filter-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin: 0 0 12px;
  font-size: 12px;
}
.af-label { color: var(--el-text-color-secondary); margin-right: 2px; }
.af-key { color: var(--el-text-color-secondary); }
.af-tag { max-width: 100%; }
</style>

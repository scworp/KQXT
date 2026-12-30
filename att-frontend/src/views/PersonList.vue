<template>
  <el-card shadow="never">
    <PersonManagePanel />
  </el-card>
</template>

<script setup>
/**
 * 人员管理：全局跨部门视图。
 * 人员列表、编辑/离职/启停/恢复、批量导入与花名册导出统一由 PersonManagePanel 提供，
 * 与部门管理页右侧共用同一份实现，避免两处口径漂移。
 */
import PersonManagePanel from '../components/PersonManagePanel.vue'
</script>

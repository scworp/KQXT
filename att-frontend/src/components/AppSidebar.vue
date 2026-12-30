<template>
  <div class="sidebar" :class="{ 'is-collapsed': collapsed }">
    <div class="app-brand" :class="{ 'is-collapsed': collapsed }">
      <template v-if="collapsed">
        <img v-if="logo" class="app-brand__logo is-collapsed" :src="logo" alt="系统 LOGO" />
        <span v-else>{{ (title || '考').substring(0, 1) }}</span>
      </template>
      <div v-else class="app-brand__inner" :style="{ fontSize }">
        <img v-if="logo" class="app-brand__logo" :src="logo" alt="系统 LOGO" />
        <div class="app-brand__text">
          <div class="app-brand__main">{{ parts.main }}</div>
          <div v-if="parts.sub" class="app-brand__sub">{{ parts.sub }}</div>
        </div>
      </div>
    </div>
    <div class="app-menu-scroll">
      <el-menu :default-active="$route.path" router background-color="#304156" text-color="#bfcbd9"
        active-text-color="#ffffff" :collapse="collapsed" :collapse-transition="false" class="app-menu">
        <template v-for="g in groups" :key="g.title">
          <el-menu-item-group v-if="g.items.length">
            <template #title><span v-if="!collapsed" class="group-title">{{ g.title }}</span></template>
            <el-menu-item v-for="r in g.items" :key="r.path" :index="r.path" :title="collapsed ? r.title : undefined">
              <el-icon><component :is="r.icon" /></el-icon>
              <template #title>{{ r.title }}</template>
            </el-menu-item>
          </el-menu-item-group>
        </template>
      </el-menu>
    </div>
  </div>
</template>

<script setup>
// 侧栏主体：桌面固定在左侧，手机端放进抽屉复用同一份代码（避免两套菜单走偏）
import { computed } from 'vue'
import { splitSystemTitle } from '../utils/branding'

const props = defineProps({
  collapsed: { type: Boolean, default: false },
  title: { type: String, default: '' },
  logo: { type: String, default: '' },
  fontSize: { type: String, default: '18px' },
  groups: { type: Array, default: () => [] }
})
// 与登录页同一断行规则：主体名 + 业务后缀（「考勤管理系统」）分两行，字号由 Layout 按主体名长度下发
const parts = computed(() => splitSystemTitle(props.title))
</script>

<style scoped>
.sidebar {
  height: 100%;
  background: #304156;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
/* 品牌区固定顶部，菜单区独立滚动（小屏不再裁剪） */
.app-menu-scroll {
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
  scrollbar-width: thin;
  scrollbar-color: #4a5a6a transparent;
  -webkit-overflow-scrolling: touch;
}
.app-menu-scroll::-webkit-scrollbar { width: 5px; }
.app-menu-scroll::-webkit-scrollbar-thumb { background: #4a5a6a; border-radius: 3px; }

/* 菜单密度：行高 44px，16 项 + 6 组标题在 900px 高度屏内尽量不滚动且保留可点面积 */
.app-menu {
  border-right: none;
  padding-top: 4px;
  --el-menu-item-height: 44px;
}
.app-menu :deep(.el-menu-item) {
  font-size: 14px;
  margin: 2px 8px;
  border-radius: 6px;
}
.app-menu :deep(.el-menu-item:hover) { background: #263445; }
.app-menu :deep(.el-menu-item-group__title) { padding: 10px 0 4px 20px !important; }
.app-menu :deep(.el-menu-item-group + .el-menu-item-group) {
  border-top: 1px solid rgba(255, 255, 255, .07);
  margin-top: 4px;
  padding-top: 2px;
}
/* 折叠态：分组标题不占位，仅保留图标 + 悬停原生提示 */
.app-menu.el-menu--collapse :deep(.el-menu-item-group__title) { display: none; }
.app-menu.el-menu--collapse :deep(.el-menu-item + .el-menu-item-group),
.app-menu.el-menu--collapse :deep(.el-menu-item-group + .el-menu-item-group) { border-top: 1px solid rgba(255, 255, 255, .07); margin-top: 4px; padding-top: 2px; }

/* 活动态：左侧指示条 + 底色高亮（原来只有文字变色，选中不明显） */
.app-menu :deep(.el-menu-item.is-active) {
  background: #1f2d3d;
  box-shadow: inset 3px 0 0 #409eff;
}

/* 分组标题：加字距，弱化但保持可读（对比度略高于原 #6b7d8f） */
.group-title {
  font-size: 11px;
  letter-spacing: 1.5px;
  color: #8a9db0;
}

/* 系统名称区：允许换行、高度自适应（原来 nowrap + overflow:hidden 会把长名称裁掉） */
.app-brand {
  min-height: 60px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 10px 10px;
  color: #fff;
  font-size: 18px;
  font-weight: bold;
  text-align: center;
  line-height: 1.35;
  word-break: break-word;
  overflow-wrap: anywhere;
  border-bottom: 1px solid #1f2d3d;
  box-sizing: border-box;
  flex: none;
}
.app-brand__inner {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  line-height: 1.32;
}
.app-brand__text { flex: 1; min-width: 0; }
.app-brand__logo {
  width: 36px; height: 36px; flex: none;
  object-fit: contain; border-radius: 4px;
}
.app-brand__logo.is-collapsed { width: 36px; height: 36px; }
.app-brand__main {
  font-weight: bold;
  word-break: break-word;
}
/* 副行：业务后缀略小、加字距、颜色稍浅，与登录页主副层次保持一致 */
.app-brand__sub {
  margin-top: 3px;
  font-size: .82em;
  font-weight: 600;
  letter-spacing: 2px;
  color: rgba(255, 255, 255, .72);
  word-break: break-word;
}
.app-brand.is-collapsed {
  padding: 0;
  font-size: 20px;
}
</style>

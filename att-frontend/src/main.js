import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
// 必须在 Element 样式之后：窄屏布局覆盖默认固定宽度
import './styles/responsive.css'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'
import App from './App.vue'
import router from './router'
import { hasPerm } from './utils/perm'

const app = createApp(App)
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, component)
}
// v-perm="'record.delete'" 或 v-perm="['a','b']"：无权限时移除元素
app.directive('perm', {
  mounted(el, binding) {
    const need = Array.isArray(binding.value) ? binding.value : [binding.value]
    if (!need.some(hasPerm) && el.parentNode) el.parentNode.removeChild(el)
  }
})
app.use(ElementPlus, { locale: zhCn })
app.use(router)
app.mount('#app')

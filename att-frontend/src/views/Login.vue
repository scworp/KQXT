<template>
  <div class="login-container">
    <div class="login-box">
      <div v-if="logo" class="login-logo"><img :src="logo" alt="系统 LOGO" /></div>
      <div class="login-title">
        <div class="login-title__main">{{ titleParts.main }}</div>
        <div v-if="titleParts.sub" class="login-title__sub">{{ titleParts.sub }}</div>
      </div>
      <el-form :model="form" @submit.prevent="handleLogin" label-width="0">
        <el-form-item>
          <el-input v-model="form.username" placeholder="用户名" size="large" prefix-icon="User" />
        </el-form-item>
        <el-form-item>
          <el-input v-model="form.password" type="password" placeholder="密码" size="large" prefix-icon="Lock" show-password @keyup.enter="handleLogin" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" size="large" style="width:100%" :loading="loading" @click="handleLogin">登 录</el-button>
        </el-form-item>
      </el-form>
      <div class="login-hint">
        账号由管理员统一分配；首次登录请及时修改初始密码
      </div>
    </div>
    <div class="login-copyright">{{ footerText }}</div>
  </div>
</template>

<script setup>
import { ref, reactive, computed } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import api from '../api'
import { applyFavicon, fallbackCopyright, getCachedLogo, setCachedLogo, splitSystemTitle } from '../utils/branding'

const router = useRouter()
const loading = ref(false)
const form = reactive({ username: '', password: '' })
// 系统 LOGO：超管在「系统设置」自定义；未设置时不显示图标，只留标题文字
const logo = ref(getCachedLogo())
applyFavicon(logo.value)
// 系统名称：登录前公开读取（超管可在「系统设置」自定义，如"××单位考勤系统"）
const systemTitle = ref(localStorage.getItem('att_system_name') || '考勤系统')
// 标题断行：系统名称（如「××单位考勤管理系统」）在业务后缀前拆两行，
// 避免自动折行把「管理」等词拆开；无前缀或短名（默认「考勤系统」）仍单行居中
const titleParts = computed(() => splitSystemTitle(systemTitle.value))
const copyright = ref(localStorage.getItem('att_copyright') || '')
const footerText = computed(() => copyright.value || fallbackCopyright(systemTitle.value))
api.config.getPublic().then(r => {
  if (!r) return
  logo.value = r.logo || ''
  setCachedLogo(logo.value)
  if (r.systemName) {
    systemTitle.value = r.systemName
    localStorage.setItem('att_system_name', r.systemName)
    document.title = r.systemName
  }
  if (r.copyright) {
    copyright.value = r.copyright
    localStorage.setItem('att_copyright', r.copyright)
  }
}).catch(() => {})
// 记住用户名（只记账号不记密码），下次登录自动填充
form.username = localStorage.getItem('att_last_username') || ''

const handleLogin = async () => {
  if (!form.username || !form.password) { ElMessage.warning('请输入用户名和密码'); return }
  loading.value = true
  try {
    const res = await api.auth.login(form)
    localStorage.setItem('att_token', res.token)
    localStorage.setItem('att_user', JSON.stringify(res))
    localStorage.setItem('att_last_username', form.username)
    ElMessage.success('登录成功')
    router.push('/dashboard')
  } catch (e) {
    // error already handled by interceptor
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-container {
  position: relative;
  min-height: 100vh;
  min-height: 100dvh;
  display: flex; align-items: center; justify-content: center;
  background: linear-gradient(135deg, #667eea, #764ba2);
  padding: 20px 20px 48px;
}
.login-copyright {
  position: absolute; left: 0; right: 0; bottom: 14px;
  padding: 0 16px; text-align: center;
  font-size: 12px; color: rgba(255, 255, 255, .85); line-height: 1.6;
  word-break: break-word;
}
.login-box {
  width: min(380px, 100%); padding: 40px; background: #fff; border-radius: 12px;
  box-shadow: 0 20px 60px rgba(0,0,0,.15);
}
.login-logo { text-align: center; margin-bottom: 16px; }
.login-logo img {
  display: block; margin: 0 auto; max-width: 120px; max-height: 64px;
  width: auto; height: auto; object-fit: contain;
}
.login-title { text-align: center; margin-bottom: 30px; color: #333; line-height: 1.4; word-break: break-word; }
.login-title__main { font-size: 24px; font-weight: bold; }
.login-title__sub { font-size: 20px; font-weight: bold; letter-spacing: 2px; color: #555; margin-top: 4px; }
.login-hint { margin-top: 20px; font-size: 12px; color: #999; text-align: center; line-height: 1.8; }

/* 手机：去掉居中留白，避免表单被键盘顶出可视区 */
@media (max-width: 640px) {
  .login-container { padding: 16px; align-items: flex-start; padding-top: 12vh; }
  .login-box { padding: 26px 18px; }
  .login-title { margin-bottom: 22px; }
  .login-title__main { font-size: 20px; }
  .login-title__sub { font-size: 17px; letter-spacing: 1.5px; }
}
</style>

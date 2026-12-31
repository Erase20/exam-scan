<template>
  <div class="login-page">
    <div class="login-card">
      <div class="login-logo">📄</div>
      <h2 class="login-title">试卷智能识别系统</h2>
      <div class="login-sub">请登录后使用</div>
      <div class="login-form">
        <el-input v-model="username" size="large" placeholder="账号" autocomplete="username"
                  clearable @keyup.enter="submit" />
        <el-input v-model="password" size="large" type="password" show-password placeholder="密码"
                  autocomplete="current-password" @keyup.enter="submit" />
        <el-button type="primary" size="large" class="login-btn" :loading="loading" @click="submit">
          登 录
        </el-button>
      </div>
      <div class="login-tip">请使用管理员分配的账号登录，登录状态保留 30 天</div>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import http from '../api'
import { setAuthUser } from '../utils/auth'

const route = useRoute()
const router = useRouter()
const username = ref(localStorage.getItem('examAuthUser') || 'admin')
const password = ref('')
const loading = ref(false)

async function submit() {
  if (loading.value) return
  if (!username.value.trim() || !password.value) {
    ElMessage.warning('请输入账号和密码')
    return
  }
  loading.value = true
  try {
    const d = await http.post('/auth/login', { username: username.value.trim(), password: password.value })
    setAuthUser({ username: d.username })
    localStorage.setItem('examAuthUser', d.username)
    const redirect = route.query.redirect
    const target = typeof redirect === 'string' && redirect.startsWith('/') && !redirect.startsWith('//')
      ? redirect : '/'
    router.replace(target)
  } catch (e) {
    // 错误提示由请求拦截器统一展示
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 20px;
  box-sizing: border-box;
  background: linear-gradient(135deg, #1f2d3d 0%, #2b4a67 55%, #3a6ea5 100%);
}
.login-card {
  width: 100%;
  max-width: 380px;
  background: #fff;
  border-radius: 14px;
  padding: 34px 30px 26px;
  box-sizing: border-box;
  box-shadow: 0 18px 50px rgba(0, 0, 0, .28);
  text-align: center;
}
.login-logo { font-size: 40px; line-height: 1; margin-bottom: 8px; }
.login-title { margin: 0; font-size: 21px; color: #1f2d3d; font-weight: 700; }
.login-sub { margin: 8px 0 24px; font-size: 13px; color: #909399; }
.login-form { display: flex; flex-direction: column; gap: 14px; }
.login-btn { width: 100%; margin-top: 4px; letter-spacing: 4px; }
.login-tip { margin-top: 18px; font-size: 12px; color: #a8abb2; line-height: 1.6; }
@media (max-width: 480px) {
  .login-card { padding: 28px 20px 22px; border-radius: 12px; }
}
</style>

import axios from 'axios'
import { computed, reactive } from 'vue'
import { clearAuthUser, redirectToLogin } from '../utils/auth'

const http = axios.create({ baseURL: '/api', timeout: 180000 })

http.interceptors.response.use(
  resp => {
    const d = resp.data
    if (d && typeof d.code === 'number') {
      if (d.code !== 0) {
        ElMessage.error(d.message || '请求失败')
        return Promise.reject(new Error(d.message))
      }
      return d.data
    }
    return d
  },
  err => {
    const status = err.response?.status
    const url = String(err.config?.url || '')
    if (status === 401) {
      clearAuthUser()
      // /auth/me 由路由守卫处理跳转；其余接口登录过期时直接回登录页
      if (!url.startsWith('/auth/')) {
        redirectToLogin()
      } else if (!url.startsWith('/auth/me')) {
        ElMessage.error(err.response?.data?.message || '登录已过期，请重新登录')
      }
      return Promise.reject(err)
    }
    ElMessage.error(err.response?.data?.message || err.message || '网络错误')
    return Promise.reject(err)
  }
)

export default http

// 内置题型顺序与后端 QuestionType.displayOrder 一致：填空→判断→选择→解答→实验→作图→计算→其他
// 自定义题型由 loadQuestionTypes() 从后端动态追加到同一个响应式对象，所有页面下拉与标签自动生效
const BUILTIN_Q_TYPE_LABELS = {
  FILL: '填空题', JUDGE: '判断题', CHOICE: '选择题', ANSWER: '解答题',
  EXPERIMENT: '实验探究题', DRAW: '作图题', CALC: '计算题', OTHER: '其他',
}
export const Q_TYPE_LABELS = reactive({ ...BUILTIN_Q_TYPE_LABELS })
export const Q_TYPE_OPTIONS = computed(() =>
  Object.entries(Q_TYPE_LABELS).map(([code, label]) => ({ code, label })))

/** 从后端加载题型字典（内置 + 自定义），保持内置题型不变 */
export async function loadQuestionTypes() {
  try {
    const list = await http.get('/question-types/list')
    const customCodes = new Set()
    for (const o of list || []) {
      if (!o.builtin && o.code) {
        Q_TYPE_LABELS[o.code] = o.label
        customCodes.add(o.code)
      }
    }
    for (const k of Object.keys(Q_TYPE_LABELS)) {
      if (!(k in BUILTIN_Q_TYPE_LABELS) && !customCodes.has(k)) delete Q_TYPE_LABELS[k]
    }
  } catch (e) { /* 启动阶段加载失败时保留内置题型，不打断页面 */ }
}

export const DIFF_LABELS = { 1: '容易', 2: '较易', 3: '中等', 4: '较难', 5: '困难' }

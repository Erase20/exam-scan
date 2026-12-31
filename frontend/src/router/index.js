import { createRouter, createWebHistory } from 'vue-router'
import { isMobile } from '../utils/mobile'
import { authState, clearAuthUser, setAuthUser } from '../utils/auth'
import http from '../api'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', component: () => import('../views/LoginView.vue'), meta: { plain: true, public: true } },
    { path: '/', component: () => import('../views/Dashboard.vue') },
    { path: '/scan', component: () => import('../views/ScanView.vue') },
    { path: '/questions', component: () => import('../views/QuestionBank.vue') },
    { path: '/question-types', component: () => import('../views/QuestionTypeManage.vue') },
    { path: '/question/:id', component: () => import('../views/QuestionView.vue') },
    { path: '/import', component: () => import('../views/DocumentImport.vue') },
    { path: '/papers', component: () => import('../views/PaperBuilder.vue') },
    { path: '/papers/:id', component: () => import('../views/PaperDetail.vue') },
    { path: '/sheets', component: () => import('../views/SheetList.vue') },
    { path: '/grading', component: () => import('../views/GradingView.vue') },
    { path: '/grading-stats', component: () => import('../views/GradingStats.vue') },
    { path: '/students', component: () => import('../views/StudentView.vue') },
    // 手机端专属页面：无侧栏独立布局
    { path: '/m', component: () => import('../views/MobileHome.vue'), meta: { plain: true } },
    { path: '/m/grade', component: () => import('../views/MobileGrade.vue'), meta: { plain: true } },
    { path: '/m/review', component: () => import('../views/MobileReview.vue'), meta: { plain: true } },
    { path: '/m/stats', component: () => import('../views/MobileStats.vue'), meta: { plain: true } },
    { path: '/m/scan', component: () => import('../views/MobileScan.vue'), meta: { plain: true } },
  ],
})

// 登录守卫：除登录页外都需要已登录（Cookie 会话，通过 /auth/me 校验）
router.beforeEach(async (to, from, next) => {
  if (to.meta.public) {
    next()
    return
  }
  if (!authState.checked || !authState.user) {
    try {
      const me = await http.get('/auth/me')
      setAuthUser(me)
    } catch (e) {
      clearAuthUser()
      next({ path: '/login', query: { redirect: to.fullPath } })
      return
    }
  }
  // 手机访问站点首页时自动进手机版主页；手机版里点「完整电脑版界面」（写入 pcPref）后不再跳转
  if (to.path === '/' && isMobile() && !sessionStorage.getItem('pcPref')) {
    next('/m')
  } else {
    next()
  }
})

export default router

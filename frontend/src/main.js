import { createApp } from 'vue'
import { ElLoading, provideGlobalConfig } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import App from './App.vue'
import router from './router'
import './styles/global.css'

const app = createApp(App)
app.use(router)
app.use(ElLoading)
provideGlobalConfig({ locale: zhCn }, app, true)
router.isReady().then(() => app.mount('#app'))

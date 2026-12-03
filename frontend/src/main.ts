import { createApp } from 'vue'
import { createPinia } from 'pinia'
import {
  ElAlert, ElButton, ElConfigProvider, ElDatePicker, ElDialog, ElIcon,
  ElInput, ElInputNumber, ElMessage, ElOption, ElRate, ElSelect, ElSwitch,
  ElTable, ElTableColumn, ElTag,
} from 'element-plus'
import 'element-plus/dist/index.css'
import './assets/site.css'
import App from './App.vue'
import { configureSession } from './http'
import { router } from './router'
import { useSessionStore } from './stores/session'

const app = createApp(App)
const pinia = createPinia()
app.use(pinia)
for (const plugin of [
  ElAlert, ElButton, ElConfigProvider, ElDatePicker, ElDialog,
  ElIcon, ElInput, ElInputNumber, ElOption, ElRate, ElSelect, ElSwitch,
  ElTable, ElTableColumn, ElTag,
]) app.use(plugin)

const auth = useSessionStore(pinia)
configureSession(() => auth.token, () => {
  auth.clear()
  const route = router.currentRoute.value
  if (route.meta.access) {
    ElMessage.warning('会话已失效，请重新登录')
    void router.replace({
      name: 'login',
      query: { redirect: route.fullPath, ...(route.path.startsWith('/admin') && { portal: 'admin' }) },
    })
  }
})
app.use(router)
app.mount('#app')

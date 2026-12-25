import { createApp } from 'vue'
import App from './App.vue'
import { router } from './router'
import './style.css'
import { initializePreferences } from './lib/preferences'
import UiSelect from './components/UiSelect.vue'
import './enterprise-ui.css'

// 统一解析浏览器偏好；损坏记录不会阻断启动，系统主题变化也能即时生效。
initializePreferences()

// 独立 Vue 3 平台入口；路由懒加载保持业务模块分离。
createApp(App).component('UiSelect', UiSelect).use(router).mount('#app')

import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import App from './App.vue'
import { i18n } from './i18n'

// Element Plus 的语言包由 App.vue 根节点的 <el-config-provider :locale> 提供，
// 这样切换语言时组件库文案（分页、空状态、日期选择等）能跟着实时变化。
const app = createApp(App)
app.use(i18n)
app.use(ElementPlus)
app.mount('#app')

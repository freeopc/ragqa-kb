// 管理用户登录会话（前端侧状态）：令牌与用户名持久化到 localStorage，
// 响应式暴露给各组件（无 Pinia，用模块级 reactive 即满足跨组件共享）。
import { reactive } from 'vue'

// 与旧项目（ragqa_admin_*）区分开：两个前端同源部署时登录态互不覆盖
const TOKEN_KEY = 'ragkb_admin_token'
const NAME_KEY = 'ragkb_admin_name'

export const auth = reactive({
  token: localStorage.getItem(TOKEN_KEY) || '',
  username: localStorage.getItem(NAME_KEY) || '',
})

// 全局登录 / 修改密码对话框开关：任意组件都可拉起
export const ui = reactive({ loginVisible: false, pwdVisible: false })

export function isLoggedIn() {
  return !!auth.token
}

export function getToken() {
  return auth.token
}

export function setSession(token, username) {
  auth.token = token
  auth.username = username || ''
  localStorage.setItem(TOKEN_KEY, auth.token)
  localStorage.setItem(NAME_KEY, auth.username)
}

export function clearSession() {
  auth.token = ''
  auth.username = ''
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(NAME_KEY)
}

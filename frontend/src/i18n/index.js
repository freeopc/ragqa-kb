// 多语言基础设施：语言探测、持久化、Element Plus 语言包联动。
// 目前支持简体中文（默认）与英文；新增语言只需在 SUPPORTED_LOCALES 与 messages 里各加一项。
import { computed } from 'vue'
import { createI18n } from 'vue-i18n'
import elementZhCn from 'element-plus/es/locale/lang/zh-cn'
import elementEn from 'element-plus/es/locale/lang/en'
import zhCN from './messages/zh-CN'
import en from './messages/en'

const STORAGE_KEY = 'ragkb_lang'
const FALLBACK = 'zh-CN'

/**
 * 受支持的语言：value 用于 i18n 与 Accept-Language，epLocale 为 Element Plus 的语言包，
 * short 为顶栏切换器上的紧凑写法（语言名用其自身写法，不随当前语言变化）。
 */
export const SUPPORTED_LOCALES = [
  { value: 'zh-CN', label: '简体中文', short: '中文', epLocale: elementZhCn },
  { value: 'en', label: 'English', short: 'EN', epLocale: elementEn },
]

/** 浏览器语言 → 受支持语言；无法匹配时回落简体中文 */
function detectLocale() {
  const saved = localStorage.getItem(STORAGE_KEY)
  if (saved && SUPPORTED_LOCALES.some((l) => l.value === saved)) {
    return saved
  }
  const candidates = navigator.languages && navigator.languages.length
    ? navigator.languages
    : [navigator.language || '']
  for (const tag of candidates) {
    const lower = String(tag).toLowerCase()
    if (lower.startsWith('zh')) return 'zh-CN'
    if (lower.startsWith('en')) return 'en'
  }
  return FALLBACK
}

export const i18n = createI18n({
  legacy: false,
  globalInjection: true,
  locale: detectLocale(),
  fallbackLocale: FALLBACK,
  messages: { 'zh-CN': zhCN, en },
})

/** 当前语言（响应式），供组件模板绑定 */
export const locale = i18n.global.locale

/** Element Plus 当前语言包，配合 <el-config-provider :locale> 使用 */
export const elementLocale = computed(
  () => (SUPPORTED_LOCALES.find((l) => l.value === locale.value) || SUPPORTED_LOCALES[0]).epLocale,
)

/** 非组件环境（api.js 等）取词条用 */
export function translate(key, params) {
  return i18n.global.t(key, params)
}

/** 切换语言：更新 i18n、Element Plus 语言包、<html lang> 与页面标题，并持久化 */
export function setLocale(value) {
  if (!SUPPORTED_LOCALES.some((l) => l.value === value)) {
    return
  }
  locale.value = value
  localStorage.setItem(STORAGE_KEY, value)
  syncDocument()
}

/** 页面标题与 <html lang> 跟随语言，二者都不需要重新挂载组件即可生效 */
function syncDocument() {
  document.documentElement.lang = locale.value
  document.title = i18n.global.t('app.title')
}

syncDocument()

// 浏览器标签页切回时语言可能被其他标签页改过，这里保持同步
window.addEventListener('storage', (e) => {
  if (e.key === STORAGE_KEY && e.newValue && e.newValue !== locale.value) {
    setLocale(e.newValue)
  }
})

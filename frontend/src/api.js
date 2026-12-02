// 部署在反向代理 /kb/ 前缀下，后端 context-path=/kb，故所有接口前缀为 /kb/api/rag
const BASE = '/kb/api/rag'

// 管理用户会话（登录令牌）相关工具
import { getToken, clearSession, ui } from './auth'
import { locale, translate } from './i18n'

/**
 * 后端按 Accept-Language 决定返回文案的语言。
 * EventSource 无法自定义请求头，SSE 接口改用 lang 查询参数（见 langQuery）。
 */
function langHeaders(extra) {
  return { 'Accept-Language': locale.value, ...(extra || {}) }
}

/** SSE 等无法带请求头的接口用查询参数声明语言 */
function langQuery() {
  return `&lang=${encodeURIComponent(locale.value)}`
}

// 当前会话 ID：多会话模式下由用户选择/新建决定，可变（不再是页面级固定值）。
// 新建会话前为 null，切到某会话则赋值其 conversationId。
let currentConversationId = null
export function getConversationId() { return currentConversationId }
export function setConversationId(id) { currentConversationId = id }

// 用户标识：按用户隔离会话列表；可从查询参数或 header 覆盖
const USERNAME = new URLSearchParams(location.search).get('user') || 'anonymous'
function withUser(options = {}) {
  return { ...options, headers: { ...(options.headers || {}), 'X-User-Name': USERNAME } }
}

async function request(url, options) {
  const res = await fetch(url, { ...options, headers: langHeaders(options?.headers) })
  if (!res.ok) {
    let detail = res.statusText
    try {
      const body = await res.json()
      detail = body.message || body.error || detail
    } catch {
      /* ignore parsing failure */
    }
    // 管理接口返回 401（未登录 / 令牌过期）：清空本地会话并拉起登录对话框；
    // 登录接口自身的失败（如密码错误）通过 skipAuthRedirect 跳过该处理，避免误弹框
    if (res.status === 401 && !options?.skipAuthRedirect) {
      clearSession()
      ui.loginVisible = true
    }
    throw new Error(translate('api.requestFailed', { status: res.status, detail }))
  }
  return res.json()
}

// ---------- 管理用户登录 ----------

/** 管理登录：{username, password} → {token, username, displayName, expireAt} */
export function login(username, password) {
  return request(`${BASE}/auth/login`, {
    method: 'POST',
    skipAuthRedirect: true, // 密码错误等登录失败不应弹框，由登录对话框自己提示
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  })
}

/** 管理登出：使当前令牌失效（后端内存会话删除）。 */
export function logout() {
  const t = getToken()
  return request(`${BASE}/auth/logout`, {
    method: 'POST',
    skipAuthRedirect: true,
    headers: t ? { Authorization: `Bearer ${t}` } : {},
  })
}

/** 会话校验：令牌有效返回 {username}，无效返回 null（用于页面加载时探测本地会话是否仍有效）。 */
export async function fetchMe() {
  const t = getToken()
  if (!t) return null
  try {
    return await request(`${BASE}/auth/me`, {
      skipAuthRedirect: true,
      headers: { Authorization: `Bearer ${t}` },
    })
  } catch {
    return null
  }
}

/** 修改当前管理员的密码（需登录）：{oldPassword, newPassword} → {ok:true} */
export function changePassword(oldPassword, newPassword) {
  return request(`${BASE}/auth/change-password`, withAdmin({
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ oldPassword, newPassword }),
  }))
}

/** 给管理接口的请求附带登录令牌（Authorization: Bearer <token>）。 */
function withAdmin(options = {}) {
  const t = getToken()
  if (!t) return options
  return { ...options, headers: { ...(options.headers || {}), Authorization: `Bearer ${t}` } }
}

/** 创建会话：带首问问答让 LLM 生成标题，返回 Conversation */
export function createConversation(question) {
  return request(`${BASE}/conversations`, withUser({
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ question }),
  }))
}

/** 最近会话列表（按最后活动倒序，用户隔离） */
export function fetchConversations() {
  return request(`${BASE}/conversations`, withUser())
}

/** 重命名会话标题 */
export function renameConversation(conversationId, title) {
  return request(`${BASE}/conversations/${encodeURIComponent(conversationId)}`, withUser({
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title }),
  }))
}

/** 加载某会话的历史消息（进入会话时回显） */
export function fetchConversationMessages(conversationId) {
  return request(`${BASE}/conversations/${encodeURIComponent(conversationId)}/messages`)
}

/** 删除会话及其消息 */
export function deleteConversation(conversationId) {
  return request(`${BASE}/conversations/${encodeURIComponent(conversationId)}`, withUser({
    method: 'DELETE',
  }))
}

/** 当前标题订阅的 EventSource（供主动关闭，避免切换会话时连接悬挂） */
let activeTitleEs = null

/**
 * 订阅某会话的标题生成完成通知（SSE）。
 * 后台命名一完成即推送 {"t":"新标题"} 并关闭连接；标题已定稿则立即结束。
 * onTitle(title) 收到标题时回调；流结束或出错时 resolve。
 */
export function subscribeTitle(conversationId, onTitle) {
  return new Promise((resolve) => {
    const es = new EventSource(`${BASE}/conversations/${encodeURIComponent(conversationId)}/title-stream`)
    activeTitleEs = es
    es.onmessage = (e) => {
      let text = ''
      try {
        text = JSON.parse(e.data).t || ''
      } catch {
        text = e.data || ''
      }
      if (text) onTitle(text)
      es.close()
      if (activeTitleEs === es) activeTitleEs = null
      resolve()
    }
    es.onerror = () => {
      es.close()
      if (activeTitleEs === es) activeTitleEs = null
      resolve()
    }
  })
}

/** 主动关闭当前标题订阅连接（切换/新建会话时调用） */
export function stopTitleStream() {
  if (activeTitleEs) {
    activeTitleEs.close()
    activeTitleEs = null
  }
}

/** 基于知识库检索问答 */
export function askQuestion(question, kbId) {
  const qs = encodeURIComponent(question)
  const cid = getConversationId() || 'temp'
  const kb = kbId != null ? `&kbId=${encodeURIComponent(kbId)}` : ''
  return request(`${BASE}/chat?question=${qs}&conversationId=${cid}${kb}`, withUser())
}

/**
 * 流式问答（SSE）。每收到一个 token 片段调用 onChunk(text)；流结束 resolve。
 * 使用浏览器原生 EventSource 读取。走相对路径（开发态经 vite 代理转发到 8080，
 * 生产态同源），统一请求来源、无需 CORS。
 * kbId 为 null/undefined 时跨全部知识库检索。
 */
export function askQuestionStream(question, onChunk, kbId, onSources) {
  const cid = getConversationId() || 'temp'
  const kb = kbId != null ? `&kbId=${encodeURIComponent(kbId)}` : ''
  return new Promise((resolve, reject) => {
    let errored = false
    const es = new EventSource(`${BASE}/chat/stream?question=${encodeURIComponent(question)}&conversationId=${cid}${kb}${langQuery()}`)
    es.onmessage = (e) => {
      // 后端把每个 token 包成 JSON 下发（值以 { 开头，抑制 EventSource 按 SSE 规范剥离
      // data: 值前导空格，避免英文空格丢失，如 Idon'tknow.）。此处取出还原后的原始 token。
      let payload
      try {
        payload = JSON.parse(e.data)
      } catch {
        payload = null
      }
      // 回答结束后服务端补发一条 {sources:[...]}，告知这段回答来自哪几篇文章
      if (payload && Array.isArray(payload.sources)) {
        if (onSources) onSources(payload.sources)
        return
      }
      // 生成过程出错时服务端补发 {error:"..."}（业务异常在流内下传，不再返回 500）
      if (payload && payload.error) {
        errored = true
        es.close()
        reject(new Error(payload.error))
        return
      }
      const text = payload ? payload.t : e.data
      if (text) onChunk(text)
    }
    es.onerror = () => {
      // 无条件关闭并结束，避免 EventSource 在连接失败时自动重连（每次重连都会重新跑完整 RAG 链路）
      es.close()
      if (errored) return
      resolve()
    }
  })
}

/** 将文本块写入指定知识库向量库 */
export function ingestTexts(texts, kbId) {
  const kb = kbId != null ? `?kbId=${encodeURIComponent(kbId)}` : ''
  return request(`${BASE}/ingest${kb}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ texts }),
  })
}

/** 上传文档（PDF/Word/Text/HTML 等），解析后写入指定知识库 */
export async function uploadFiles(files, kbId) {
  const fd = new FormData()
  ;[...files].forEach((f) => fd.append('files', f))
  if (kbId != null) fd.append('kbId', kbId)
  const res = await fetch(`${BASE}/upload`, { method: 'POST', body: fd, headers: langHeaders() })
  let data = {}
  try {
    data = await res.json()
  } catch {
    /* 非 JSON 响应 */
  }
  if (!res.ok) {
    throw new Error(data.error || translate('api.uploadFailed', { status: res.status }))
  }
  return data
}

/** 分页查询已上传文件元信息（支持关键字与知识库过滤） */
export function fetchUploads({ keyword = '', kbId = null, page = 1, size = 10 } = {}) {
  const q = new URLSearchParams({ keyword, page, size })
  if (kbId != null && kbId !== '') q.set('kbId', kbId)
  return request(`${BASE}/uploads?${q.toString()}`)
}

/** 分页查询问答记录（支持关键字） */
export function fetchQuestions({ keyword = '', page = 1, size = 10 } = {}) {
  const q = new URLSearchParams({ keyword, page, size })
  return request(`${BASE}/questions?${q.toString()}`)
}

/** 把一条问答记录沉淀为知识写入向量库（问题+回答），返回 { status: added|skipped|notfound|empty } */
export function addAnswerToKnowledge(id, kbId) {
  const kb = kbId != null ? `?kbId=${encodeURIComponent(kbId)}` : ''
  return request(`${BASE}/questions/${encodeURIComponent(id)}/to-knowledge${kb}`, { method: 'POST' })
}

/** 全部知识库列表（按创建顺序） */
export function fetchKbs() {
  return request(`${BASE}/kbs`)
}

// ---------- 图片长廊 ----------

/**
 * 分页查询文档里抽出的图片资产。
 * @param {{kbId?:number|string, keyword?:string, sourceRef?:string, page?:number, size?:number}} params
 */
export function fetchImages({ kbId, keyword, sourceRef, page = 1, size = 30 } = {}) {
  const q = new URLSearchParams()
  if (kbId) q.set('kbId', kbId)
  if (keyword) q.set('keyword', keyword)
  if (sourceRef) q.set('sourceRef', sourceRef)
  q.set('page', page)
  q.set('size', size)
  return request(`${BASE}/images?${q.toString()}`)
}

/** 长廊的来源文档聚合（筛选下拉） */
export function fetchImageSources(kbId) {
  const q = kbId ? `?kbId=${encodeURIComponent(kbId)}` : ''
  return request(`${BASE}/images/sources${q}`)
}

/** 存量回填：重新抽取全部上传文件里的图片（需管理登录） */
export function extractImages() {
  return request(`${BASE}/images/maintenance/extract`, withAdmin({ method: 'POST' }))
}

/**
 * 启动图片 OCR（后台任务，立即返回进度）。
 * @param {number} limit 只处理前 N 张（0 = 全部），用于小批量试跑
 */
export function ocrImages(limit = 0) {
  return request(`${BASE}/images/maintenance/ocr?limit=${limit}`, withAdmin({ method: 'POST' }))
}

/** 查询 OCR 任务进度：running / done / total / failed / pending */
export function fetchOcrStatus() {
  return request(`${BASE}/images/ocr-status`, withAdmin())
}

/** 把已识别文字的图片重新写入向量库（问答来源可命中图片），返回写入块数 */
export function reindexImages() {
  return request(`${BASE}/images/maintenance/reindex`, withAdmin({ method: 'POST' }))
}

/** 知识库功能配置（deleteEnabled：删除开关，供前端控制删除按钮显隐） */
export function fetchKbSettings() {
  return request(`${BASE}/kbs/settings`)
}

/** 新建知识库（需管理登录） */
export function createKb(name, description) {
  return request(`${BASE}/kbs`, withAdmin({
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name, description }),
  }))
}

/** 修改知识库名称/描述（需管理登录） */
export function updateKb(id, name, description) {
  return request(`${BASE}/kbs/${encodeURIComponent(id)}`, withAdmin({
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name, description }),
  }))
}

/** 删除知识库（连带清除其向量块与上传记录，需管理登录） */
export function deleteKb(id) {
  return request(`${BASE}/kbs/${encodeURIComponent(id)}`, withAdmin({ method: 'DELETE' }))
}

/** 删除单条上传文件（连带清除其向量块、图谱与原文件，需管理登录） */
export function deleteUpload(id) {
  return request(`${BASE}/uploads/${encodeURIComponent(id)}`, withAdmin({ method: 'DELETE' }))
}

/** 维护任务：把所有已上传 PDF 按页重新解析入库，使来源可定位到页码（需管理登录，耗时较长） */
export function reindexPdf() {
  return request(`${BASE}/maintenance/reindex-pdf`, withAdmin({ method: 'POST' }))
}

/** 构造原文件下载地址 */
export function downloadUrl(storageRef) {
  return `${BASE}/file/${encodeURIComponent(storageRef)}`
}

/** 构造原文件内联预览地址（后端按扩展名给 Content-Type 并支持 Range） */
export function rawUrl(storageRef) {
  return `${BASE}/file/${encodeURIComponent(storageRef)}/raw`
}

/** CHM 目录树（后端解析 CHM 内置 hhc 得到 {items, entry}） */
export async function fetchChmToc(storageRef) {
  const res = await fetch(`${BASE}/file/${encodeURIComponent(storageRef)}/chm-toc`, { headers: langHeaders() })
  if (!res.ok) {
    throw new Error(translate('api.chmTocFailed', { status: res.status }))
  }
  return res.json()
}

/** CHM 内按片段查找页面：返回命中的页面相对路径（找不到为空串） */
export async function fetchChmLocate(storageRef, snippet) {
  const res = await fetch(
    `${BASE}/file/${encodeURIComponent(storageRef)}/chm-locate?q=${encodeURIComponent(snippet)}`,
    { headers: langHeaders() },
  )
  if (!res.ok) {
    throw new Error(translate('api.chmLocateFailed', { status: res.status }))
  }
  return res.json()
}

/** .xls 老格式的样式化预览数据（后端 POI 解析成与 exceljs 相同的渲染模型） */
export async function fetchXlsJson(storageRef) {
  const res = await fetch(`${BASE}/file/${encodeURIComponent(storageRef)}/xls-json`, { headers: langHeaders() })
  let data = {}
  try {
    data = await res.json()
  } catch {
    /* 非 JSON 响应 */
  }
  if (!res.ok || data.error) {
    throw new Error(data.error || translate('api.xlsReadFailed', { status: res.status }))
  }
  return data
}

/** CHM 内部页面/资源地址（按路径分段编码，保留 / 分隔，页面内相对链接才能解析） */
export function chmPageUrl(storageRef, pagePath) {
  const segs = String(pagePath || '').split('/').filter(Boolean).map(encodeURIComponent).join('/')
  return `${BASE}/file/${encodeURIComponent(storageRef)}/chm/${segs}`
}

/** 取原文件文本内容（纯文本类文件用，保留原始换行） */
export async function fetchRawText(storageRef) {
  const res = await fetch(rawUrl(storageRef), { headers: langHeaders() })
  if (!res.ok) {
    throw new Error(translate('api.readFileFailed', { status: res.status }))
  }
  return res.text()
}

/** 预览上传文件正文文本 */
export async function fetchPreview(storageRef) {
  const res = await fetch(
    `${BASE}/file/${encodeURIComponent(storageRef)}/preview?maxLen=20000`,
    { headers: langHeaders() },
  )
  let data = {}
  try {
    data = await res.json()
  } catch {
    /* 忽略非 JSON */
  }
  if (!res.ok) {
    throw new Error(data.error || translate('api.previewFailed', { status: res.status }))
  }
  return data
}

/** 启动服务器本地目录导入，返回 { jobId } */
export function startDirImport(path, extensions, recursive, kbId) {
  return request(`${BASE}/dir/import`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ path, extensions, recursive, kbId }),
  })
}

/** 查询目录导入任务进度 */
export async function fetchDirImport(jobId) {
  const res = await fetch(`${BASE}/dir/import/${encodeURIComponent(jobId)}`, { headers: langHeaders() })
  if (!res.ok) {
    if (res.status === 404) throw new Error(translate('api.dirJobNotFound'))
    throw new Error(translate('api.dirProgressFailed', { status: res.status }))
  }
  return res.json()
}

/** 目录导入功能的开放状态与路径白名单：{ enabled, baseDir } */
export function fetchDirImportSettings() {
  return request(`${BASE}/dir/import/settings`)
}

// ---------- 知识图谱（Neo4j / GraphRAG） ----------

/** 图谱状态：{ enabled, entities, relations, documents, uri } */
export function fetchGraphStatus() {
  return request(`${BASE}/graph/status`)
}

/**
 * 关键词检索子图：返回
 * { enabled, nodes:[{name,type,description,kbId,mentions}],
 *   edges:[{source,target,type,description,weight}] }
 * mentions 为引用该实体的文本块数，weight 为 1–10 的关系强度。
 */
export function searchGraph(keyword, kbId, limit = 60) {
  const q = new URLSearchParams({ keyword, limit: String(limit) })
  if (kbId != null) q.set('kbId', kbId)
  return request(`${BASE}/graph/search?${q.toString()}`)
}

/** 后台重建图谱（需管理登录）：重新解析已上传文件并抽取实体关系，返回 { status, files } */
export function rebuildGraph(kbId, maxFiles = 10) {
  const q = new URLSearchParams({ maxFiles: String(maxFiles) })
  if (kbId != null) q.set('kbId', kbId)
  return request(`${BASE}/graph/rebuild?${q.toString()}`, withAdmin({ method: 'POST' }))
}

/** 清空指定知识库的图谱数据（需管理登录）。 */
export function clearGraph(kbId) {
  return request(`${BASE}/graph?kbId=${encodeURIComponent(kbId)}`, withAdmin({ method: 'DELETE' }))
}

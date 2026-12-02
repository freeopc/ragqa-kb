<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Edit } from '@element-plus/icons-vue'
import ManagePage from './Manage.vue'
import GraphPage from './Graph.vue'
import LoginDialog from './LoginDialog.vue'
import PasswordDialog from './PasswordDialog.vue'
import DocumentPreview from './DocumentPreview.vue'
import ImageGallery from './ImageGallery.vue'
import LangSwitch from './components/LangSwitch.vue'
import { renderMarkdown } from './markdown.js'
import { elementLocale } from './i18n'
import { auth, ui, isLoggedIn, clearSession } from './auth'
import {
  askQuestionStream,
  getConversationId,
  setConversationId,
  createConversation,
  fetchConversations,
  renameConversation,
  fetchConversationMessages,
  deleteConversation,
  subscribeTitle,
  stopTitleStream,
  fetchKbs,
  logout,
  fetchMe,
  rawUrl,
} from './api'

// 页面切换：默认知识问答页，管理页与知识图谱页叠加其上。
// 'qa' 知识问答（默认） | 'manage' 管理 | 'graph' 知识图谱
const currentPage = ref('qa')

const { t } = useI18n()

// 知识库选择：null 表示「全部知识库」（跨库检索），否则只在该库内检索
const kbs = ref([])
const selectedKbId = ref(null)

async function loadKbs() {
  try {
    kbs.value = await fetchKbs()
    // 仅有默认知识库时默认选中，避免用户多此一举；多库时保持「全部知识库」便于跨库提问
    if (kbs.value.length === 1) {
      selectedKbId.value = kbs.value[0].id
    }
  } catch (e) {
    ElMessage.error(t('toast.loadKbFailed', { msg: e.message }))
  }
}

const messages = ref([])
const input = ref('')
const loading = ref(false)
const chatList = ref(null)

// 左侧最近对话列表
const conversations = ref([])

// 会话按最后活动时间分组（对齐 WeKnora 侧边栏的日期分桶）；分组名随语言实时变化
const CONV_BUCKETS = ['today', 'yesterday', 'last7Days', 'last30Days', 'lastYear', 'earlier']
const convBuckets = computed(
  () => CONV_BUCKETS.map((key) => ({ key, label: t(`conv.bucket.${key}`) })),
)

/** 按自然日差值分桶；时间缺失或无法解析时归入「更早」 */
function convBucket(time) {
    if (!time) return 'earlier'
    const date = new Date(time)
    if (Number.isNaN(date.getTime())) return 'earlier'
    const now = new Date()
    const today = new Date(now.getFullYear(), now.getMonth(), now.getDate())
    const day = new Date(date.getFullYear(), date.getMonth(), date.getDate())
    const diffDays = Math.round((today.getTime() - day.getTime()) / 86400000)
    if (diffDays <= 0) return 'today'
    if (diffDays === 1) return 'yesterday'
    if (diffDays <= 7) return 'last7Days'
    if (diffDays <= 30) return 'last30Days'
    if (diffDays <= 365) return 'lastYear'
    return 'earlier'
}

// 列表接口已按 updatedAt 倒序，这里只做分桶，保持组内原顺序
const conversationGroups = computed(() => {
    const buckets = new Map(convBuckets.value.map((b) => [b.key, []]))
    for (const conv of visibleConversations.value) {
        buckets.get(convBucket(conv.updatedAt || conv.createdAt))?.push(conv)
    }
    return convBuckets.value.filter((b) => buckets.get(b.key).length > 0)
        .map((b) => ({ ...b, items: buckets.get(b.key) }))
})

// 增量渲染：会话多时只先渲染最近一批，滚动到底部再追加，避免一次性创建大量 DOM
const CONV_PAGE_SIZE = 30
const convVisibleCount = ref(CONV_PAGE_SIZE)

const visibleConversations = computed(() => conversations.value.slice(0, convVisibleCount.value))
const hasMoreConversations = computed(() => convVisibleCount.value < conversations.value.length)

/** 列表滚动到底部附近时自动加载下一批 */
function onConvScroll(event) {
    const el = event.target
    if (el.scrollTop + el.clientHeight >= el.scrollHeight - 24) {
        loadMoreConversations()
    }
}

function loadMoreConversations() {
    if (!hasMoreConversations.value) return
    convVisibleCount.value += CONV_PAGE_SIZE
}

// 正在内联改名的会话 ID
const editingConvId = ref(null)
const editingTitle = ref('')
const chatInputRef = ref(null)

// 回答来源（引用文章）：点击某篇来源后在右侧抽屉展示原文预览
const sourceDrawer = ref(false)
const activeSource = ref(null)
// 图片长廊：浏览文档里抽取出来的图片
const galleryOpen = ref(false)
/** 图谱视图版本号：每次点开图谱来源都 +1，用于强制重建内嵌图谱组件并重新检索 */
const graphSeq = ref(0)

function openSource(src, msgIndex) {
  if (!src) return
  // 知识图谱来源没有原文件，抽屉里改为展示与之相关的子图（graph 标志由后端下发，与语言无关）
  if (src.graph) {
    activeSource.value = {
      ...src,
      graph: true,
      graphKeyword: (src.graphEntities && src.graphEntities[0]) || questionOf(msgIndex),
    }
    // 抽屉内容常驻不销毁，递增 key 让内嵌图谱按新来源重新挂载并查询
    graphSeq.value += 1
    sourceDrawer.value = true
    return
  }
  if (!src.storageRef) {
    ElMessage.warning(t('toast.sourceNoFile'))
    return
  }
  // locate 让预览滚动到命中的片段位置并高亮（图片本身无法定位，直接展示大图）
  activeSource.value = { ...src, locate: src.image ? '' : (src.locate || src.snippet || '') }
  sourceDrawer.value = true
}

/** 旧版图片块的文件名带「第 N 页图片」后缀，展示时剥掉（页码与图片标记单独渲染） */
function cleanSourceName(s) {
  return (s.fileName || '').replace(/\s*第\s*\d+\s*页?图片$/, '')
}

/** 图片来源的「查看原文」：打开原文档并跳到图片所在页（PDF 直达对应页） */
function openImageOrigin(s) {
  if (!s || !s.imageSourceRef) return
  openSource({ storageRef: s.imageSourceRef, fileName: cleanSourceName(s), page: s.page, snippet: '', locate: '' })
}

/** 从图片长廊跳到来源文档：PDF 带页码直接定位到引用所在页 */
function openGallerySource(item) {
  if (!item || !item.storageRef) return
  openSource({ ...item, locate: '' })
}

/** 该条回答对应的用户问题：图谱来源缺少实体名时，用它作为检索关键词兜底。 */
function questionOf(msgIndex) {
  const end = msgIndex == null ? messages.value.length : msgIndex
  for (let k = end - 1; k >= 0; k--) {
    const m = messages.value[k]
    if (m.role === 'user' && m.content) return m.content
  }
  return ''
}

/**
 * 回答正文 HTML，末尾把「参考来源」链接插进最后一段内部，
 * 这样才能真正与正文最后一行文字同行（块级元素之后再放 inline 元素必然另起一行）。
 * 正文里的 [n] 会渲染成可点击的引用角标（n 与来源条目的 id 对应）。
 */
function mdWithSources(m, i) {
  let html = renderMarkdown(m.content)
  if (m.sources && m.sources.length) {
    html = linkifyCitations(html, i)
    const head = t('source.head', { count: m.sources.length })
    const action = m.sourcesOpen ? t('source.collapse') : t('source.expand')
    const link = `<span class="sources-head" data-msg="${i}">${head} · ${action}</span>`
    const idx = html.lastIndexOf('</p>')
    html = idx < 0 ? html + link : html.slice(0, idx) + link + html.slice(idx)
  }
  return html
}

/**
 * 把 [n] 变成可点击引用角标；代码块里的 [n] 是示例代码，不处理。
 * 拆出 <pre>/<code> 片段后只对普通文本做替换，避免破坏代码内容。
 * 角标 hover 时给出对应的文档名，方便不点开也知道内容来自哪篇文档。
 * 知识图谱不是文档来源，只在「参考来源」里保留入口，正文里把它的编号去掉。
 */
function linkifyCitations(html, msgIndex) {
  const sources = (messages.value[msgIndex] && messages.value[msgIndex].sources) || []
  const graphIds = new Set(sources
    .filter((s) => s.graph)
    .map((s) => Number(s.id)))
  return html.split(/(<pre[\s\S]*?<\/pre>|<code[\s\S]*?<\/code>)/i)
    .map((part, k) => (k % 2 ? part : part.replace(/(\s*)\[(\d+)\]/g, (all, space, id) => {
      if (graphIds.has(Number(id))) return ''
      const src = sources.find((s) => Number(s.id) === Number(id))
      const tip = src ? t('source.citeTip', { id, name: src.fileName }) : t('source.citeTipNoName', { id })
      return `${space}<span class="cite-ref" data-msg="${msgIndex}" data-id="${id}" title="${tip}">${id}</span>`
    })))
    .join('')
}

/** 来源链接/引用角标在 v-html 内容里，点击通过事件委托处理。 */
function onChatClick(e) {
  const cite = e.target.closest('.cite-ref')
  if (cite) {
    const msgIndex = Number(cite.dataset.msg)
    const id = Number(cite.dataset.id)
    const msg = messages.value[msgIndex]
    const src = msg && msg.sources
      ? (msg.sources.find((s) => Number(s.id) === id) || msg.sources[id - 1])
      : null
    if (src) openSource(src, msgIndex)
    else ElMessage.info(t('toast.citeMissing'))
    return
  }
  const head = e.target.closest('.sources-head')
  if (!head) return
  const msg = messages.value[Number(head.dataset.msg)]
  if (msg) msg.sourcesOpen = !msg.sourcesOpen
}

onMounted(() => {
  loadConversations()
  loadKbs()
  // 刷新首页后自动聚焦问题输入框，用户可直接开始打字
  requestAnimationFrame(() => {
    const el = chatInputRef.value
    if (el) el.focus()
  })
  // 探测本地管理令牌是否仍有效（后端重启会清空内存会话），失效则清理，避免假登录态
  if (isLoggedIn()) {
    fetchMe().then((me) => {
      if (!me) clearSession()
    })
  }
})
onUnmounted(() => {
  stopTitleSubscription()
})

// 加载最近会话列表（按最后活动倒序）
async function loadConversations() {
  try {
    conversations.value = await fetchConversations()
  } catch (e) {
    ElMessage.error(t('toast.loadConvsFailed', { msg: e.message }))
  }
}

// 会话标题后台生成完成通知（SSE）：create 接口立即返回占位标题，LLM 命名在后台完成，
// 完成后后端主动推送新标题，前端收到即更新列表，无需轮询
let titleEs = null
function subscribeTitleDone(conversationId) {
  stopTitleSubscription()
  titleEs = subscribeTitle(conversationId, (title) => {
    const conv = conversations.value.find((c) => c.conversationId === conversationId)
    if (conv) conv.title = title
    if (conv) conv.titlePending = false
  })
  // 兜底：流异常断开时最多 30s 后再拉一次列表，避免标题永远停留在占位状态
  titleEs.finally(() => {
    if (titleEs) {
      setTimeout(() => loadConversations(), 500)
      titleEs = null
    }
  })
}
function stopTitleSubscription() {
  stopTitleStream()
  titleEs = null
}

// 新建空会话：清空当前会话与消息，等到首次提问时才创建并让 LLM 生成标题
function newConversation() {
  stopTitleSubscription()
  setConversationId(null)
  messages.value = []
  input.value = ''
}

// 切换会话：拉取该会话历史消息并回显
async function selectConversation(conv) {
  stopTitleSubscription()
  setConversationId(conv.conversationId)
  messages.value = []
  input.value = ''
  try {
    const data = await fetchConversationMessages(conv.conversationId)
    messages.value = (data.items || []).map((m) => ({
      role: m.type === 'assistant' ? 'assistant' : 'user',
      content: m.content || m.text || '',
      // 历史回答的引用来源同样回显（后端从 chat_message.sources 解析而来），默认收起，点击标题展开
      sources: m.sources || [],
      sourcesOpen: false,
    }))
    scrollToBottom()
  } catch (e) {
    ElMessage.error(t('toast.loadMessagesFailed', { msg: e.message }))
  }
}

// 内联改名的进入 / 确认
function startRename(conv) {
  editingConvId.value = conv.conversationId
  editingTitle.value = conv.title
}
async function confirmRename(conv) {
  const title = editingTitle.value.trim()
  if (title) {
    try {
      await renameConversation(conv.conversationId, title)
      conv.title = title
    } catch (e) {
      ElMessage.error(t('toast.renameConvFailed', { msg: e.message }))
    }
  }
  editingConvId.value = null
}

// 删除会话（先经用户确认，删除的是当前会话则同时清空聊天区）
async function removeConversation(conv) {
  try {
    await ElMessageBox.confirm(
      t('conv.deleteConfirm', { title: conv.title || t('conv.untitled') }),
      t('common.deleteConfirmTitle'),
      { type: 'warning', confirmButtonText: t('common.delete'), cancelButtonText: t('common.cancel'), confirmButtonClass: 'el-button--danger' }
    )
  } catch {
    return // 用户取消
  }
  try {
    await deleteConversation(conv.conversationId)
    if (getConversationId() === conv.conversationId) {
      setConversationId(null)
      messages.value = []
      input.value = ''
    }
    loadConversations()
  } catch (e) {
    ElMessage.error(t('toast.deleteConvFailed', { msg: e.message }))
  }
}

// ===== 管理登录：进入管理页前校验登录态，未登录先弹登录框 =====
// 登录成功后若原本是要进管理页，则自动进入
const pendingManage = ref(false)

function enterManage() {
  if (!isLoggedIn()) {
    pendingManage.value = true
    ui.loginVisible = true
    return
  }
  currentPage.value = 'manage'
}

function onLoginSuccess() {
  if (pendingManage.value) {
    pendingManage.value = false
    currentPage.value = 'manage'
  }
}

async function doLogout() {
  try {
    await logout()
  } catch {
    /* 令牌已失效，本地清理即可 */
  }
  clearSession()
  ElMessage.success(t('toast.loggedOut'))
}

// 流式输出 / 新消息时，滚动到消息区底部，保证能看到最新内容。
// 用 requestAnimationFrame 而非 nextTick：它在浏览器渲染帧前执行，能拿到
// DOM 更新后的最新 scrollHeight；且高频 chunk 下浏览器会自动合并，性能更好。
function scrollToBottom() {
  requestAnimationFrame(() => {
    const el = chatList.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

const canSend = computed(() => input.value.trim() !== '' && !loading.value)

async function send() {
  const question = input.value.trim()
  if (!question) return
  // 立即进入加载态，并同时生成「用户问题气泡」与「回答占位气泡（等待指示）」，
  // 再去创建会话（LLM 生成标题较慢），这样交互反馈即时可见
  loading.value = true
  messages.value.push({ role: 'user', content: question })
  messages.value.push({ role: 'assistant', content: '', thinking: true })
  input.value = ''
  scrollToBottom()

  // 首次提问且尚无会话时，先创建会话（标题由后台异步生成，不阻塞问答）
  if (!getConversationId()) {
    try {
      const conv = await createConversation(question)
      setConversationId(conv.conversationId)
      conversations.value.unshift(conv)
      if (conv.titlePending) subscribeTitleDone(conv.conversationId) // 后台命名中：SSE 等待完成通知
    } catch (e) {
      loading.value = false
      // 创建失败：移除刚生成的占位气泡与问题气泡，还原输入框内容
      messages.value = messages.value.filter((m) => !m.thinking)
      if (messages.value[messages.value.length - 1]?.role === 'user') messages.value.pop()
      const last = messages.value[messages.value.length - 1]
      input.value = (last && last.content) ? `${last.content}\n${question}` : question
      ElMessage.error(t('toast.createConvFailed', { msg: e.message }))
      return
    }
  }

  scrollToBottom()
  // 关键：从响应式数组取回代理引用。若保留原始对象直接改 content，
  // 会绕过 Vue 的响应式代理，流式过程中模板不触发重渲染，直到最后一次性显示。
  const assistantMsg = messages.value[messages.value.length - 1]
  let started = false
  try {
    await askQuestionStream(question, (chunk) => {
      if (!started) { assistantMsg.thinking = false; started = true }
      assistantMsg.content += chunk
      scrollToBottom()
    }, selectedKbId.value, (sources) => {
      // 回答结束后下发引用来源：展示「这段回答来自哪几篇文章」，本次回答默认展开
      assistantMsg.sources = sources
      assistantMsg.sourcesOpen = true
      scrollToBottom()
    })
  } catch (e) {
    ElMessage.error(e.message)
    assistantMsg.content = (assistantMsg.content ? assistantMsg.content + '\n' : '') + `❌ ${e.message}`
  } finally {
    loading.value = false
    loadConversations()
  }
}
</script>

<template>
  <!-- Element Plus 的语言包由这里下发：切换语言时组件库文案（分页、空状态等）随之实时变化 -->
  <el-config-provider :locale="elementLocale">
  <!-- 管理页：返回知识问答 -->
  <ManagePage v-if="currentPage === 'manage'" @back="currentPage = 'qa'" />
  <!-- 知识图谱页（Neo4j 子图可视化）：返回知识问答 -->
  <GraphPage v-else-if="currentPage === 'graph'" @back="currentPage = 'qa'" />

  <!-- 知识问答 -->
  <el-container v-else class="page">
    <el-header class="header">
      <h1 class="title">{{ t('app.title') }}</h1>
      <div class="header-right">
        <el-select
          v-model="selectedKbId"
          class="kb-select"
          :placeholder="t('common.allKbs')"
          :title="t('header.kbSelectHint')"
        >
          <el-option :label="t('common.allKbs')" :value="null" />
          <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
        </el-select>
        <LangSwitch />
        <template v-if="isLoggedIn()">
          <span class="admin-chip" :title="t('header.adminChip', { name: auth.username })">{{ auth.username }}</span>
          <el-button text @click="ui.pwdVisible = true">{{ t('header.changePassword') }}</el-button>
          <el-button text @click="doLogout">{{ t('header.logout') }}</el-button>
        </template>
        <el-button @click="galleryOpen = true">{{ t('header.gallery') }}</el-button>
        <el-button @click="currentPage = 'graph'">{{ t('header.graph') }}</el-button>
        <el-button type="primary" @click="enterManage">{{ t('header.manage') }}</el-button>
      </div>
    </el-header>

    <el-main class="main">
      <!-- 左侧：最近对话列表（类 chat.deepseek.com） -->
      <aside class="sidebar">
        <div class="sidebar-header">
          <el-button type="primary" class="new-chat-btn" @click="newConversation">{{ t('sidebar.newChat') }}</el-button>
        </div>
        <div class="conv-list" @scroll.passive="onConvScroll">
          <template v-for="group in conversationGroups" :key="group.key">
            <div class="conv-group-label">{{ group.label }}</div>
            <div
              v-for="conv in group.items"
              :key="conv.conversationId"
              class="conv-item"
              :class="{ active: getConversationId() === conv.conversationId }"
              @click="selectConversation(conv)"
            >
              <el-input
                v-if="editingConvId === conv.conversationId"
                v-model="editingTitle"
                size="small"
                @click.stop
                @keyup.enter="confirmRename(conv)"
                @blur="editingConvId = null"
              />
              <template v-else>
                <span class="conv-title" :title="conv.title">{{ conv.title }}</span>
                <span v-if="conv.titlePending" class="conv-title-pending">{{ t('sidebar.titlePending') }}</span>
                <span class="conv-actions">
                  <el-button
                    text
                    circle
                    size="small"
                    :icon="Edit"
                    :title="t('common.rename')"
                    @click.stop="startRename(conv)"
                  />
                  <el-button
                    text
                    circle
                    size="small"
                    type="danger"
                    :icon="Delete"
                    :title="t('common.delete')"
                    @click.stop="removeConversation(conv)"
                  />
                </span>
              </template>
            </div>
          </template>
          <el-empty v-if="conversations.length === 0" :description="t('sidebar.empty')" :image-size="60" />
          <!-- 分批加载：滚到底部自动追加，也可点击手动加载 -->
          <div v-if="hasMoreConversations" class="conv-load-more" @click="loadMoreConversations">
            {{ t('sidebar.loadMore') }}
          </div>
          <div v-else-if="conversations.length > CONV_PAGE_SIZE" class="conv-list-end">
            {{ t('sidebar.allLoaded') }}
          </div>
        </div>
      </aside>

      <!-- 右侧：问答区（居中容器仍最宽 1200px） -->
      <div class="chat-area">
        <div class="chat-wrap">
        <el-row :gutter="16">
        <!-- 问答：占满整行 -->
        <el-col :span="24" class="chat-col">
          <el-card shadow="never" class="panel chat-panel" body-class="chat-body">
            <div class="chat-list" ref="chatList" @click="onChatClick">
              <el-empty v-if="messages.length === 0" :description="t('chat.empty')" />
              <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
                <span class="bubble">
                  <template v-if="m.role === 'assistant' && !m.content">
                    <span class="typing"><i></i><i></i><i></i></span>
                  </template>
                  <!-- 模型回答是 Markdown：转成 HTML 渲染，避免 ** / ` 等标记原样露出；
                       来源链接插在最后一段内，保证与正文最后一行同行 -->
                  <span v-else-if="m.role === 'assistant'" class="md" v-html="mdWithSources(m, i)"></span>
                  <template v-else>{{ m.content }}</template>
                </span>
                <!-- 展开的来源列表：独立控件，放在消息气泡之外 -->
                <div
                  v-if="m.role === 'assistant' && m.sourcesOpen && m.sources && m.sources.length"
                  class="sources"
                >
                  <div v-for="(s, si) in m.sources" :key="si" class="source-item">
                    <img
                      v-if="s.image && s.storageRef"
                      class="source-thumb"
                      :src="rawUrl(s.storageRef)"
                      alt=""
                      @click="openSource(s, i)"
                    />
                    <div class="source-main">
                      <el-button link type="primary" class="source-link" @click="openSource(s, i)">
                        [{{ s.id || (si + 1) }}] {{ cleanSourceName(s) }}<span v-if="s.page > 0" class="source-page">{{ t('source.page', { page: s.page }) }}</span><span v-if="s.image" class="source-tag">{{ t('source.imageTag') }}</span>
                      </el-button>
                      <el-button
                        v-if="s.image && s.imageSourceRef"
                        link
                        class="source-origin"
                        @click="openImageOrigin(s)"
                      >{{ t('source.viewOrigin') }}</el-button>
                      <span class="source-snippet">{{ s.snippet }}</span>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </el-card>
          <el-card>
            <div class="chat-input">
              <el-input
                ref="chatInputRef"
                v-model="input"
                type="textarea"
                :rows="2"
                :placeholder="t('chat.placeholder')"
                resize="none"
                @keydown.enter.exact.prevent="send"
              />
              <el-button type="primary" :loading="loading" :disabled="!canSend" @click="send">
                {{ t('chat.send') }}
              </el-button>
            </div>
          </el-card>
        </el-col>
      </el-row>
      </div>
      </div>
    </el-main>
  </el-container>

  <!-- 全局管理登录对话框（App 级挂载，供管理页 / 日志诊断建库等管理操作触发） -->
  <LoginDialog v-model="ui.loginVisible" @success="onLoginSuccess" />
  <!-- 全局修改密码对话框（已登录管理员可随时修改密码） -->
  <PasswordDialog v-model="ui.pwdVisible" />

  <!-- 图片长廊：集中浏览文档里抽取的图片，可跳回来源文档对应页 -->
  <ImageGallery
    v-model="galleryOpen"
    :kb-id="selectedKbId || ''"
    :kbs="kbs"
    @open-source="openGallerySource"
  />

  <!-- 引用文章预览：点击回答下方的来源链接，在右侧展示原文；知识图谱来源展示对应子图 -->
  <el-drawer
    v-model="sourceDrawer"
    :title="activeSource ? (activeSource.graph ? t('source.graphTitle') : activeSource.fileName) : t('source.previewTitle')"
    direction="rtl"
    size="60%"
    :class="['source-drawer', { 'graph-drawer': activeSource && activeSource.graph }]"
  >
    <GraphPage
      v-if="activeSource && activeSource.graph"
      :key="'graph-' + graphSeq"
      compact
      :initial-keyword="activeSource.graphKeyword"
    />
    <DocumentPreview
      v-else-if="activeSource && activeSource.storageRef"
      :storage-ref="activeSource.storageRef"
      :file-name="activeSource.fileName"
      :page="activeSource.page || 0"
      :locate="activeSource.locate || ''"
    />
  </el-drawer>
  </el-config-provider>
</template>

<style scoped>
.page {
  height: 100vh;
  overflow: hidden; /* 锁死视口，任何内部溢出都不允许产生窗口级滚动条，滚动只能发生在内部容器 */
  display: flex;
  flex-direction: column; /* flex 高度链起点：此声明是 .main flex:1 撑满视口的关键 */
}

/* 全局修复：消除 html/body 默认 margin 与超出导致的窗口级滚动条。
   :global 使这些选择器不受 scoped 限制，真正作用于 html/body */
:global(html),
:global(body) {
  height: 100%;
  margin: 0;
  overflow: hidden;
}

.header {
  display: flex;
  align-items: center;
  border-bottom: 1px solid #eee;
  background: #fff;
}

.title {
  font-size: 18px;
  margin: 0;
}

.header-right {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
}

/* 顶部知识库选择器：固定宽度，避免长库名把「管理」按钮挤走 */
.kb-select {
  width: 200px;
}

/* 已登录管理员标识 */
.admin-chip {
  font-size: 13px;
  color: #409eff;
  background: #ecf5ff;
  border-radius: 4px;
  padding: 2px 8px;
  line-height: 20px;
}

.main {
  background: #f5f7fa;
  flex: 1;
  min-height: 0;
  padding: 0 !important; /* 覆盖 el-main 默认 20px 内边距，让侧栏贴边撑满 */
  overflow: hidden !important; /* 强制覆盖 .el-main 默认 overflow:auto，禁止外层滚动 */
  display: flex;
  flex-direction: row; /* 侧栏(左) + 问答区(右) 横向排布 */
}

/* 左侧最近对话列表 */
.sidebar {
  width: 260px;
  flex-shrink: 0;
  background: #fff;
  border-right: 1px solid #e4e7ed;
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.sidebar-header {
  padding: 12px;
  border-bottom: 1px solid #f0f0f0;
}

.new-chat-btn {
  width: 100%;
}

.conv-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 8px;
  box-sizing: border-box;
}

/* 时间分组标题：轻量吸顶，滚动时仍能看出当前分组 */
.conv-group-label {
  position: sticky;
  top: 0;
  z-index: 1;
  padding: 8px 10px 4px;
  font-size: 12px;
  font-weight: 600;
  color: #909399;
  background: #fff;
  user-select: none;
}

.conv-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  border-radius: 6px;
  cursor: pointer;
  margin-bottom: 2px;
}

.conv-item:hover {
  background: #f5f7fa;
}

.conv-item.active {
  background: #ecf5ff;
}

.conv-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
  color: #303133;
}

/* 标题后台生成中的小徽标 */
.conv-title-pending {
  flex-shrink: 0;
  margin-left: 6px;
  font-size: 12px;
  color: #909399;
}

.conv-actions {
  display: none;
  flex-shrink: 0;
  align-items: center;
  margin-left: 4px;
}

/* 图标模式：鼠标悬停才出现，固定在最右侧，不占标题宽度 */
.conv-actions .el-button {
  margin-left: 0;
  padding: 3px;
  height: 22px;
  width: 22px;
}

.conv-actions .el-button + .el-button {
  margin-left: 2px;
}

.conv-item:hover .conv-actions {
  display: inline-flex;
}

/* 底部加载提示：滚动到底部自动追加，也可点击 */
.conv-load-more {
  padding: 10px;
  text-align: center;
  font-size: 12px;
  color: #909399;
  cursor: pointer;
}

.conv-load-more:hover {
  color: #409eff;
}

.conv-list-end {
  padding: 10px 0 4px;
  text-align: center;
  font-size: 12px;
  color: #c0c4cc;
}

/* 右侧问答区：占满剩余空间，内含居中容器 */
.chat-area {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.main .el-row {
  flex: 1;
  min-width: 0;
  min-height: 0;
  align-items: stretch;
  flex-wrap: nowrap; /* 覆盖 EP 默认 wrap：禁止高内容把列换行，撑破高度链 */
}

/* 居中容器：占满 main 高度，内容最宽 1200px 并水平居中 */
.chat-wrap {
  flex: 1;
  min-height: 0;
  width: 100%;
  max-width: 1200px;
  margin: 0 auto;
  display: flex;
  box-sizing: border-box;
}

/* 聊天列：沿列方向撑满父容器，让聊天卡片占满剩余高度 */
.chat-col {
  display: flex;
  flex-direction: column;
  min-height: 0;
}

/* 聊天卡片：用 flex:1 撑满父列剩余高度，输入框并入同一卡片内靠 flex 吸底，
   消息滚不出、底部也不留空白 */
.chat-panel {
  flex: 1;
  min-height: 0;
  margin-bottom: 0; /* 去掉 el-card 默认下边距，避免底部多余空白 */
  box-sizing: border-box;
  display: flex;
  flex-direction: column;
}

/* 聊天面板 body：flex 裁剪容器。用 :deep() 穿透子组件作用域，命中 el-card 内部真实元素
   （scoped 下 .el-card__body 不携带本组件 data-v，普通后代选择器匹配不到，会导致 flex:hidden 全失效） */
.chat-panel :deep(.el-card__body) {
  flex: 1;
  min-height: 0;
  position: relative;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  padding: 0 !important; /* 覆盖 EP 默认 padding:20px，避免偏移 */
}

/* 滚动内容区：独立的可滚动区域，输入框在其外部 */
.chat-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px;
}

.msg {
  margin-bottom: 12px;
  display: flex;
}

.msg.user {
  justify-content: flex-end;
}

.msg.assistant {
  justify-content: flex-start;
  flex-direction: column; /* 回答气泡与来源列表竖向排列 */
  align-items: flex-start;
}

/* 来源列表：独立控件，展示在消息气泡之外 */
.sources {
  max-width: 80%;
  margin-top: 6px;
  padding: 8px 10px;
  border-left: 3px solid #dcdfe6;
  background: #fafafa;
  border-radius: 4px;
}

/* 来源入口：插在正文最后一段内部，需 :deep 穿透（v-html 节点不带 scoped 属性） */
.bubble :deep(.sources-head) {
  margin-left: 8px;
  color: #909399;
  font-size: 12px;
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
}

.bubble :deep(.sources-head:hover) {
  color: #409eff;
}

/* 正文引用角标 [n]：小圆角标签，点击打开来源并在预览里定位到对应片段 */
.bubble :deep(.cite-ref) {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 15px;
  height: 15px;
  margin: 0 2px;
  padding: 0 3px;
  vertical-align: super;
  font-size: 11px;
  line-height: 15px;
  color: #337ecc;
  background: #ecf5ff;
  border: 1px solid #d9ecff;
  border-radius: 8px;
  cursor: pointer;
  user-select: none;
  white-space: nowrap;
}

.bubble :deep(.cite-ref:hover) {
  color: #fff;
  background: #409eff;
  border-color: #409eff;
}

.source-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-top: 6px;
}

/* 图片来源缩略图：点开抽屉直接看大图 */
.source-thumb {
  width: 46px;
  height: 46px;
  flex: 0 0 46px;
  object-fit: cover;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
  cursor: pointer;
  background: #fff;
}

.source-main {
  min-width: 0;
  flex: 1;
}

/* 图片来源标记：与普通文档来源区分 */
.source-tag {
  margin-left: 6px;
  padding: 0 5px;
  border-radius: 8px;
  background: #ecf5ff;
  color: #409eff;
  font-size: 11px;
}

.source-origin {
  margin-left: 8px;
  padding: 0;
  height: auto;
  font-size: 12px;
}

.source-link {
  padding: 0;
  font-size: 13px;
  height: auto;
}

/* 命中页码：PDF 按页解析后才有时，提示预览会跳到该页 */
.source-page {
  margin-left: 6px;
  padding: 0 6px;
  border-radius: 8px;
  background: #f0f2f5;
  color: #909399;
  font-size: 12px;
}

.source-snippet {
  display: block;
  margin-top: 2px;
  color: #606266;
  font-size: 12px;
  line-height: 1.5;
  white-space: normal;
  word-break: break-word;
}

.bubble {
  max-width: 80%;
  padding: 10px 14px;
  border-radius: 8px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  background: #f4f4f5;
  color: #303133;
}

.msg.user .bubble {
  background: #409eff;
  color: #fff;
}

/* Markdown 回答排版。v-html 注入的节点不携带 scoped 属性，必须用 :deep() 穿透才能命中 */
.bubble :deep(.md) {
  display: block;
  white-space: normal; /* 覆盖 .bubble 的 pre-wrap，避免 HTML 源码里的换行被当成空行 */
}

.bubble :deep(.md p) {
  margin: 0 0 8px;
}

.bubble :deep(.md p:last-child) {
  margin-bottom: 0;
}


.bubble :deep(.md strong) {
  font-weight: 600;
}

.bubble :deep(.md code) {
  padding: 1px 4px;
  border-radius: 3px;
  background: #e9e9eb;
  font-family: Consolas, Monaco, 'Courier New', monospace;
  font-size: 0.92em;
}

.bubble :deep(.md pre) {
  margin: 8px 0;
  padding: 10px 12px;
  overflow-x: auto;
  border-radius: 6px;
  background: #f6f8fa;
  border: 1px solid #e4e7ed;
}

.bubble :deep(.md pre code) {
  padding: 0;
  background: transparent;
  font-size: 0.9em;
  line-height: 1.5;
  white-space: pre;
}

.bubble :deep(.md ul),
.bubble :deep(.md ol) {
  margin: 4px 0 8px;
  padding-left: 22px;
}

.bubble :deep(.md li) {
  margin: 2px 0;
}

.bubble :deep(.md h2),
.bubble :deep(.md h3),
.bubble :deep(.md h4),
.bubble :deep(.md h5),
.bubble :deep(.md h6) {
  margin: 10px 0 6px;
  font-weight: 600;
  line-height: 1.4;
}

.bubble :deep(.md h2) {
  font-size: 1.15em;
}

.bubble :deep(.md h3) {
  font-size: 1.08em;
}

.bubble :deep(.md h4),
.bubble :deep(.md h5),
.bubble :deep(.md h6) {
  font-size: 1em;
}

.bubble :deep(.md table) {
  margin: 8px 0;
  border-collapse: collapse;
  font-size: 0.94em;
}

.bubble :deep(.md th),
.bubble :deep(.md td) {
  padding: 5px 10px;
  border: 1px solid #dcdfe6;
  text-align: left;
}

.bubble :deep(.md th) {
  background: #e9e9eb;
  font-weight: 600;
}

.bubble :deep(.md blockquote) {
  margin: 6px 0;
  padding: 2px 0 2px 10px;
  border-left: 3px solid #dcdfe6;
  color: #606266;
}

.bubble :deep(.md hr) {
  margin: 10px 0;
  border: none;
  border-top: 1px solid #e4e7ed;
}

.bubble :deep(.md a) {
  color: #409eff;
  text-decoration: underline;
}

/* 等待指示：回答占位气泡内的三个跳动小圆点 */
.typing {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 18px;
}

.typing i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #a0a4ab;
  animation: typing-bounce 1.2s infinite ease-in-out;
}

.typing i:nth-child(2) {
  animation-delay: 0.15s;
}

.typing i:nth-child(3) {
  animation-delay: 0.3s;
}

@keyframes typing-bounce {
  0%,
  60%,
  100% {
    transform: translateY(0);
    opacity: 0.4;
  }
  30% {
    transform: translateY(-5px);
    opacity: 1;
  }
}

.chat-input {
  flex-shrink: 0; /* 不滚动，作为 body flex 第二子节点固定在底部 */
  display: flex;
  gap: 8px;
  padding: 12px 16px; /* 左右内边距与 .chat-list 一致，使输入区与内容框对齐 */
  align-items: flex-end;
}

/* 图谱来源抽屉：去掉 body 内边距并禁止其滚动，高度完全交给内部紧凑布局分配 */
.source-drawer.graph-drawer :deep(.el-drawer__body) {
  padding: 0;
  overflow: hidden;
}
</style>
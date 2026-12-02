<script setup>
import { ref, computed, onBeforeUnmount, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { UploadFilled } from '@element-plus/icons-vue'
import { auth, isLoggedIn, ui, clearSession } from './auth'
import LangSwitch from './components/LangSwitch.vue'
import DocumentPreview from './DocumentPreview.vue'
import {
  ingestTexts, uploadFiles, fetchUploads, downloadUrl,
  startDirImport, fetchDirImport, fetchDirImportSettings, fetchQuestions, addAnswerToKnowledge,
  fetchKbs, fetchKbSettings, createKb, updateKb, deleteKb, deleteUpload,
  reindexPdf,
  extractImages,
  ocrImages,
  fetchOcrStatus,
  reindexImages,
  logout
} from './api'

const emit = defineEmits(['back'])

const { t } = useI18n()

/** 管理操作前校验登录态：未登录则拉起全局登录对话框并中断操作。 */
function requireAdmin() {
  if (!isLoggedIn()) {
    ui.loginVisible = true
    return false
  }
  return true
}

async function doLogout() {
  try {
    await logout()
  } catch {
    /* 令牌已失效，本地清理即可 */
  }
  clearSession()
  ElMessage.success(t('toast.loggedOut'))
  emit('back')
}

// 记录 tab 首次激活时自动加载数据（避免进记录页还要手动点「查询/刷新」）
const uploadsLoaded = ref(false)
const questionsLoaded = ref(false)

function onTabClick(pane) {
  const name = pane?.paneName
  if (name === 'uploads' && !uploadsLoaded.value) {
    uploadsLoaded.value = true
    loadUploads()
  }
  if (name === 'qa' && !questionsLoaded.value) {
    questionsLoaded.value = true
    loadQuestions()
  }
}

// ---------- 知识库（多库管理 + 各操作的目标库选择） ----------
const kbs = ref([])
const kbLoading = ref(false)
// 删除开关：由后端 rag.kb.delete-enabled 控制，关闭时隐藏删除按钮
const kbDeleteEnabled = ref(false)
// 目标知识库：上传文件、粘贴文本、目录导入、问答沉淀共用同一个选择
const selectedKbId = ref(null)
const newKbName = ref('')
const newKbDesc = ref('')

async function loadKbs() {
  kbLoading.value = true
  try {
    const [list, settings] = await Promise.all([fetchKbs(), fetchKbSettings()])
    kbs.value = list
    kbDeleteEnabled.value = !!(settings && settings.deleteEnabled)
    // 未选择或所选库已被删除时，回落到第一个库
    if (!kbs.value.some((k) => k.id === selectedKbId.value)) {
      selectedKbId.value = kbs.value.length ? kbs.value[0].id : null
    }
  } catch (e) {
    ElMessage.error(t('toast.loadKbFailed', { msg: e.message }))
  } finally {
    kbLoading.value = false
  }
}

/** 写库类操作前校验必须已选定目标知识库 */
function requireKb() {
  if (selectedKbId.value == null) {
    ElMessage.warning(t('toast.selectKbFirst'))
    return false
  }
  return true
}

async function doCreateKb() {
  if (!requireAdmin()) return
  const name = newKbName.value.trim()
  if (!name) {
    ElMessage.warning(t('toast.kbNameRequired'))
    return
  }
  try {
    await createKb(name, newKbDesc.value.trim())
    newKbName.value = ''
    newKbDesc.value = ''
    ElMessage.success(t('toast.kbCreated'))
    await loadKbs()
  } catch (e) {
    ElMessage.error(t('toast.createKbFailed', { msg: e.message }))
  }
}

async function renameKb(row) {
  if (!requireAdmin()) return
  let name
  try {
    const r = await ElMessageBox.prompt(t('manage.renameKbPrompt'), t('manage.renameKbTitle'), {
      inputValue: row.name,
      inputValidator: (v) => (v && v.trim() ? true : t('manage.kbNameEmpty')),
    })
    name = r.value.trim()
  } catch {
    return // 用户取消
  }
  try {
    await updateKb(row.id, name, row.description)
    ElMessage.success(t('toast.renamed'))
    await loadKbs()
  } catch (e) {
    ElMessage.error(t('toast.renameKbFailed', { msg: e.message }))
  }
}

async function removeKb(row) {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      t('manage.deleteKbConfirm', { name: row.name }),
      t('common.deleteConfirmTitle'),
      { type: 'warning', confirmButtonText: t('common.delete'), cancelButtonText: t('common.cancel'), confirmButtonClass: 'el-button--danger' }
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await deleteKb(row.id)
    ElMessage.success(t('toast.kbDeleted', { chunks: r.chunks, files: r.files }))
    await loadKbs()
  } catch (e) {
    ElMessage.error(t('toast.deleteFailed', { msg: e.message }))
  }
}

// ---------- 上传文件 / 写入知识库 ----------
const fileList = ref([])
const uploading = ref(false)
// 上传状态存结构化数据而非成品文案，切换语言后按当前语言重新拼接
const uploadStatus = ref(null)
const uploadStatusText = computed(() => {
  const s = uploadStatus.value
  if (!s) return ''
  if (s.kind === 'running') return t('manage.uploadStatusRunning', { count: s.count })
  if (s.kind === 'done') {
    const parts = [t('manage.uploadPartIngested', { count: s.ingested })]
    if (s.skipped) parts.push(t('manage.uploadPartSkipped', { count: s.skipped }))
    if (s.failed) parts.push(t('manage.uploadPartFailed', { count: s.failed }))
    return t('manage.uploadStatusDone', { parts: parts.join(t('manage.uploadPartJoin')) })
  }
  return t('toast.uploadFailed', { msg: s.msg || t('toast.checkBackend') })
})

async function uploadAll() {
  if (!requireKb()) return
  const raws = fileList.value.map((f) => f.raw).filter(Boolean)
  if (!raws.length) {
    ElMessage.warning(t('toast.chooseFiles'))
    return
  }
  uploading.value = true
  uploadStatus.value = { kind: 'running', count: raws.length }
  try {
    const data = await uploadFiles(raws, selectedKbId.value)
    uploadStatus.value = {
      kind: 'done',
      ingested: data.ingested,
      skipped: data.skipped,
      failed: data.failed,
    }
    ElMessage.success(uploadStatusText.value)
    fileList.value = []
  } catch (e) {
    uploadStatus.value = { kind: 'error', msg: e.message }
    ElMessage.error(uploadStatusText.value)
  } finally {
    uploading.value = false
  }
}

const knowledgeText = ref('')
const ingesting = ref(false)

async function ingest() {
  if (!requireKb()) return
  const text = knowledgeText.value.trim()
  if (!text) {
    ElMessage.warning(t('toast.inputTextRequired'))
    return
  }
  ingesting.value = true
  try {
    const data = await ingestTexts([text], selectedKbId.value)
    ElMessage.success(t('toast.ingested', { count: data.ingested }))
    knowledgeText.value = ''
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    ingesting.value = false
  }
}

// ---------- 上传文件记录查询 ----------
const uploads = ref([])
const recordsLoading = ref(false)
const searchKeyword = ref('')
// 上传记录按知识库过滤：null 表示全部知识库
const uploadKbId = ref(null)
const page = ref(1)
const size = ref(10)
const total = ref(0)

/** 知识库 id → 名称，供记录表格显示归属库；已删除的库回落为 #id */
const kbNameMap = computed(() => {
  const map = {}
  for (const k of kbs.value) map[k.id] = k.name
  return map
})

async function loadUploads() {
  recordsLoading.value = true
  try {
    const data = await fetchUploads({
      keyword: searchKeyword.value.trim(),
      kbId: uploadKbId.value,
      page: page.value,
      size: size.value,
    })
    uploads.value = data.content || []
    total.value = data.total || 0
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    recordsLoading.value = false
  }
}

function handleSearch() {
  page.value = 1
  loadUploads()
}

function handleSizeChange() {
  page.value = 1
  loadUploads()
}

function clearSearch() {
  searchKeyword.value = ''
  uploadKbId.value = null
  handleSearch()
}

function formatSize(size) {
  if (size == null) return '-'
  if (size < 1024) return `${size} B`
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / 1024 / 1024).toFixed(2)} MB`
}

function download(row) {
  if (!row || !row.storageRef) return
  window.open(downloadUrl(row.storageRef), '_blank')
}

/** 删除单条上传文件：同时清理其向量块、图谱与原文件（受删除开关控制）。 */
async function removeUpload(row) {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      t('manage.deleteFileConfirm', { name: row.fileName }),
      t('common.deleteConfirmTitle'),
      { type: 'warning', confirmButtonText: t('common.delete'), cancelButtonText: t('common.cancel'), confirmButtonClass: 'el-button--danger' }
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await deleteUpload(row.id)
    ElMessage.success(t('toast.fileDeleted', {
      chunks: r.chunks,
      origin: r.fileDeleted ? t('toast.originRemoved') : '',
    }))
    await loadUploads()
  } catch (e) {
    ElMessage.error(t('toast.deleteFailed', { msg: e.message }))
  }
}

/** 重建 PDF 索引：把所有已上传的 PDF 按页重新解析入库，来源预览才能跳到命中页。 */
const reindexing = ref(false)

async function rebuildPdfIndex() {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      t('manage.rebuildPdfConfirm'),
      t('manage.rebuildPdfTitle'),
      { type: 'warning', confirmButtonText: t('manage.startRework'), cancelButtonText: t('common.cancel') }
    )
  } catch {
    return // 用户取消
  }
  reindexing.value = true
  try {
    const r = await reindexPdf()
    const extra = `${r.skipped ? t('toast.extraSkipped', { count: r.skipped }) : ''}${r.failed ? t('toast.extraFailed', { count: r.failed }) : ''}`
    ElMessage.success(t('toast.pdfReindexDone', {
      total: r.total, reindexed: r.reindexed, extra, chunks: r.chunks,
    }))
  } catch (e) {
    ElMessage.error(t('toast.pdfReindexFailed', { msg: e.message }))
  } finally {
    reindexing.value = false
  }
}

/** 提取图片：对已上传文件重新抽取图片，图片长廊里才能看到存量文档的图片。 */
const extractingImages = ref(false)

async function rebuildImageIndex() {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      t('manage.extractConfirm'),
      t('manage.extractTitle'),
      { type: 'warning', confirmButtonText: t('manage.startExtract'), cancelButtonText: t('common.cancel') }
    )
  } catch {
    return // 用户取消
  }
  extractingImages.value = true
  try {
    const r = await extractImages()
    const extra = `${r.skipped ? t('toast.extraSkipped', { count: r.skipped }) : ''}${r.failed ? t('toast.extraFailed', { count: r.failed }) : ''}`
    ElMessage.success(t('toast.imagesExtracted', { files: r.files, images: r.images, extra }))
  } catch (e) {
    ElMessage.error(t('toast.extractFailed', { msg: e.message }))
  } finally {
    extractingImages.value = false
  }
}

// ---------- 图片 OCR：识别截图文字，让长廊能按图片内容搜索 ----------
const ocrRunning = ref(false)
const ocrDone = ref(0)
const ocrTotal = ref(0)
let ocrTimer = null

async function runImageOcr() {
  if (!requireAdmin()) return
  let pending = 0
  try {
    const st = await fetchOcrStatus()
    pending = st.pending || 0
    if (!pending) {
      ElMessage.success(t('toast.ocrAllDone'))
      return
    }
  } catch (e) {
    ElMessage.error(t('toast.ocrStatusFailed', { msg: e.message }))
    return
  }
  try {
    await ElMessageBox.confirm(
      t('manage.ocrConfirm', { count: pending }),
      t('manage.ocrTitle'),
      { type: 'warning', confirmButtonText: t('manage.startOcr'), cancelButtonText: t('common.cancel') }
    )
  } catch {
    return // 用户取消
  }
  ocrRunning.value = true
  ocrDone.value = 0
  ocrTotal.value = pending
  try {
    const st = await ocrImages(0)
    ocrTotal.value = st.total || pending
    pollOcr()
  } catch (e) {
    ocrRunning.value = false
    ElMessage.error(t('toast.ocrStartFailed', { msg: e.message }))
  }
}

/** 每 2 秒查一次进度，任务结束后提示结果 */
function pollOcr() {
  clearTimeout(ocrTimer)
  ocrTimer = setTimeout(async () => {
    try {
      const st = await fetchOcrStatus()
      ocrTotal.value = st.total || ocrTotal.value
      ocrDone.value = (st.done || 0) + (st.failed || 0)
      if (st.running) {
        pollOcr()
        return
      }
      ocrRunning.value = false
      if (st.failed) {
        ElMessage.warning(t('toast.ocrPartial', { done: st.done, failed: st.failed }))
      } else {
        ElMessage.success(t('toast.ocrDone', { count: st.done }))
      }
    } catch (e) {
      ocrRunning.value = false
      ElMessage.error(t('toast.ocrPollFailed', { msg: e.message }))
    }
  }, 2000)
}

onBeforeUnmount(() => clearTimeout(ocrTimer))

/** 重建图片索引：把已识别的图片重新写入向量库，问答来源里就能直接出现图片 */
const reindexingImages = ref(false)

async function rebuildImageVectorIndex() {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      t('manage.reindexImagesConfirm'),
      t('manage.reindexImagesTitle'),
      { type: 'warning', confirmButtonText: t('common.startRebuild'), cancelButtonText: t('common.cancel') }
    )
  } catch {
    return
  }
  reindexingImages.value = true
  try {
    const r = await reindexImages()
    ElMessage.success(t('toast.imagesReindexed', { count: r.indexed }))
  } catch (e) {
    ElMessage.error(t('toast.reindexImagesFailed', { msg: e.message }))
  } finally {
    reindexingImages.value = false
  }
}

// ---------- 文件内容预览（右侧抽屉，与对话页来源预览一致） ----------
const previewDrawer = ref(false)
const previewFileName = ref('')
const previewStorageRef = ref('')

function preview(row) {
  if (!row || !row.storageRef) return
  previewFileName.value = row.fileName || ''
  previewStorageRef.value = row.storageRef
  previewDrawer.value = true
}

// ---------- 问答记录查询 ----------
const questions = ref([])
const questionsLoading = ref(false)
const qSearchKeyword = ref('')
const qPage = ref(1)
const qSize = ref(10)
const qTotal = ref(0)
const selectedQA = ref(null)
const promotingId = ref(null)

async function loadQuestions() {
  questionsLoading.value = true
  try {
    const data = await fetchQuestions({
      keyword: qSearchKeyword.value.trim(),
      page: qPage.value,
      size: qSize.value,
    })
    questions.value = data.content || []
    qTotal.value = data.total || 0
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    questionsLoading.value = false
  }
}

function qSearch() {
  qPage.value = 1
  selectedQA.value = null
  loadQuestions()
}

function qClearSearch() {
  qSearchKeyword.value = ''
  qSearch()
}

function qSizeChange() {
  qPage.value = 1
  loadQuestions()
}

async function promoteToKnowledge(row) {
  if (!row || row.id == null) return
  if (!requireKb()) return
  promotingId.value = row.id
  try {
    const data = await addAnswerToKnowledge(row.id, selectedKbId.value)
    if (data.status === 'added') {
      ElMessage.success(t('toast.addedToKb'))
      row.knowledgeAdded = true
    } else if (data.status === 'skipped') {
      row.knowledgeAdded = true
      ElMessage.info(t('toast.alreadyInKb'))
    } else if (data.status === 'notfound') {
      ElMessage.warning(t('toast.recordNotFound'))
    } else if (data.status === 'empty') {
      ElMessage.warning(t('toast.recordEmpty'))
    } else {
      ElMessage.info(t('toast.promoteDone'))
    }
  } catch (e) {
    ElMessage.error(t('toast.addToKbFailed', { msg: e.message || t('toast.checkBackend') }))
  } finally {
    promotingId.value = null
  }
}

function formatTime(v) {
  return v ? String(v).replace('T', ' ').slice(0, 19) : '-'
}

// ---------- 服务器目录批量导入 ----------
const DEFAULT_DIR_EXTS = 'pdf,doc,docx,txt,html,htm,md,markdown,mhtml,mht,chm,ppt,pptx,epub'
const dirPath = ref('')
const dirExts = ref(DEFAULT_DIR_EXTS)
const dirRecursive = ref(false)
const dirImporting = ref(false)
const dirImportSettings = ref(null) // { enabled, baseDir }，控制功能开关与路径白名单提示
const dirEnabled = computed(() => (dirImportSettings.value ? dirImportSettings.value.enabled : false))
// 路径输入提示：配置了白名单目录时提示仅允许其自身及子目录
const dirBaseHint = computed(() => {
  const base = dirImportSettings.value && dirImportSettings.value.baseDir
  return base
    ? t('manage.dirPathHintAllowed', { base })
    : t('manage.dirPathHintExample')
})
const dirProgress = ref(0)
const dirStats = ref({ done: 0, success: 0, failed: 0, skipped: 0, total: 0 })
const dirCurrent = ref('')
const dirFinished = ref(false)
const dirErrors = ref([])
let dirPollTimer = null

function stopDirPoll() {
  if (dirPollTimer) {
    clearInterval(dirPollTimer)
    dirPollTimer = null
  }
}

// 读取目录导入的开放状态与路径白名单：未开放时禁用表单，白名单用于路径提示
async function loadDirImportSettings() {
  try {
    dirImportSettings.value = await fetchDirImportSettings()
  } catch (e) {
    // 接口失败时保持默认（视为已开放，交由后端拦截兜底），不阻塞管理页
    console.warn('读取目录导入配置失败', e.message)
  }
}

onMounted(() => {
  loadDirImportSettings()
  loadKbs()
})

function closeDirImport() {
  stopDirPoll()
}

async function startDirImportAll() {
  if (!requireKb()) return
  const path = dirPath.value.trim()
  if (!path) {
    ElMessage.warning(t('toast.dirPathRequired'))
    return
  }
  const extensions = dirExts.value
    .split(/[,，\s]+/)
    .map((s) => s.trim().replace(/^\./, ''))
    .filter(Boolean)
  stopDirPoll()
  dirImporting.value = true
  dirFinished.value = false
  dirProgress.value = 0
  dirStats.value = { done: 0, success: 0, failed: 0, total: 0 }
  dirCurrent.value = ''
  dirErrors.value = []
  try {
    const { jobId } = await startDirImport(path, extensions, dirRecursive.value, selectedKbId.value)
    dirPollTimer = setInterval(() => pollDirImport(jobId), 1500)
    pollDirImport(jobId)
  } catch (e) {
    dirImporting.value = false
    ElMessage.error(e.message)
  }
}

async function pollDirImport(jobId) {
  try {
    const p = await fetchDirImport(jobId)
    dirProgress.value = p.percent || 0
    dirStats.value = { done: p.done, success: p.success, failed: p.failed, skipped: p.skipped || 0, total: p.total }
    dirCurrent.value = p.current || ''
    dirErrors.value = p.errors || []
    if (p.status === 'finished') {
      stopDirPoll()
      dirImporting.value = false
      dirFinished.value = true
      const parts = [t('manage.dirStatSuccess', { count: p.success }), t('manage.dirStatFailed', { count: p.failed })]
      if (p.skipped) parts.push(t('manage.dirStatSkipped', { count: p.skipped }))
      ElMessage.success(t('toast.dirImportDone', { parts: parts.join(t('manage.uploadPartJoin')), total: p.total }))
    }
  } catch (e) {
    stopDirPoll()
    dirImporting.value = false
    ElMessage.error(e.message)
  }
}

const dirProgressStatus = computed(() => (dirFinished.value ? 'success' : 'undefined'))
</script>

<template>
  <div class="manage-page">
    <div class="m-header">
      <h1 class="m-title">{{ t('manage.title') }}</h1>
      <div class="m-header-right">
        <LangSwitch />
        <template v-if="isLoggedIn()">
          <span class="admin-chip" :title="t('header.adminChip', { name: auth.username })">{{ auth.username }}</span>
          <el-button text @click="ui.pwdVisible = true">{{ t('header.changePassword') }}</el-button>
          <el-button text @click="doLogout">{{ t('header.logout') }}</el-button>
        </template>
        <el-button type="primary" plain @click="emit('back')">{{ t('header.backToQa') }}</el-button>
      </div>
    </div>

    <el-tabs v-model="activeTab" type="border-card" class="manage-tabs" @tab-click="onTabClick">
      <!-- 知识库更新 -->
      <el-tab-pane :label="t('manage.tabs.kb')" name="kb">
        <el-card shadow="never" class="m-card" body-class="m-card-body">
          <div class="kb-select-row">
            <span class="kb-select-label">{{ t('manage.targetKb') }}</span>
            <el-select v-model="selectedKbId" :placeholder="t('manage.selectKb')" style="width: 260px">
              <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
            </el-select>
            <span class="kb-select-hint">{{ t('manage.kbHintUpload') }}</span>
          </div>
          <el-upload
            v-model:file-list="fileList"
            :auto-upload="false"
            multiple
            drag
            :show-file-list="true"
            accept=".pdf,.doc,.docx,.txt,.html,.htm,.md,.markdown,.mhtml,.mht,.chm,.ppt,.pptx,.xls,.xlsx,.xlsm,.csv,.epub,.mobi,.azw,.azw3"
          >
            <el-icon class="el-icon--upload"><UploadFilled /></el-icon>
            <div class="el-upload__text">{{ t('manage.dropFile') }}</div>
            <template #tip>
              <div class="el-upload__tip">{{ t('manage.uploadTip') }}</div>
            </template>
          </el-upload>
          <div class="upload-actions">
            <el-button type="primary" :loading="uploading" @click="uploadAll">
              {{ uploading ? t('manage.uploading') : t('manage.startUpload') }}
            </el-button>
          </div>
          <div v-if="uploadStatus" class="upload-status">{{ uploadStatusText }}</div>

          <el-divider>
            <span class="divider-text">{{ t('manage.orPaste') }}</span>
          </el-divider>
          <el-input
            v-model="knowledgeText"
            type="textarea"
            :rows="8"
            resize="none"
            :placeholder="t('manage.pastePlaceholder')"
          />
          <el-button class="ingest-btn" type="success" :loading="ingesting" @click="ingest">
            {{ t('manage.writeToKb') }}
          </el-button>
        </el-card>
      </el-tab-pane>

      <!-- 目录导入 -->
      <el-tab-pane :label="t('manage.tabs.dir')" name="dir">
        <el-alert
          v-if="dirImportSettings && !dirImportSettings.enabled"
          type="warning"
          show-icon
          :closable="false"
          :title="t('manage.dirDisabledTitle')"
          :description="t('manage.dirDisabledDesc')"
          class="dir-alert"
        />
        <el-card shadow="never" class="m-card">
          <div class="kb-select-row">
            <span class="kb-select-label">{{ t('manage.targetKb') }}</span>
            <el-select v-model="selectedKbId" :placeholder="t('manage.selectKb')" style="width: 260px" :disabled="dirImporting">
              <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
            </el-select>
            <span class="kb-select-hint">{{ t('manage.kbHintDir') }}</span>
          </div>
          <div class="dir-field">
            <div class="dir-label">{{ t('manage.dirPath') }}</div>
            <el-input v-model="dirPath" :placeholder="dirBaseHint" :disabled="dirImporting || !dirEnabled" clearable />
          </div>
          <div class="dir-field">
            <div class="dir-label">{{ t('manage.dirExts') }}</div>
            <el-input v-model="dirExts" :placeholder="t('manage.dirExtsPlaceholder')" :disabled="dirImporting || !dirEnabled" clearable />
          </div>
          <div class="dir-field">
            <el-checkbox v-model="dirRecursive" :disabled="dirImporting || !dirEnabled">{{ t('manage.dirRecursive') }}</el-checkbox>
          </div>
          <div class="dir-actions">
            <el-button v-if="!dirImporting" type="warning" :disabled="!dirEnabled" @click="startDirImportAll">
              {{ t('manage.startImport') }}
            </el-button>
            <el-button v-else type="danger" plain @click="closeDirImport">{{ t('manage.cancelImport') }}</el-button>
          </div>
          <div v-if="dirImporting" class="dir-running">
            <el-progress :percentage="dirProgress" :status="dirProgressStatus" />
            <div class="dir-stat">
              {{ t('manage.dirStatProcessed', { done: dirStats.done, total: dirStats.total }) }} ｜ {{ t('manage.dirStatSuccess', { count: dirStats.success }) }}<template v-if="dirStats.skipped"> ｜ {{ t('manage.dirStatSkipped', { count: dirStats.skipped }) }}</template> ｜ {{ t('manage.dirStatFailed', { count: dirStats.failed }) }}
            </div>
            <div v-if="dirCurrent" class="dir-current">{{ t('manage.dirCurrent', { name: dirCurrent }) }}</div>
          </div>
          <div v-if="dirImporting" class="dir-hint">{{ t('manage.dirRunningHint') }}</div>
          <div v-if="dirFinished" class="dir-hint dir-done">{{ t('manage.dirDone') }}</div>
          <div v-if="dirErrors.length" class="dir-errors">
            <div class="dir-errors-title">{{ t('manage.dirErrorsTitle') }}</div>
            <div v-for="(e, i) in dirErrors.slice(0, 20)" :key="i" class="dir-error">{{ e }}</div>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 上传记录 -->
      <el-tab-pane :label="t('manage.tabs.uploads')" name="uploads">
        <div class="uploads-toolbar">
          <el-select v-model="uploadKbId" :placeholder="t('common.allKbs')" clearable style="width: 200px"
                     @change="handleSearch">
            <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
          </el-select>
          <el-input v-model="searchKeyword" :placeholder="t('manage.searchUploads')" clearable
                    style="width: 320px" @keyup.enter="handleSearch" />
          <el-button type="primary" @click="handleSearch">{{ t('common.search') }}</el-button>
          <el-button v-if="searchKeyword || uploadKbId != null" @click="clearSearch">{{ t('common.reset') }}</el-button>
          <span class="uploads-total">{{ t('manage.total', { total }) }}</span>
          <el-button type="warning" plain :loading="reindexing" style="margin-left: auto"
                     @click="rebuildPdfIndex">{{ t('manage.rebuildPdf') }}</el-button>
          <el-button type="warning" plain :loading="extractingImages"
                     @click="rebuildImageIndex">{{ t('manage.extractImages') }}</el-button>
          <el-button type="warning" plain :loading="ocrRunning" @click="runImageOcr">
            {{ ocrRunning ? t('manage.ocrRunning', { done: ocrDone, total: ocrTotal }) : t('manage.imageOcr') }}
          </el-button>
          <el-button type="warning" plain :loading="reindexingImages"
                     @click="rebuildImageVectorIndex">{{ t('manage.rebuildImageIndex') }}</el-button>
          <el-button type="primary" plain @click="loadUploads">{{ t('common.refresh') }}</el-button>
        </div>
        <el-table :data="uploads" v-loading="recordsLoading" border height="55vh" stripe>
          <el-table-column prop="id" :label="t('manage.col.id')" width="70" align="center" />
          <el-table-column prop="fileName" :label="t('manage.col.fileName')" min-width="200" show-overflow-tooltip />
          <el-table-column :label="t('manage.col.kb')" width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.kbId == null ? '-' : (kbNameMap[row.kbId] || '#' + row.kbId) }}</template>
          </el-table-column>
          <el-table-column :label="t('manage.col.size')" width="110" align="center">
            <template #default="{ row }">{{ formatSize(row.fileSize) }}</template>
          </el-table-column>
          <el-table-column prop="contentType" :label="t('manage.col.type')" width="150" show-overflow-tooltip />
          <el-table-column prop="uploadIp" :label="t('manage.col.uploadIp')" width="160" show-overflow-tooltip />
          <el-table-column prop="username" :label="t('manage.col.user')" width="120" />
          <el-table-column prop="createdAt" :label="t('manage.col.uploadedAt')" width="180" />
          <el-table-column :label="t('manage.col.actions')" width="200" align="center">
            <template #default="{ row }">
              <el-button link type="primary" @click="preview(row)">{{ t('common.preview') }}</el-button>
              <el-button link type="primary" @click="download(row)">{{ t('common.download') }}</el-button>
              <el-button v-if="kbDeleteEnabled" link type="danger" @click="removeUpload(row)">{{ t('common.delete') }}</el-button>
            </template>
          </el-table-column>
          <template #empty><span>{{ t('manage.emptyUploads') }}</span></template>
        </el-table>
        <div class="uploads-pager">
          <el-pagination background layout="total, sizes, prev, pager, next, jumper"
                         :total="total" :current-page="page" :page-size="size"
                         :page-sizes="[10, 20, 50, 100]"
                         @current-change="page = $event; loadUploads()"
                         @size-change="size = $event; handleSizeChange()" />
        </div>
        <div v-if="!kbDeleteEnabled" class="kb-hint">{{ t('manage.deleteDisabled') }}</div>
      </el-tab-pane>

      <!-- 问答记录 -->
      <el-tab-pane :label="t('manage.tabs.qa')" name="qa">
        <div class="kb-select-row">
          <span class="kb-select-label">{{ t('manage.promoteTo') }}</span>
          <el-select v-model="selectedKbId" :placeholder="t('manage.selectKb')" style="width: 260px">
            <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
          </el-select>
          <span class="kb-select-hint">{{ t('manage.kbHintPromote') }}</span>
        </div>
        <div class="uploads-toolbar">
          <el-input v-model="qSearchKeyword" :placeholder="t('manage.searchQuestions')" clearable
                    style="width: 320px" @keyup.enter="qSearch" />
          <el-button type="primary" @click="qSearch">{{ t('common.search') }}</el-button>
          <el-button v-if="qSearchKeyword" @click="qClearSearch">{{ t('common.reset') }}</el-button>
          <span class="uploads-total">{{ t('manage.total', { total: qTotal }) }}</span>
          <el-button type="primary" plain style="margin-left: auto" @click="loadQuestions">{{ t('common.refresh') }}</el-button>
        </div>
        <el-table :data="questions" v-loading="questionsLoading" border height="46vh" stripe
                  highlight-current-row @row-click="(row) => selectedQA = row">
          <el-table-column prop="id" :label="t('manage.col.id')" width="70" align="center" />
          <el-table-column prop="question" :label="t('manage.col.question')" min-width="220" show-overflow-tooltip />
          <el-table-column prop="answer" :label="t('manage.col.answer')" min-width="260" show-overflow-tooltip />
          <el-table-column prop="ip" :label="t('manage.col.ip')" width="160" show-overflow-tooltip />
          <el-table-column prop="username" :label="t('manage.col.user')" width="120" />
          <el-table-column :label="t('manage.col.askedAt')" width="180">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column :label="t('manage.col.actions')" width="130" align="center" fixed="right">
            <template #default="{ row }">
              <el-button v-if="row.knowledgeAdded" size="small" type="success" plain disabled>{{ t('manage.inKb') }}</el-button>
              <el-button v-else size="small" type="primary" plain :loading="promotingId === row.id" @click="promoteToKnowledge(row)">{{ t('manage.addToKb') }}</el-button>
            </template>
          </el-table-column>
          <template #empty><span>{{ t('manage.emptyQuestions') }}</span></template>
        </el-table>
        <div class="uploads-pager">
          <el-pagination background layout="total, sizes, prev, pager, next, jumper"
                         :total="qTotal" :current-page="qPage" :page-size="qSize"
                         :page-sizes="[10, 20, 50, 100]"
                         @current-change="qPage = $event; loadQuestions()"
                         @size-change="qSize = $event; qSizeChange()" />
        </div>
        <div v-if="selectedQA" class="qa-preview">
          <div class="qa-preview-head">{{ t('manage.qaPreview') }} <span class="qa-preview-clear" @click="selectedQA = null">{{ t('common.close') }} ×</span></div>
          <div class="qa-preview-q">{{ t('manage.qaQuestion', { question: selectedQA.question }) }}</div>
          <div class="qa-preview-a">{{ t('manage.qaAnswer', { answer: selectedQA.answer }) }}</div>
        </div>
      </el-tab-pane>

      <!-- 知识库管理 -->
      <el-tab-pane :label="t('manage.tabs.kbManage')" name="kbmanage">
        <el-card shadow="never" class="m-card">
          <div class="kb-create-row">
            <el-input v-model="newKbName" :placeholder="t('manage.kbNamePlaceholder')" style="width: 240px" clearable
                      @keyup.enter="doCreateKb" />
            <el-input v-model="newKbDesc" :placeholder="t('manage.kbDescPlaceholder')" style="width: 320px" clearable
                      @keyup.enter="doCreateKb" />
            <el-button type="primary" @click="doCreateKb">{{ t('manage.createKb') }}</el-button>
            <el-button plain :loading="kbLoading" style="margin-left: auto" @click="loadKbs">{{ t('common.refresh') }}</el-button>
          </div>
          <el-table :data="kbs" v-loading="kbLoading" border stripe>
            <el-table-column prop="id" :label="t('manage.col.id')" width="80" align="center" />
            <el-table-column prop="name" :label="t('manage.col.name')" min-width="180" show-overflow-tooltip />
            <el-table-column prop="description" :label="t('manage.col.description')" min-width="260" show-overflow-tooltip>
              <template #default="{ row }">{{ row.description || '-' }}</template>
            </el-table-column>
            <el-table-column :label="t('manage.col.createdAt')" width="180">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column :label="t('manage.col.actions')" width="160" align="center" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="renameKb(row)">{{ t('common.rename') }}</el-button>
                <el-button v-if="kbDeleteEnabled" link type="danger" @click="removeKb(row)">{{ t('common.delete') }}</el-button>
              </template>
            </el-table-column>
            <template #empty><span>{{ t('manage.emptyKbs') }}</span></template>
          </el-table>
          <div v-if="!kbDeleteEnabled" class="kb-hint">{{ t('manage.deleteDisabled') }}</div>
          <div v-else class="kb-hint">{{ t('manage.kbDeleteHint') }}</div>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 文件内容预览：右侧抽屉打开（与对话页来源预览一致），按文件类型选择渲染方式 -->
    <el-drawer v-model="previewDrawer" :title="t('manage.filePreviewTitle', { name: previewFileName })" direction="rtl" size="60%"
               class="preview-drawer">
      <DocumentPreview :storage-ref="previewStorageRef" :file-name="previewFileName" />
      <template #footer>
        <el-button @click="previewDrawer = false">{{ t('common.close') }}</el-button>
        <el-button type="primary" @click="download({ storageRef: previewStorageRef })">{{ t('manage.downloadOriginal') }}</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<script>
export default {
  data() {
    return { activeTab: 'kb' }
  },
}
</script>

<style scoped>
.manage-page {
  height: 100vh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: #f5f7fa;
}

:global(html),
:global(body) {
  height: 100%;
  margin: 0;
  overflow: hidden;
}

.m-header {
  display: flex;
  align-items: center;
  padding: 0 16px;
  height: 56px;
  background: #fff;
  border-bottom: 1px solid #eee;
}

.m-title {
  font-size: 18px;
  margin: 0;
}

.m-header-right {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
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

.manage-tabs {
  flex: 1;
  min-height: 0;
  margin: 12px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.manage-tabs :deep(.el-tabs__content) {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.m-card {
  border: none;
  box-shadow: none;
}

.upload-actions {
  margin-top: 12px;
}

.ingest-btn {
  margin-top: 12px;
  width: 100%;
}

.upload-status {
  margin-top: 8px;
  padding: 8px 10px;
  font-size: 13px;
  line-height: 1.5;
  color: #606266;
  background: #f4f6f8;
  border: 1px solid #ebeef5;
  border-radius: 6px;
}

.divider-text {
  font-size: 13px;
  color: #909399;
}

.uploads-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}

.kb-select-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 14px;
  padding: 10px 12px;
  background: #f4f8ff;
  border: 1px solid #d9ecff;
  border-radius: 6px;
}

.kb-select-label {
  font-size: 13px;
  color: #606266;
  flex-shrink: 0;
}

.kb-select-hint {
  font-size: 12px;
  color: #909399;
}

.kb-create-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
}

.kb-hint {
  margin-top: 10px;
  font-size: 12px;
  color: #e6a23c;
}

.uploads-total {
  font-size: 13px;
  color: #909399;
}

.uploads-pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.qa-preview {
  margin-top: 12px;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  background: #fff;
  height: 20vh;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
}
.qa-preview-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  background: #f5f7fa;
  border-bottom: 1px solid #ebedf0;
}
.qa-preview-clear {
  cursor: pointer;
  color: #909399;
  font-weight: 400;
}
.qa-preview-clear:hover {
  color: #409eff;
}
.qa-preview-q,
.qa-preview-a {
  padding: 8px 12px;
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.qa-preview-q {
  color: #f56c6c;
  background: #fff9f9;
  border-bottom: 1px dashed #f0f0f0;
}
.qa-preview-a {
  color: #303133;
}

.dir-field {
  margin-bottom: 12px;
  max-width: 560px;
}

.dir-label {
  font-size: 13px;
  color: #606266;
  margin-bottom: 6px;
}

.dir-running {
  margin-top: 4px;
}

.dir-stat {
  margin-top: 8px;
  font-size: 13px;
  color: #606266;
}

.dir-current {
  margin-top: 4px;
  font-size: 13px;
  color: #909399;
  word-break: break-all;
}

.dir-hint {
  margin-top: 8px;
  font-size: 12px;
  color: #e6a23c;
}

.dir-done {
  color: #67c23a;
}

.dir-errors {
  margin-top: 10px;
  max-height: 140px;
  overflow-y: auto;
}

.dir-errors-title {
  font-size: 12px;
  color: #f56c6c;
  margin-bottom: 4px;
}

.dir-error {
  font-size: 12px;
  color: #f56c6c;
  word-break: break-all;
}

</style>
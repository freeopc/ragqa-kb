<script setup>
import { ref, computed, onBeforeUnmount, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { UploadFilled } from '@element-plus/icons-vue'
import { auth, isLoggedIn, ui, clearSession } from './auth'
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
  ElMessage.success('已退出管理登录')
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
    ElMessage.error('加载知识库失败：' + e.message)
  } finally {
    kbLoading.value = false
  }
}

/** 写库类操作前校验必须已选定目标知识库 */
function requireKb() {
  if (selectedKbId.value == null) {
    ElMessage.warning('请先选择目标知识库')
    return false
  }
  return true
}

async function doCreateKb() {
  if (!requireAdmin()) return
  const name = newKbName.value.trim()
  if (!name) {
    ElMessage.warning('请输入知识库名称')
    return
  }
  try {
    await createKb(name, newKbDesc.value.trim())
    newKbName.value = ''
    newKbDesc.value = ''
    ElMessage.success('已新建知识库')
    await loadKbs()
  } catch (e) {
    ElMessage.error('新建失败：' + e.message)
  }
}

async function renameKb(row) {
  if (!requireAdmin()) return
  let name
  try {
    const r = await ElMessageBox.prompt('新的知识库名称', '重命名知识库', {
      inputValue: row.name,
      inputValidator: (v) => (v && v.trim() ? true : '名称不能为空'),
    })
    name = r.value.trim()
  } catch {
    return // 用户取消
  }
  try {
    await updateKb(row.id, name, row.description)
    ElMessage.success('已重命名')
    await loadKbs()
  } catch (e) {
    ElMessage.error('重命名失败：' + e.message)
  }
}

async function removeKb(row) {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      `确定删除知识库「${row.name}」吗？该库内的向量块与上传记录将一并清除，操作不可恢复。`,
      '删除确认',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消', confirmButtonClass: 'el-button--danger' }
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await deleteKb(row.id)
    ElMessage.success(`已删除知识库（清理向量块 ${r.chunks} 个、上传记录 ${r.files} 条）`)
    await loadKbs()
  } catch (e) {
    ElMessage.error('删除失败：' + e.message)
  }
}

// ---------- 上传文件 / 写入知识库 ----------
const fileList = ref([])
const uploading = ref(false)
const uploadStatus = ref('')

async function uploadAll() {
  if (!requireKb()) return
  const raws = fileList.value.map((f) => f.raw).filter(Boolean)
  if (!raws.length) {
    ElMessage.warning('请先选择要上传的文件')
    return
  }
  uploading.value = true
  uploadStatus.value = `正在上传并解析 ${raws.length} 个文件，请耐心等待（大文件需较长时间）...`
  try {
    const data = await uploadFiles(raws, selectedKbId.value)
    const parts = [`写入 ${data.ingested} 个文本块`]
    if (data.skipped) parts.push(`跳过重复 ${data.skipped} 个`)
    if (data.failed) parts.push(`失败 ${data.failed} 个`)
    uploadStatus.value = `完成：${parts.join('，')}`
    ElMessage.success(uploadStatus.value)
    fileList.value = []
  } catch (e) {
    uploadStatus.value = '上传失败：' + (e.message || '请检查后端服务')
    ElMessage.error(uploadStatus.value)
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
    ElMessage.warning('请先输入要写入知识库的内容')
    return
  }
  ingesting.value = true
  try {
    const data = await ingestTexts([text], selectedKbId.value)
    ElMessage.success(`已写入 ${data.ingested} 个文本块`)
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
      `确定删除文件「${row.fileName}」吗？该文件生成的向量块、图谱与原文件将一并清除，操作不可恢复。`,
      '删除确认',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消', confirmButtonClass: 'el-button--danger' }
    )
  } catch {
    return // 用户取消
  }
  try {
    const r = await deleteUpload(row.id)
    ElMessage.success(
      `已删除文件（清理向量块 ${r.chunks} 个${r.fileDeleted ? '，原文件已删除' : ''}）`
    )
    await loadUploads()
  } catch (e) {
    ElMessage.error('删除失败：' + e.message)
  }
}

/** 重建 PDF 索引：把所有已上传的 PDF 按页重新解析入库，来源预览才能跳到命中页。 */
const reindexing = ref(false)

async function rebuildPdfIndex() {
  if (!requireAdmin()) return
  try {
    await ElMessageBox.confirm(
      '将重新解析所有已上传的 PDF 并重建向量块，使来源可定位到具体页码。'
        + '文件较多时耗时较长（每个文本块都要调用 embedding），期间请保持页面打开。',
      '重建 PDF 索引',
      { type: 'warning', confirmButtonText: '开始重建', cancelButtonText: '取消' }
    )
  } catch {
    return // 用户取消
  }
  reindexing.value = true
  try {
    const r = await reindexPdf()
    const extra = `${r.skipped ? `，跳过 ${r.skipped}` : ''}${r.failed ? `，失败 ${r.failed}` : ''}`
    ElMessage.success(`PDF 重建完成：共 ${r.total} 个，重建 ${r.reindexed} 个${extra}，写入 ${r.chunks} 块`)
  } catch (e) {
    ElMessage.error('重建失败：' + e.message)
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
      '将重新解析所有已上传文档并抽取其中的图片，供「图片长廊」浏览。'
        + '可重复执行，已抽过的会先清空再重抽；文件较多时耗时较长，期间请保持页面打开。',
      '提取图片',
      { type: 'warning', confirmButtonText: '开始提取', cancelButtonText: '取消' }
    )
  } catch {
    return // 用户取消
  }
  extractingImages.value = true
  try {
    const r = await extractImages()
    const extra = `${r.skipped ? `，跳过 ${r.skipped}` : ''}${r.failed ? `，失败 ${r.failed}` : ''}`
    ElMessage.success(`图片提取完成：扫描 ${r.files} 个文件，抽取 ${r.images} 张${extra}`)
  } catch (e) {
    ElMessage.error('提取失败：' + e.message)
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
      ElMessage.success('所有图片都已识别过，无需重复执行')
      return
    }
  } catch (e) {
    ElMessage.error('读取 OCR 状态失败：' + e.message)
    return
  }
  try {
    await ElMessageBox.confirm(
      `将对 ${pending} 张尚未识别的图片调用百炼 OCR 逐张识别（会产生接口调用费用），`
        + '任务在后台执行，可随时关掉页面，进度会保留。是否继续？',
      '图片 OCR',
      { type: 'warning', confirmButtonText: '开始识别', cancelButtonText: '取消' }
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
    ElMessage.error('启动 OCR 失败：' + e.message)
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
        ElMessage.warning(`图片 OCR 结束：成功 ${st.done} 张，失败 ${st.failed} 张（可再次点击重试）`)
      } else {
        ElMessage.success(`图片 OCR 完成：共识别 ${st.done} 张`)
      }
    } catch (e) {
      ocrRunning.value = false
      ElMessage.error('查询 OCR 进度失败：' + e.message)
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
      '将把已识别文字的图片重新写入向量库（会重算图片文本的向量，图片较多时可能需要十几分钟）。'
        + '完成后问答检索可直接命中图片并展示缩略图。是否继续？',
      '重建图片索引',
      { type: 'warning', confirmButtonText: '开始重建', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  reindexingImages.value = true
  try {
    const r = await reindexImages()
    ElMessage.success(`图片索引重建完成：写入 ${r.indexed} 张图片`)
  } catch (e) {
    ElMessage.error('重建图片索引失败：' + e.message)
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
      ElMessage.success('已加入知识库')
      row.knowledgeAdded = true
    } else if (data.status === 'skipped') {
      row.knowledgeAdded = true
      ElMessage.info('该问答已加入过知识库')
    } else if (data.status === 'notfound') {
      ElMessage.warning('记录不存在')
    } else if (data.status === 'empty') {
      ElMessage.warning('问题或回答为空，无法入库')
    } else {
      ElMessage.info('处理完成')
    }
  } catch (e) {
    ElMessage.error('加入知识库失败：' + (e.message || '请检查后端服务'))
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
  return base ? `仅允许导入 ${base} 及其子目录` : '例如：/data/knowledge 或 D:\\knowledge'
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
    ElMessage.warning('请输入服务器目录绝对路径')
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
      const parts = [`成功 ${p.success}`, `失败 ${p.failed}`]
      if (p.skipped) parts.push(`跳过重复 ${p.skipped}`)
      ElMessage.success(`目录导入完成：${parts.join('，')}（共 ${p.total}）`)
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
      <h1 class="m-title">ROMeo 知识库管理</h1>
      <div class="m-header-right">
        <template v-if="isLoggedIn()">
          <span class="admin-chip" :title="'管理员：' + auth.username">{{ auth.username }}</span>
          <el-button text @click="ui.pwdVisible = true">修改密码</el-button>
          <el-button text @click="doLogout">退出</el-button>
        </template>
        <el-button type="primary" plain @click="emit('back')">返回问答</el-button>
      </div>
    </div>

    <el-tabs v-model="activeTab" type="border-card" class="manage-tabs" @tab-click="onTabClick">
      <!-- 知识库更新 -->
      <el-tab-pane label="知识库更新" name="kb">
        <el-card shadow="never" class="m-card" body-class="m-card-body">
          <div class="kb-select-row">
            <span class="kb-select-label">目标知识库</span>
            <el-select v-model="selectedKbId" placeholder="请选择目标知识库" style="width: 260px">
              <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
            </el-select>
            <span class="kb-select-hint">上传的文件与粘贴的文本将写入该知识库</span>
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
            <div class="el-upload__text">将文件拖到此处，或 <em>点击选择</em></div>
            <template #tip>
              <div class="el-upload__tip">支持 PDF、Word、Excel（xls/xlsx/xlsm/csv）、Text、HTML、Markdown、MHTML/MHT、CHM、PowerPoint、EPUB、MOBI、AZW/AZW3 等格式，可多选</div>
            </template>
          </el-upload>
          <div class="upload-actions">
            <el-button type="primary" :loading="uploading" @click="uploadAll">
              {{ uploading ? '正在上传...' : '开始上传' }}
            </el-button>
          </div>
          <div v-if="uploadStatus" class="upload-status">{{ uploadStatus }}</div>

          <el-divider>
            <span class="divider-text">或粘贴文本</span>
          </el-divider>
          <el-input
            v-model="knowledgeText"
            type="textarea"
            :rows="8"
            resize="none"
            placeholder="在此粘贴一段知识文本，点击“写入知识库”后即可在问答中使用"
          />
          <el-button class="ingest-btn" type="success" :loading="ingesting" @click="ingest">
            写入知识库
          </el-button>
        </el-card>
      </el-tab-pane>

      <!-- 目录导入 -->
      <el-tab-pane label="目录导入" name="dir">
        <el-alert
          v-if="dirImportSettings && !dirImportSettings.enabled"
          type="warning"
          show-icon
          :closable="false"
          title="目录导入功能未开放"
          :description="'请在服务器配置 rag.dir-import.enabled=true 后重启生效'"
          class="dir-alert"
        />
        <el-card shadow="never" class="m-card">
          <div class="kb-select-row">
            <span class="kb-select-label">目标知识库</span>
            <el-select v-model="selectedKbId" placeholder="请选择目标知识库" style="width: 260px" :disabled="dirImporting">
              <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
            </el-select>
            <span class="kb-select-hint">导入的文件将写入该知识库</span>
          </div>
          <div class="dir-field">
            <div class="dir-label">目录绝对路径</div>
            <el-input v-model="dirPath" :placeholder="dirBaseHint" :disabled="dirImporting || !dirEnabled" clearable />
          </div>
          <div class="dir-field">
            <div class="dir-label">扩展名过滤（逗号分隔，留空用默认支持的全部格式）</div>
            <el-input v-model="dirExts" placeholder="例如：pdf,docx,md" :disabled="dirImporting || !dirEnabled" clearable />
          </div>
          <div class="dir-field">
            <el-checkbox v-model="dirRecursive" :disabled="dirImporting || !dirEnabled">包含子目录</el-checkbox>
          </div>
          <div class="dir-actions">
            <el-button v-if="!dirImporting" type="warning" :disabled="!dirEnabled" @click="startDirImportAll">
              开始导入
            </el-button>
            <el-button v-else type="danger" plain @click="closeDirImport">取消导入</el-button>
          </div>
          <div v-if="dirImporting" class="dir-running">
            <el-progress :percentage="dirProgress" :status="dirProgressStatus" />
            <div class="dir-stat">
              已处理 {{ dirStats.done }}/{{ dirStats.total }} ｜ 成功 {{ dirStats.success }}<template v-if="dirStats.skipped"> ｜ 跳过重复 {{ dirStats.skipped }}</template> ｜ 失败 {{ dirStats.failed }}
            </div>
            <div v-if="dirCurrent" class="dir-current">当前：{{ dirCurrent }}</div>
          </div>
          <div v-if="dirImporting" class="dir-hint">正在导入，请勿离开本页…</div>
          <div v-if="dirFinished" class="dir-hint dir-done">导入完成，可在「上传记录」中查看。</div>
          <div v-if="dirErrors.length" class="dir-errors">
            <div class="dir-errors-title">错误明细（截断显示）：</div>
            <div v-for="(e, i) in dirErrors.slice(0, 20)" :key="i" class="dir-error">{{ e }}</div>
          </div>
        </el-card>
      </el-tab-pane>

      <!-- 上传记录 -->
      <el-tab-pane label="上传记录" name="uploads">
        <div class="uploads-toolbar">
          <el-select v-model="uploadKbId" placeholder="全部知识库" clearable style="width: 200px"
                     @change="handleSearch">
            <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
          </el-select>
          <el-input v-model="searchKeyword" placeholder="按文件名 / 用户名 / 上传 IP 搜索" clearable
                    style="width: 320px" @keyup.enter="handleSearch" />
          <el-button type="primary" @click="handleSearch">查询</el-button>
          <el-button v-if="searchKeyword || uploadKbId != null" @click="clearSearch">重置</el-button>
          <span class="uploads-total">共 {{ total }} 条</span>
          <el-button type="warning" plain :loading="reindexing" style="margin-left: auto"
                     @click="rebuildPdfIndex">重建 PDF 索引</el-button>
          <el-button type="warning" plain :loading="extractingImages"
                     @click="rebuildImageIndex">提取图片</el-button>
          <el-button type="warning" plain :loading="ocrRunning" @click="runImageOcr">
            {{ ocrRunning ? `识别中 ${ocrDone}/${ocrTotal}` : '图片 OCR' }}
          </el-button>
          <el-button type="warning" plain :loading="reindexingImages"
                     @click="rebuildImageVectorIndex">重建图片索引</el-button>
          <el-button type="primary" plain @click="loadUploads">刷新</el-button>
        </div>
        <el-table :data="uploads" v-loading="recordsLoading" border height="55vh" stripe>
          <el-table-column prop="id" label="ID" width="70" align="center" />
          <el-table-column prop="fileName" label="文件名" min-width="200" show-overflow-tooltip />
          <el-table-column label="知识库" width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.kbId == null ? '-' : (kbNameMap[row.kbId] || '#' + row.kbId) }}</template>
          </el-table-column>
          <el-table-column label="大小" width="110" align="center">
            <template #default="{ row }">{{ formatSize(row.fileSize) }}</template>
          </el-table-column>
          <el-table-column prop="contentType" label="类型" width="150" show-overflow-tooltip />
          <el-table-column prop="uploadIp" label="上传 IP" width="160" show-overflow-tooltip />
          <el-table-column prop="username" label="用户" width="120" />
          <el-table-column prop="createdAt" label="上传时间" width="180" />
          <el-table-column label="操作" width="200" align="center">
            <template #default="{ row }">
              <el-button link type="primary" @click="preview(row)">预览</el-button>
              <el-button link type="primary" @click="download(row)">下载</el-button>
              <el-button v-if="kbDeleteEnabled" link type="danger" @click="removeUpload(row)">删除</el-button>
            </template>
          </el-table-column>
          <template #empty><span>暂无上传记录</span></template>
        </el-table>
        <div class="uploads-pager">
          <el-pagination background layout="total, sizes, prev, pager, next, jumper"
                         :total="total" :current-page="page" :page-size="size"
                         :page-sizes="[10, 20, 50, 100]"
                         @current-change="page = $event; loadUploads()"
                         @size-change="size = $event; handleSizeChange()" />
        </div>
        <div v-if="!kbDeleteEnabled" class="kb-hint">删除功能未开放（配置 rag.kb.delete-enabled=true 后重启可开启）</div>
      </el-tab-pane>

      <!-- 问答记录 -->
      <el-tab-pane label="问答记录" name="qa">
        <div class="kb-select-row">
          <span class="kb-select-label">沉淀到</span>
          <el-select v-model="selectedKbId" placeholder="请选择目标知识库" style="width: 260px">
            <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
          </el-select>
          <span class="kb-select-hint">「加入知识库」的问答将写入该知识库</span>
        </div>
        <div class="uploads-toolbar">
          <el-input v-model="qSearchKeyword" placeholder="按问题 / 回答 / 用户名 / IP 搜索" clearable
                    style="width: 320px" @keyup.enter="qSearch" />
          <el-button type="primary" @click="qSearch">查询</el-button>
          <el-button v-if="qSearchKeyword" @click="qClearSearch">重置</el-button>
          <span class="uploads-total">共 {{ qTotal }} 条</span>
          <el-button type="primary" plain style="margin-left: auto" @click="loadQuestions">刷新</el-button>
        </div>
        <el-table :data="questions" v-loading="questionsLoading" border height="46vh" stripe
                  highlight-current-row @row-click="(row) => selectedQA = row">
          <el-table-column prop="id" label="ID" width="70" align="center" />
          <el-table-column prop="question" label="问题" min-width="220" show-overflow-tooltip />
          <el-table-column prop="answer" label="回答" min-width="260" show-overflow-tooltip />
          <el-table-column prop="ip" label="IP" width="160" show-overflow-tooltip />
          <el-table-column prop="username" label="用户" width="120" />
          <el-table-column label="提问时间" width="180">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="130" align="center" fixed="right">
            <template #default="{ row }">
              <el-button v-if="row.knowledgeAdded" size="small" type="success" plain disabled>已入知识库</el-button>
              <el-button v-else size="small" type="primary" plain :loading="promotingId === row.id" @click="promoteToKnowledge(row)">加入知识库</el-button>
            </template>
          </el-table-column>
          <template #empty><span>暂无问答记录</span></template>
        </el-table>
        <div class="uploads-pager">
          <el-pagination background layout="total, sizes, prev, pager, next, jumper"
                         :total="qTotal" :current-page="qPage" :page-size="qSize"
                         :page-sizes="[10, 20, 50, 100]"
                         @current-change="qPage = $event; loadQuestions()"
                         @size-change="qSize = $event; qSizeChange()" />
        </div>
        <div v-if="selectedQA" class="qa-preview">
          <div class="qa-preview-head">回答预览 <span class="qa-preview-clear" @click="selectedQA = null">关闭 ×</span></div>
          <div class="qa-preview-q">问：{{ selectedQA.question }}</div>
          <div class="qa-preview-a">答：{{ selectedQA.answer }}</div>
        </div>
      </el-tab-pane>

      <!-- 知识库管理 -->
      <el-tab-pane label="知识库管理" name="kbmanage">
        <el-card shadow="never" class="m-card">
          <div class="kb-create-row">
            <el-input v-model="newKbName" placeholder="知识库名称（必填，需唯一）" style="width: 240px" clearable
                      @keyup.enter="doCreateKb" />
            <el-input v-model="newKbDesc" placeholder="描述（选填）" style="width: 320px" clearable
                      @keyup.enter="doCreateKb" />
            <el-button type="primary" @click="doCreateKb">新建知识库</el-button>
            <el-button plain :loading="kbLoading" style="margin-left: auto" @click="loadKbs">刷新</el-button>
          </div>
          <el-table :data="kbs" v-loading="kbLoading" border stripe>
            <el-table-column prop="id" label="ID" width="80" align="center" />
            <el-table-column prop="name" label="名称" min-width="180" show-overflow-tooltip />
            <el-table-column prop="description" label="描述" min-width="260" show-overflow-tooltip>
              <template #default="{ row }">{{ row.description || '-' }}</template>
            </el-table-column>
            <el-table-column label="创建时间" width="180">
              <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="160" align="center" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="renameKb(row)">改名</el-button>
                <el-button v-if="kbDeleteEnabled" link type="danger" @click="removeKb(row)">删除</el-button>
              </template>
            </el-table-column>
            <template #empty><span>暂无知识库</span></template>
          </el-table>
          <div v-if="!kbDeleteEnabled" class="kb-hint">删除功能未开放（配置 rag.kb.delete-enabled=true 后重启可开启）</div>
          <div v-else class="kb-hint">删除知识库会一并清除该库内的向量块与上传记录，操作不可恢复。</div>
        </el-card>
      </el-tab-pane>
    </el-tabs>

    <!-- 文件内容预览：右侧抽屉打开（与对话页来源预览一致），按文件类型选择渲染方式 -->
    <el-drawer v-model="previewDrawer" :title="`文件预览：${previewFileName}`" direction="rtl" size="60%"
               class="preview-drawer">
      <DocumentPreview :storage-ref="previewStorageRef" :file-name="previewFileName" />
      <template #footer>
        <el-button @click="previewDrawer = false">关闭</el-button>
        <el-button type="primary" @click="download({ storageRef: previewStorageRef })">下载原文件</el-button>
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
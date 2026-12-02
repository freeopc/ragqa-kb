<template>
  <div class="doc-preview" ref="pvRoot">
    <div v-if="loading" class="pv-hint">{{ t('preview.loading') }}</div>
    <div v-if="errorText" class="pv-error">{{ errorText }}</div>

    <!-- 引用片段：PDF/图片等无法脚本定位的格式，或文本匹配没命中时，
         把本次引用的原文片段放在预览顶部，保证点开就能看到被引用的内容 -->
    <div v-if="locateNote" class="pv-locate">
      <div class="pv-locate-title">
        {{ t('preview.locateTitle') }}<span class="pv-locate-tip">{{ locateReason }}</span>
      </div>
      <div class="pv-locate-text">{{ locateNote.text }}</div>
    </div>

    <!-- PDF：交给浏览器内置阅读器（后端 /raw 支持 Range，大文件也能按页加载）。
         带页码时用 #page=N 直接跳到引用所在页 -->
    <iframe v-if="kind === 'pdf'" class="pv-frame" :src="pdfUrl" :title="fileName"></iframe>

    <div v-else-if="kind === 'image'" class="pv-center">
      <img :src="url" :alt="fileName" class="pv-image" />
    </div>

    <div v-else-if="kind === 'audio'" class="pv-center">
      <audio :src="url" controls class="pv-audio"></audio>
    </div>

    <video v-else-if="kind === 'video'" :src="url" controls class="pv-video"></video>

    <!-- HTML：后端以 text/html + CSP sandbox 返回。iframe 放开同源（但仍禁脚本、禁表单），
         父页面才能进入文档做文本定位与高亮 -->
    <iframe
      v-else-if="kind === 'html'"
      class="pv-frame pv-html-frame"
      :src="url"
      sandbox="allow-same-origin"
      :title="fileName"
      @load="scheduleLocate"
    ></iframe>

    <!-- Word：docx-preview 还原版式（段落、表格、样式、图片） -->
    <div v-else-if="kind === 'docx'" class="pv-docx-wrap">
      <div ref="docxHost" class="pv-docx"></div>
    </div>

    <!-- PPT：pptx-preview 逐页还原幻灯片版式 -->
    <div v-else-if="kind === 'pptx'" class="pv-scroll pv-pptx-wrap">
      <div ref="pptxHost" class="pv-pptx"></div>
    </div>

    <!-- CHM：后端纯 Java 解包，左侧目录树 + 右侧页面（sandbox iframe，脚本不执行） -->
    <div v-else-if="kind === 'chm'" class="pv-chm">
      <div class="pv-chm-nav">
        <el-tree
          v-if="chmTree.length"
          :data="chmTree"
          node-key="path"
          :props="{ label: 'name', children: 'children' }"
          default-expand-all
          highlight-current
          @node-click="openChmPage"
        />
        <div v-else class="pv-hint">{{ t('preview.chmNoNav') }}</div>
      </div>
      <iframe
        v-if="chmUrl"
        class="pv-chm-frame"
        :src="chmUrl"
        sandbox="allow-same-origin"
        :title="fileName"
        @load="scheduleLocate"
      ></iframe>
      <div v-else class="pv-hint pv-chm-empty">{{ t('preview.chmPickPage') }}</div>
    </div>

    <!-- Excel：exceljs 还原列宽、行高、字体、填充、边框与合并单元格 -->
    <div v-else-if="kind === 'xlsx'" class="pv-scroll pv-xlsx">
      <div v-if="sheetNames.length > 1" class="pv-tabs">
        <button
          v-for="(name, i) in sheetNames"
          :key="name + i"
          class="pv-tab"
          :class="{ active: i === activeSheet }"
          type="button"
          @click="switchSheet(i)"
        >{{ name }}</button>
      </div>
      <div v-if="hintText" class="pv-hint">{{ hintText }}</div>
      <table v-if="curSheet && curSheet.rows.length" class="pv-sheet">
        <colgroup>
          <col v-for="(w, ci) in curSheet.cols" :key="ci" :style="{ width: w + 'px' }" />
        </colgroup>
        <tbody>
          <tr v-for="(row, ri) in curSheet.rows" :key="ri"
              :style="row.height ? { height: row.height + 'px' } : null">
            <td v-for="(cell, ci) in row.cells" :key="ci"
                :rowspan="cell.rowspan" :colspan="cell.colspan" :style="cell.style">{{ cell.text }}</td>
          </tr>
        </tbody>
      </table>
      <div v-else-if="!loading" class="pv-hint">{{ t('preview.sheetEmpty') }}</div>
    </div>

    <template v-else-if="!loading">
      <div v-if="hintText" class="pv-hint">{{ hintText }}</div>

      <!-- CSV / 文本抽取出的制表符内容 -->
      <div v-if="rows.length" class="pv-scroll">
        <table class="pv-table">
          <tbody>
            <tr v-for="(row, ri) in rows" :key="ri">
              <td v-for="(cell, ci) in row" :key="ci">{{ cell }}</td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- Markdown -->
      <div v-else-if="kind === 'markdown'" class="pv-scroll">
        <div class="pv-md" v-html="mdHtml"></div>
      </div>

      <!-- 纯文本 / Office 抽取文本 -->
      <pre v-else class="pv-text">{{ text }}</pre>
    </template>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { renderAsync } from 'docx-preview'
import * as XLSX from 'xlsx'
import { chmPageUrl, fetchChmLocate, fetchChmToc, fetchPreview, fetchRawText, fetchXlsJson, rawUrl } from './api.js'
import { renderMarkdown } from './markdown.js'

const { t } = useI18n()

const props = defineProps({
  storageRef: { type: String, default: '' },
  fileName: { type: String, default: '' },
  // 需要定位的片段文本（引用来源点击时传入）：预览加载后滚动到该位置并高亮
  locate: { type: String, default: '' },
  // 命中片段所在页码（PDF 按页解析后才有，0 表示未知）：PDF 预览据此跳到对应页
  page: { type: Number, default: 0 },
})

const IMAGE = ['png', 'jpg', 'jpeg', 'gif', 'bmp', 'webp', 'svg']
const AUDIO = ['mp3', 'wav', 'ogg', 'oga', 'm4a', 'flac', 'aac']
const VIDEO = ['mp4', 'webm', 'mov', 'mkv', 'avi']
const DOCX = ['docx', 'docm', 'dotx']
const PPTX = ['pptx', 'pptm', 'ppsx', 'potx']
const XLSX_EXT = ['xlsx', 'xls', 'xlsm']
const SHEET = ['csv', 'tsv']
const HTML = ['html', 'htm']
const CHM = ['chm']
const OFFICE = ['doc', 'ppt', 'rtf', 'wps', 'et', 'dps']
const TEXT = ['txt', 'log', 'json', 'xml', 'yml', 'yaml', 'ini', 'conf', 'properties',
  'sql', 'java', 'py', 'js', 'ts', 'css', 'sh', 'bat']

/** 表格类预览的行/列上限，避免超大工作表把浏览器卡住 */
const MAX_ROWS = 2000
const MAX_COLS = 60

const ext = computed(() => {
  // 以存储键的扩展名为准：图片来源的 fileName 是原文档（如 xxx.pdf），
  // 若按它判断类型会把图片当 PDF 渲染。存储键没有扩展名时再回退到 fileName。
  const ref = (props.storageRef || '').toLowerCase()
  const refDot = ref.lastIndexOf('.')
  if (refDot > 0) {
    const fromRef = ref.slice(refDot + 1)
    if (/^[a-z0-9]{1,6}$/.test(fromRef)) {
      return fromRef
    }
  }
  const name = (props.fileName || '').toLowerCase()
  const i = name.lastIndexOf('.')
  return i >= 0 ? name.slice(i + 1) : ''
})

const kind = computed(() => {
  const e = ext.value
  if (e === 'pdf') return 'pdf'
  if (IMAGE.includes(e)) return 'image'
  if (AUDIO.includes(e)) return 'audio'
  if (VIDEO.includes(e)) return 'video'
  if (DOCX.includes(e)) return 'docx'
  if (PPTX.includes(e)) return 'pptx'
  if (XLSX_EXT.includes(e)) return 'xlsx'
  if (SHEET.includes(e)) return 'sheet'
  if (HTML.includes(e)) return 'html'
  if (CHM.includes(e)) return 'chm'
  if (e === 'md' || e === 'markdown') return 'markdown'
  if (OFFICE.includes(e)) return 'office'
  if (TEXT.includes(e)) return 'text'
  return 'unknown'
})

const url = computed(() => (props.storageRef ? rawUrl(props.storageRef) : ''))
// PDF 内置阅读器支持 #page=N：带页码时直接打开到引用所在页。
// 同一个 PDF 第二次点击只改 # 片段，浏览器不会重新导航（仍停在原页），
// 所以把页码同时放进查询参数，让 iframe 重新加载后再按 #page 跳转。
const pdfUrl = computed(() => {
  if (!url.value) return ''
  return props.page > 0 ? `${url.value}?pvPage=${props.page}#page=${props.page}` : url.value
})
const pvRoot = ref(null)
const docxHost = ref(null)
const pptxHost = ref(null)
const pptxViewer = ref(null)
const loading = ref(false)
// 预览失败信息：来自接口的报错已按语言本地化，直接展示；其余为本地词条
const error = ref(null)
const errorText = computed(() => {
  if (!error.value) return ''
  return error.value.key ? t(error.value.key, error.value.params) : error.value.raw
})
const text = ref('')
const rows = ref([])
// 提示文案存词条 key + 参数，切换语言时可重新渲染
const hint = ref(null)
const hintText = computed(() => (hint.value ? t(hint.value.key, hint.value.params) : ''))
const mdHtml = computed(() => (kind.value === 'markdown' ? renderMarkdown(text.value) : ''))

// Excel 多工作表：xlsSheets 每项含列宽、行高与单元格样式，由 exceljs/SheetJS 转换而来
const sheetNames = ref([])
const xlsSheets = ref([])
const activeSheet = ref(0)
const curSheet = computed(() => xlsSheets.value[activeSheet.value] || null)

// CHM：目录树 + 当前显示的页面
const chmTree = ref([])
const chmUrl = ref('')
// 当前页面的相对路径：引用定位时用来判断是否已切到命中页
const chmPath = ref('')

/** 简单 CSV 解析（支持引号包裹与 "" 转义） */
function parseCsv(raw, delimiter) {
  const result = []
  let row = []
  let cell = ''
  let quoted = false
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i]
    if (quoted) {
      if (ch === '"') {
        if (raw[i + 1] === '"') {
          cell += '"'
          i++
        } else {
          quoted = false
        }
      } else {
        cell += ch
      }
    } else if (ch === '"') {
      quoted = true
    } else if (ch === delimiter) {
      row.push(cell)
      cell = ''
    } else if (ch === '\n') {
      row.push(cell)
      result.push(row)
      row = []
      cell = ''
    } else if (ch !== '\r') {
      cell += ch
    }
  }
  if (cell || row.length) {
    row.push(cell)
    result.push(row)
  }
  return result.filter((r) => r.some((c) => c.trim() !== ''))
}

/** Excel 抽取文本通常以制表符分列、换行分行，转成二维表展示 */
function parseTsv(raw) {
  const lines = raw.split(/\r?\n/).filter((l) => l.trim() !== '')
  if (!lines.length || !lines.some((l) => l.includes('\t'))) return []
  return lines.map((l) => l.split('\t'))
}

/** 取原始字节（预览客户端渲染需要 ArrayBuffer） */
async function fetchArrayBuffer(storageRef) {
  const res = await fetch(rawUrl(storageRef))
  if (!res.ok) {
    throw new Error(t('api.readFileFailed', { status: res.status }))
  }
  return res.arrayBuffer()
}

async function renderDocx(storageRef) {
  const buffer = await fetchArrayBuffer(storageRef)
  await nextTick()
  if (!docxHost.value) {
    throw new Error(t('preview.containerNotReady'))
  }
  docxHost.value.innerHTML = ''
  await renderAsync(buffer, docxHost.value, null, {
    className: 'docx',
    inWrapper: true,
    breakPages: true,
    // 保留 Word 保存的软分页位置（lastRenderedPageBreak）：没有硬分页符的文档也能按页显示
    ignoreLastRenderedPageBreak: false,
    useBase64URL: true,
  })
}

/** PPT：pptx-preview 按容器宽度铺开，4:3 / 16:9 由幻灯片自身尺寸决定 */
async function renderPptx(storageRef) {
  const buffer = await fetchArrayBuffer(storageRef)
  await nextTick()
  if (!pptxHost.value) {
    throw new Error(t('preview.containerNotReady'))
  }
  // 按需加载：pptx-preview 依赖 echarts，体积较大，只有预览 PPT 时才拉取
  const { init } = await import('pptx-preview')
  pptxHost.value.innerHTML = ''
  const width = Math.max(pptxHost.value.clientWidth || 800, 480)
  pptxViewer.value = init(pptxHost.value, { width, height: Math.round(width * 0.75), mode: 'list' })
  await pptxViewer.value.preview(buffer)
}

/** Excel 预览的单元格/行列上限（带样式的 DOM 节点较重，需比纯文本表格更保守） */
const XLSX_MAX_ROWS = 500
const XLSX_MAX_COLS = 40

/** ARGB 色值转 CSS 颜色（主题色/索引色无法还原时返回空串） */
function argbColor(c) {
  if (!c || !c.argb) return ''
  const s = String(c.argb)
  if (s.length === 8 && s.startsWith('FF')) return '#' + s.slice(2)
  if (s.length === 6) return '#' + s
  return ''
}

/** 深色填充需要自动反白文字，否则黑字看不清 */
function isDarkArgb(c) {
  if (!c || !c.argb) return false
  const s = String(c.argb)
  const hex = s.length === 8 ? s.slice(2) : s
  if (hex.length !== 6) return false
  const r = parseInt(hex.slice(0, 2), 16)
  const g = parseInt(hex.slice(2, 4), 16)
  const b = parseInt(hex.slice(4, 6), 16)
  return (0.299 * r + 0.587 * g + 0.114 * b) < 140
}

/** exceljs 边框样式 → CSS 边框 */
const BORDER_STYLE = {
  hair: '1px dotted', thin: '1px solid', medium: '2px solid', thick: '3px solid',
  dotted: '1px dotted', dashed: '1px dashed', double: '3px double',
  mediumDashed: '2px dashed', dashDot: '1px dashed', mediumDashDot: '2px dashed',
  dashDotDot: '1px dotted', mediumDashDotDot: '2px dotted', slantDashDot: '1px dashed',
}

/** 把 exceljs 单元格的字体/填充/对齐/边框转成行内样式 */
function cellStyleOf(cell) {
  const st = {}
  const f = cell.font
  if (f) {
    if (f.name) st.fontFamily = `"${f.name}", "Microsoft YaHei", sans-serif`
    if (f.size) st.fontSize = (f.size * 1.333).toFixed(1) + 'px'
    if (f.bold) st.fontWeight = '700'
    if (f.italic) st.fontStyle = 'italic'
    if (f.underline) st.textDecoration = 'underline'
    const fc = argbColor(f.color)
    if (fc) st.color = fc
  }
  const fill = cell.fill
  if (fill && fill.type === 'pattern' && fill.pattern === 'solid') {
    const bg = argbColor(fill.fgColor)
    if (bg) {
      st.background = bg
      if (!st.color && isDarkArgb(fill.fgColor)) st.color = '#fff'
    }
  }
  const al = cell.alignment
  if (al) {
    if (['left', 'center', 'right', 'justify'].includes(al.horizontal)) st.textAlign = al.horizontal
    if (['top', 'middle', 'bottom'].includes(al.vertical)) st.verticalAlign = al.vertical
    if (al.wrapText) st.whiteSpace = 'pre-wrap'
  }
  const b = cell.border
  if (b) {
    for (const [key, side] of [['Top', 'top'], ['Right', 'right'], ['Bottom', 'bottom'], ['Left', 'left']]) {
      const s = b[side]
      if (s && s.style) {
        st['border' + key] = `${BORDER_STYLE[s.style] || '1px solid'} ${argbColor(s.color) || '#c8c8c8'}`
      }
    }
  }
  return Object.keys(st).length ? st : null
}

/** 列字母（A、AB…）转 1 起始列号 */
function colToNum(letters) {
  let n = 0
  for (const ch of letters.toUpperCase()) {
    n = n * 26 + (ch.charCodeAt(0) - 64)
  }
  return n
}

/** exceljs 工作表 → 预览模型 { name, cols(像素宽), rows[{ height, cells[{ text, rowspan, colspan, style }] }] } */
function buildSheetModel(ws) {
  const rowCount = Math.min(ws.rowCount || 0, XLSX_MAX_ROWS)
  const colCount = Math.min(ws.columnCount || 0, XLSX_MAX_COLS)
  const cols = []
  for (let c = 1; c <= colCount; c++) {
    const col = ws.getColumn(c)
    const width = col && typeof col.width === 'number' ? col.width : 8.43
    // Excel 列宽以字符为单位，约 7px/字符，再留一点内边距
    cols.push(Math.max(24, Math.round(width * 7 + 6)))
  }
  // 合并单元格：主单元格记录跨行列数，被覆盖的单元格跳过
  const covered = new Set()
  const spans = new Map()
  for (const m of (ws.model && ws.model.merges) || []) {
    const mm = /^([A-Za-z]+)(\d+):([A-Za-z]+)(\d+)$/.exec(m)
    if (!mm) continue
    const c1 = colToNum(mm[1])
    const r1 = Number(mm[2])
    const c2 = colToNum(mm[3])
    const r2 = Number(mm[4])
    if (r1 > XLSX_MAX_ROWS || c1 > XLSX_MAX_COLS) continue
    const rr2 = Math.min(r2, XLSX_MAX_ROWS)
    const cc2 = Math.min(c2, XLSX_MAX_COLS)
    spans.set(`${r1}:${c1}`, { rowspan: rr2 - r1 + 1, colspan: cc2 - c1 + 1 })
    for (let r = r1; r <= rr2; r++) {
      for (let c = c1; c <= cc2; c++) {
        if (r !== r1 || c !== c1) covered.add(`${r}:${c}`)
      }
    }
  }
  const rows = []
  for (let r = 1; r <= rowCount; r++) {
    const row = ws.getRow(r)
    const cells = []
    for (let c = 1; c <= colCount; c++) {
      if (covered.has(`${r}:${c}`)) continue
      const cell = row ? row.getCell(c) : null
      const span = spans.get(`${r}:${c}`)
      cells.push({
        text: cell && cell.text != null ? String(cell.text) : '',
        rowspan: span ? span.rowspan : 1,
        colspan: span ? span.colspan : 1,
        style: cell ? cellStyleOf(cell) : null,
      })
    }
    rows.push({
      height: row && row.height ? Math.round(row.height * 1.333) : 0,
      cells,
    })
  }
  return { name: ws.name, cols, rows }
}

/** .xls（老 BIFF 格式）：SheetJS 只能取纯文本，按简化网格渲染 */
function buildPlainSheetModel(name, grid) {
  const width = grid.reduce((m, row) => Math.max(m, row.length), 0)
  const colCount = Math.min(width, XLSX_MAX_COLS)
  const cols = Array.from({ length: colCount }, () => 90)
  const rows = grid.slice(0, XLSX_MAX_ROWS).map((row) => ({
    height: 0,
    cells: Array.from({ length: colCount }, (_, c) => ({
      text: row[c] == null ? '' : String(row[c]),
      rowspan: 1,
      colspan: 1,
      style: null,
    })),
  }))
  return { name, cols, rows }
}

async function loadXlsx(storageRef) {
  const e = ext.value
  // .xls（BIFF/OLE2）exceljs 不支持，改由后端 POI 解析样式后返回同样的渲染模型
  if (e === 'xls') {
    try {
      const data = await fetchXlsJson(storageRef)
      xlsSheets.value = (data.sheets || []).filter((s) => s.rows && s.rows.length)
      if (!xlsSheets.value.length) throw new Error('未解析到工作表')
      sheetNames.value = xlsSheets.value.map((s) => s.name)
      switchSheet(0)
      if (data.truncated) hint.value = { key: 'preview.tableTruncated', params: { rows: XLSX_MAX_ROWS, cols: XLSX_MAX_COLS } }
      return
    } catch (err) {
      console.warn('xls 样式解析失败，退回纯文本表格', err)
    }
  }
  const buffer = await fetchArrayBuffer(storageRef)
  if (e !== 'xls') {
    try {
      // 按需加载：exceljs 体积较大，只有预览 Excel 时才拉取
      const mod = await import('exceljs')
      const ExcelJS = mod.default || mod
      const workbook = new ExcelJS.Workbook()
      await workbook.xlsx.load(buffer)
      xlsSheets.value = workbook.worksheets.map(buildSheetModel).filter((s) => s.rows.length)
      if (!xlsSheets.value.length) throw new Error('未解析到工作表')
      sheetNames.value = xlsSheets.value.map((s) => s.name)
      switchSheet(0)
      return
    } catch (err) {
      console.warn('exceljs 解析失败，退回纯文本表格', err)
    }
  }
  // .xls 或 exceljs 失败：退回 SheetJS 纯文本表格
  const workbook = XLSX.read(buffer, { type: 'array' })
  xlsSheets.value = workbook.SheetNames.map((name) =>
    buildPlainSheetModel(name, XLSX.utils.sheet_to_json(workbook.Sheets[name], {
      header: 1, raw: false, defval: '', blankrows: false,
    })),
  ).filter((s) => s.rows.length)
  if (!xlsSheets.value.length) throw new Error('未解析到工作表')
  sheetNames.value = xlsSheets.value.map((s) => s.name)
  switchSheet(0)
}

/** 切换工作表（行数/列数已在构建时截断） */
function switchSheet(index) {
  activeSheet.value = index
  const sheet = xlsSheets.value[index]
  hint.value = sheet && sheet.rows.length >= XLSX_MAX_ROWS
    ? { key: 'preview.tableTruncatedRows', params: { rows: XLSX_MAX_ROWS } }
    : null
}

/** 目录树中第一个可跳转的页面路径（优先用后端给出的 entry） */
function firstChmPath(items) {
  for (const item of items || []) {
    if (item.path) return item.path
    const nested = firstChmPath(item.children)
    if (nested) return nested
  }
  return ''
}

async function loadChm(storageRef) {
  const data = await fetchChmToc(storageRef)
  chmTree.value = data.items || []
  const entry = data.entry || firstChmPath(chmTree.value)
  if (entry) {
    chmPath.value = entry
    chmUrl.value = chmPageUrl(storageRef, entry)
  } else {
    hint.value = data.error
      ? { key: 'preview.chmParseFailed', params: { msg: data.error } }
      : { key: 'preview.chmNoPage' }
  }
}

function openChmPage(node) {
  if (!node || !node.path) return // 分组节点只做展开/收起
  chmPath.value = node.path
  chmUrl.value = chmPageUrl(props.storageRef, node.path)
}

function reset() {
  error.value = null
  text.value = ''
  rows.value = []
  hint.value = null
  sheetNames.value = []
  xlsSheets.value = []
  activeSheet.value = 0
  chmTree.value = []
  chmUrl.value = ''
  chmPath.value = ''
  if (docxHost.value) {
    docxHost.value.innerHTML = ''
  }
  if (pptxViewer.value) {
    try { pptxViewer.value.destroy() } catch (e) { /* 忽略销毁异常 */ }
    pptxViewer.value = null
  }
  if (pptxHost.value) {
    pptxHost.value.innerHTML = ''
  }
}

async function load() {
  if (!props.storageRef) return
  reset()
  loading.value = true
  const k = kind.value
  try {
    if (k === 'pdf' || k === 'image' || k === 'audio' || k === 'video' || k === 'html') {
      return // 直接由浏览器渲染，无需取内容
    }
    if (k === 'docx') {
      await renderDocx(props.storageRef)
      return
    }
    if (k === 'pptx') {
      await renderPptx(props.storageRef)
      return
    }
    if (k === 'xlsx') {
      await loadXlsx(props.storageRef)
      return
    }
    if (k === 'chm') {
      await loadChm(props.storageRef)
      return
    }
    if (k === 'sheet') {
      const raw = await fetchRawText(props.storageRef)
      const e = ext.value
      const table = e === 'tsv' ? parseCsv(raw, '\t') : parseCsv(raw, ',')
      if (table.length) {
        rows.value = table.slice(0, MAX_ROWS).map((r) => r.slice(0, MAX_COLS))
        if (table.length > MAX_ROWS) hint.value = { key: 'preview.tableTruncatedRows', params: { rows: MAX_ROWS } }
        return
      }
      text.value = raw
      hint.value = { key: 'preview.plainGridHint' }
      return
    }
    if (k === 'markdown' || k === 'text') {
      text.value = await fetchRawText(props.storageRef)
      if (!text.value.trim()) {
        text.value = t('preview.emptyFile')
      }
      return
    }
    // 旧版 Office（doc/ppt 等）与未知类型：退化为服务端抽取的正文文本
    const data = await fetchPreview(props.storageRef)
    text.value = data.content || t('preview.noContent')
    if (!data.ok) {
      hint.value = { key: 'preview.unsupported' }
    } else if (k === 'office') {
      hint.value = { key: 'preview.officeFallback' }
      const table = parseTsv(text.value)
      if (table.length) {
        rows.value = table.slice(0, MAX_ROWS)
        text.value = ''
      }
    } else {
      hint.value = { key: 'preview.genericFallback' }
    }
  } catch (e) {
    // Word/Excel 客户端渲染失败时退回服务端抽取文本，保证预览不空
    if (k === 'docx' || k === 'xlsx' || k === 'pptx') {
      try {
        const data = await fetchPreview(props.storageRef)
        text.value = data.content || t('preview.noContent')
        hint.value = { key: 'preview.renderFallback' }
        error.value = null
      } catch (inner) {
        error.value = { raw: inner.message || t('preview.failed') }
      }
    } else {
      error.value = { raw: e.message || t('preview.failed') }
    }
  } finally {
    loading.value = false
    scheduleLocate()
  }
}

// ===== 引用定位：来源点击后滚动到命中片段并高亮 =====
const hits = []
let locateTimer = null
// 定位请求序号：切页会再触发一次定位，异步返回的旧结果不能覆盖新结果
let locateSeq = 0
// 无法定位（PDF/图片等）或没命中时，在预览顶部展示的引用片段；
// reasonKey/reasonParams 存词条而非成品文案，切换语言后说明文字随之更新
const locateNote = ref(null)
const locateReason = computed(
  () => (locateNote.value ? t(locateNote.value.reasonKey, locateNote.value.reasonParams) : ''),
)

/** 清除上次高亮，把 mark 还原成普通文本 */
function clearHit() {
  for (const mark of hits) {
    const parent = mark.parentNode
    if (!parent) continue
    // mark 可能位于 HTML 预览的 iframe 文档里，文本节点要用所属文档创建
    parent.replaceChild(mark.ownerDocument.createTextNode(mark.textContent), mark)
    parent.normalize()
  }
  hits.length = 0
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

/** 片段里最有辨识度的词：优先长英文标识，其次最长中文串，用于宽松定位 */
function longestKeyword(text) {
  const tokens = text.replace(/[`*_#>|~[\](){}]/g, ' ').split(/\s+/).filter(Boolean)
    .map((t) => t.replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu, ''))
  const latin = tokens.filter((t) => /^[A-Za-z][A-Za-z0-9_.-]{5,}$/.test(t))
    .sort((a, b) => b.length - a.length)[0]
  if (latin) return latin
  return (text.match(/[\u4e00-\u9fa5]{3,}/g) || []).sort((a, b) => b.length - a.length)[0] || ''
}

/**
 * 从精确到宽松的候选正则：完整前缀 → 去掉 Markdown 标记的短前缀 → 关键词。
 * 片段来自向量库抽取文本，和渲染后的 Markdown/Word 版式有差异（标记、表格、换行），
 * 逐级放宽才能稳定命中。
 */
function locatePatterns(text) {
  const joined = text.replace(/[`*_#>|~[\](){}]/g, ' ').replace(/\s+/g, ' ').trim()
  const patterns = []
  for (const len of [40, 24, 14, 8]) {
    const head = joined.slice(0, len).trim()
    if (head.length < 6) continue
    const tokens = head.split(' ').filter(Boolean).map(escapeRegExp)
    if (tokens.length) patterns.push(new RegExp(tokens.join('\\s*'), 'i'))
  }
  const keyword = longestKeyword(text)
  if (keyword) patterns.push(new RegExp(escapeRegExp(keyword), 'i'))
  return patterns
}

/** 按候选正则逐个扫文本节点，命中就包一层 mark 返回 */
function markFirstMatch(container, patterns) {
  // 容器可能属于父页面，也可能在 HTML 预览的 iframe 文档里，DOM 构造都要用所属文档
  const doc = container.ownerDocument || document
  const walker = doc.createTreeWalker(container, NodeFilter.SHOW_TEXT)
  const nodes = []
  let node = walker.nextNode()
  while (node) {
    if (node.nodeValue && node.nodeValue.trim()) nodes.push(node)
    node = walker.nextNode()
  }
  for (const pattern of patterns) {
    for (const textNode of nodes) {
      const match = pattern.exec(textNode.nodeValue)
      if (!match) continue
      const mark = doc.createElement('mark')
      mark.className = 'pv-hit'
      // iframe 里的文档拿不到父页面样式，高亮用行内样式兜底
      if (doc !== document) {
        mark.style.cssText = 'background:#ffe58f;color:inherit;border-radius:2px;'
          + 'box-shadow:0 0 0 2px rgba(255,214,102,.45);'
      }
      const range = doc.createRange()
      range.setStart(textNode, match.index)
      range.setEnd(textNode, match.index + match[0].length)
      range.surroundContents(mark)
      return mark
    }
  }
  return null
}

/** 去掉 YAML frontmatter 与 Markdown 标记，便于阅读 */
function readableSnippet(text) {
  return text
    .replace(/^---[\s\S]*?\n---\s*/, '')
    .replace(/[`*_#>|]/g, '')
    .replace(/\s+/g, ' ')
    .trim()
}

/** 同源 iframe（HTML / CHM）的文档 body；跨源或尚未加载完成时返回 null */
function frameBody(root, selector) {
  const frame = root.querySelector(selector)
  if (!frame) return null
  try {
    const doc = frame.contentDocument
    return doc && doc.body ? doc.body : null
  } catch (e) {
    return null
  }
}

/**
 * CHM 是一本多页手册：先看当前页有没有命中的片段，没有就让后端找出片段所在的页面再切过去。
 * 切换页面后 iframe 的 load 事件会再次触发定位，那时再做高亮/滚动。
 */
async function locateInChm(root, snippet, patterns, seq) {
  const body = frameBody(root, 'iframe.pv-chm-frame')
  if (body) {
    const mark = markFirstMatch(body, patterns)
    if (mark) {
      hits.push(mark)
      locateNote.value = null
      requestAnimationFrame(() => mark.scrollIntoView({ block: 'center', behavior: 'smooth' }))
      return
    }
  }
  if (!chmUrl.value) {
    if (seq !== locateSeq) return
    locateNote.value = {
      text: readableSnippet(snippet),
      reasonKey: 'preview.reasonChmNoPage',
    }
    return
  }
  let target = ''
  try {
    const r = await fetchChmLocate(props.storageRef, snippet)
    target = (r && r.path) || ''
  } catch (e) {
    target = ''
  }
  // 等待期间可能已经切页并在新页面命中了，旧结果直接丢弃
  if (seq !== locateSeq) return
  if (target && target !== chmPath.value) {
    chmPath.value = target
    chmUrl.value = chmPageUrl(props.storageRef, target)
    return
  }
  locateNote.value = {
    text: readableSnippet(snippet),
    reasonKey: target ? 'preview.reasonChmLoose' : 'preview.reasonChmMiss',
  }
}

/** 在预览容器里找命中片段：优先精确包一层 mark，找不到就滚动到最近的块级元素 */
async function locateFragment() {
  const seq = ++locateSeq
  clearHit()
  locateNote.value = null
  const root = pvRoot.value
  const snippet = (props.locate || '').trim()
  const patterns = locatePatterns(snippet)
  if (!root || !patterns.length) return
  if (kind.value === 'chm') {
    await locateInChm(root, snippet, patterns, seq)
    return
  }
  // 文本/Word/Excel 直接可查；HTML 走 iframe（已放开同源），进入其文档 body 查找
  const container = root.querySelector('.pv-text, .pv-md, .pv-docx, .pv-sheet')
    || frameBody(root, 'iframe.pv-html-frame')
  if (!container) {
    locateNote.value = {
      text: readableSnippet(snippet),
      reasonKey: props.page > 0 ? 'preview.reasonPage' : 'preview.reasonUnsupported',
      reasonParams: { page: props.page },
    }
    return
  }
  const mark = markFirstMatch(container, patterns)
  if (mark) {
    hits.push(mark)
    requestAnimationFrame(() => mark.scrollIntoView({ block: 'center', behavior: 'smooth' }))
    return
  }
  // 片段被拆在多个节点（Word 分段、表格单元格）时整段匹配不到，退化为滚动最近的块
  const block = Array.from(container.querySelectorAll('p, li, tr, pre, div, h1, h2, h3'))
    .find((el) => patterns.some((p) => p.test((el.textContent || '').replace(/\s+/g, ' '))))
  if (block) {
    block.scrollIntoView({ block: 'center', behavior: 'smooth' })
    locateNote.value = {
      text: readableSnippet(snippet),
      reasonKey: 'preview.reasonBlock',
    }
    return
  }
  locateNote.value = {
    text: readableSnippet(snippet),
    reasonKey: 'preview.reasonMiss',
  }
}

/** 内容渲染完成后再定位（docx 等异步渲染，需要等一帧） */
function scheduleLocate() {
  clearTimeout(locateTimer)
  nextTick(() => {
    locateTimer = setTimeout(locateFragment, 80)
  })
}

onMounted(load)
watch(() => [props.storageRef, props.fileName], load)
watch(() => props.locate, scheduleLocate)
onBeforeUnmount(() => {
  clearTimeout(locateTimer)
  clearHit()
  if (docxHost.value) {
    docxHost.value.innerHTML = ''
  }
  if (pptxViewer.value) {
    try { pptxViewer.value.destroy() } catch (e) { /* 忽略销毁异常 */ }
    pptxViewer.value = null
  }
})
</script>

<style scoped>
/* 容器撑满右侧抽屉：各内容区用 flex:1 占满剩余高度，滚动只发生在内容区内部 */
.doc-preview {
  width: 100%;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.pv-frame {
  width: 100%;
  flex: 1 1 auto;
  min-height: 0;
  border: 0;
  background: #fff;
}

.pv-center {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 12px 0;
}

/* CHM：左侧目录树 + 右侧页面 */
.pv-chm {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  border: 1px solid #ebeef5;
  border-radius: 4px;
  overflow: hidden;
}

.pv-chm-nav {
  flex: none;
  width: 260px;
  overflow: auto;
  padding: 6px;
  border-right: 1px solid #ebeef5;
  font-size: 13px;
}

.pv-chm-frame {
  flex: 1;
  border: 0;
  background: #fff;
}

.pv-chm-empty {
  margin: auto;
}

.pv-image {
  max-width: 100%;
  max-height: 100%;
  object-fit: contain;
  border-radius: 4px;
}

.pv-audio {
  width: 100%;
  max-width: 640px;
}

.pv-video {
  width: 100%;
  max-height: 100%;
  background: #000;
  border-radius: 4px;
}

/* Word 预览容器：docx-preview 生成的页面由它自己排版，这里只负责滚动与底色 */
.pv-docx-wrap {
  flex: 1 1 auto;
  min-height: 0;
  overflow: auto;
  background: #f5f6f7;
  padding: 12px;
  border-radius: 4px;
}

.pv-docx :deep(.docx-wrapper) {
  background: transparent;
  padding: 0;
}

.pv-docx :deep(.docx-wrapper > section.docx) {
  margin: 0 auto 12px;
  box-shadow: 0 1px 6px rgba(0, 0, 0, 0.12);
}

.pv-scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow: auto;
}

/* PPT 预览：库自己按 width 排版每页幻灯片，这里只负责滚动与居中 */
.pv-pptx-wrap {
  background: #f5f6f7;
  padding: 12px;
  border-radius: 4px;
}

.pv-pptx {
  margin: 0 auto;
}

.pv-tabs {
  position: sticky;
  top: 0;
  z-index: 1;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 8px;
  padding: 4px 0;
  background: #fff;
}

.pv-tab {
  padding: 3px 10px;
  border: 1px solid #dcdfe6;
  border-radius: 4px;
  background: #fff;
  color: #606266;
  font-size: 12px;
  cursor: pointer;
}

.pv-tab.active {
  border-color: #409eff;
  background: #ecf5ff;
  color: #409eff;
}

.pv-hint {
  margin-bottom: 8px;
  padding: 6px 10px;
  border-radius: 4px;
  background: #fdf6ec;
  color: #b88230;
  font-size: 12px;
}

.pv-error {
  padding: 10px;
  color: #f56c6c;
  word-break: break-all;
  font-size: 13px;
}

/* 引用片段提示块：与正文高亮同色系，说明本次引用来自哪段原文 */
.pv-locate {
  margin: 0 0 10px;
  padding: 10px 12px;
  border: 1px solid #ffe58f;
  border-radius: 6px;
  background: #fffbe6;
  color: #614700;
  font-size: 13px;
  line-height: 1.6;
}

.pv-locate-title {
  margin-bottom: 4px;
  font-weight: 600;
}

.pv-locate-tip {
  margin-left: 4px;
  color: #8a6d3b;
  font-weight: 400;
}

.pv-locate-text {
  white-space: pre-wrap;
  word-break: break-word;
}

.pv-text {
  flex: 1 1 auto;
  min-height: 0;
  overflow: auto;
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 13px;
  line-height: 1.7;
  color: #303133;
}

/* 引用定位高亮（节点由脚本动态插入，需 :deep 穿透 scoped 样式） */
:deep(.pv-hit) {
  background: #ffe58f;
  color: inherit;
  padding: 0 1px;
  border-radius: 2px;
  box-shadow: 0 0 0 2px rgba(255, 214, 102, 0.4);
}

.pv-table {
  border-collapse: collapse;
  font-size: 12.5px;
}

.pv-table td {
  border: 1px solid #dcdfe6;
  padding: 4px 8px;
  vertical-align: top;
  white-space: pre-wrap;
}

.pv-table tr:first-child td {
  background: #f5f7fa;
  font-weight: 600;
}

/* Excel：按列宽固定布局，单元格样式（字体/填充/边框/对齐）由行内样式还原 */
.pv-sheet {
  border-collapse: collapse;
  table-layout: fixed;
  background: #fff;
  font-size: 12px;
  color: #303133;
}

.pv-sheet td {
  padding: 2px 5px;
  border: 1px solid #e4e7ed;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* Markdown 预览（v-html 注入的节点需要 :deep() 才能命中 scoped 样式） */
.pv-md :deep(p) {
  margin: 0 0 8px;
}

.pv-md :deep(pre) {
  padding: 10px 12px;
  background: #f6f8fa;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  overflow-x: auto;
}

.pv-md :deep(code) {
  padding: 1px 4px;
  border-radius: 3px;
  background: #e9e9eb;
  font-family: Consolas, Monaco, monospace;
  font-size: 0.92em;
}

.pv-md :deep(ul),
.pv-md :deep(ol) {
  padding-left: 22px;
  margin: 4px 0 8px;
}

.pv-md :deep(table) {
  border-collapse: collapse;
}

.pv-md :deep(th),
.pv-md :deep(td) {
  border: 1px solid #dcdfe6;
  padding: 4px 8px;
}
</style>

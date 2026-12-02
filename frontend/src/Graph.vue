<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Back } from '@element-plus/icons-vue'
import { isLoggedIn } from './auth'
import LangSwitch from './components/LangSwitch.vue'
import {
  fetchKbs,
  fetchGraphStatus,
  searchGraph,
  rebuildGraph,
  clearGraph,
} from './api'
import {
  layoutGraph,
  visibleLabels,
  edgeLabelVisible,
  edgeWidth,
  labelText,
} from './graphLayout'

const emit = defineEmits(['back'])

const { t, te } = useI18n()

/**
 * compact 模式下只保留「关键词 + 画布 + 详情」，供回答来源抽屉内嵌使用：
 * 隐藏标题、知识库选择、状态统计与重建/清空等管理操作。
 */
const props = defineProps({
  initialKeyword: { type: String, default: '' },
  kbFilter: { type: Number, default: null },
  compact: { type: Boolean, default: false },
})

// 画布逻辑坐标：固定视口 + preserveAspectRatio，随容器缩放
const W = 1000
const H = 620

const kbs = ref([])
const kbId = ref(null)
const keyword = ref('')
const loading = ref(false)
const statusLoading = ref(false)
const rebuilding = ref(false)
const status = ref({ enabled: false, entities: 0, relations: 0, documents: 0 })
const graph = reactive({ nodes: [], edges: [] })
const selected = ref(null)
const hovered = ref(null)
const svgRef = ref(null)
const canvasBox = ref(null)
/**
 * 画布逻辑坐标按容器实际像素尺寸设置，1:1 映射：
 * 固定 1000×620 的 viewBox 缩放到较矮的容器时会整体变小并留白，节点显得很小。
 */
const canvas = reactive({ w: W, h: H })

/**
 * 实体类型 → 配色。key 同时收录中英文类型名：历史数据是中文类型，
 * 英文环境下若抽取按英文类型名落库也能命中同一套配色。
 */
const TYPE_COLORS = {
  设备: '#409eff', Device: '#409eff',
  部件: '#66b1ff', Component: '#66b1ff',
  参数: '#e6a23c', Parameter: '#e6a23c',
  故障: '#f56c6c', Fault: '#f56c6c',
  原因: '#f78989', Cause: '#f78989',
  解决方案: '#67c23a', Solution: '#67c23a',
  组织: '#909399', Organization: '#909399',
  人物: '#b88230', Person: '#b88230',
  软件: '#7a5af8', Software: '#7a5af8',
  文档: '#3fb1a8', Document: '#3fb1a8',
  概念: '#8d99ae', Concept: '#8d99ae',
}

/** 已知实体类型 → 词条键；类型名来自图谱数据，取不到词条时原样展示 */
const TYPE_KEYS = {
  设备: 'device', Device: 'device',
  部件: 'component', Component: 'component',
  参数: 'parameter', Parameter: 'parameter',
  故障: 'fault', Fault: 'fault',
  原因: 'cause', Cause: 'cause',
  解决方案: 'solution', Solution: 'solution',
  组织: 'organization', Organization: 'organization',
  人物: 'person', Person: 'person',
  软件: 'software', Software: 'software',
  文档: 'document', Document: 'document',
  概念: 'concept', Concept: 'concept',
}

function color(type) {
  return TYPE_COLORS[type] || TYPE_COLORS['概念']
}

/** 实体类型的展示名：已知类型按当前语言翻译，未知类型保持数据原样 */
function typeLabel(type) {
  const key = TYPE_KEYS[type]
  return key && te(`graph.type.${key}`) ? t(`graph.type.${key}`) : type
}

function nodeOf(name) {
  return graph.nodes.find((n) => n.name === name)
}

function xOf(name) {
  const n = nodeOf(name)
  return n ? n.x : canvas.w / 2
}

function yOf(name) {
  const n = nodeOf(name)
  return n ? n.y : canvas.h / 2
}

const selectedEdges = computed(() => {
  const name = selected.value && selected.value.name
  if (!name) return []
  return graph.edges
    .filter((e) => e.source === name || e.target === name)
    .sort((a, b) => (b.weight || 1) - (a.weight || 1))
})

const selectedName = computed(() => (selected.value ? selected.value.name : null))

/** 标签避让：选中/悬停必显，其余按度数与引用量优先级贪心放置 */
const visibleLabelNames = computed(() => visibleLabels(graph.nodes, {
  selected: selectedName.value,
  hovered: hovered.value,
  width: canvas.w,
  height: canvas.h,
}))

async function loadKbs() {
  try {
    kbs.value = await fetchKbs()
  } catch (e) {
    ElMessage.error(t('toast.loadKbFailed', { msg: e.message }))
  }
}

async function loadStatus() {
  statusLoading.value = true
  try {
    status.value = await fetchGraphStatus()
  } catch (e) {
    ElMessage.error(t('toast.graphStatusFailed', { msg: e.message }))
  } finally {
    statusLoading.value = false
  }
}

async function doSearch() {
  const kw = keyword.value.trim()
  if (!kw) {
    ElMessage.warning(t('toast.graphKeywordRequired'))
    return
  }
  loading.value = true
  try {
    // 只取少量种子实体（20 个种子会带出几百个邻接节点，画布挤成一团看不清）
    const r = await searchGraph(kw, kbId.value, 8)
    graph.nodes = (r.nodes || []).map((n) => ({ ...n, mentions: n.mentions || 0 }))
    graph.edges = (r.edges || []).map((e) => ({ ...e, weight: e.weight || 1 }))
    selected.value = null
    hovered.value = null
    layoutGraph(graph.nodes, graph.edges, canvas.w, canvas.h)
    if (!graph.nodes.length) {
      ElMessage.info(t('toast.graphNoMatch'))
    }
  } catch (e) {
    ElMessage.error(t('toast.graphSearchFailed', { msg: e.message }))
  } finally {
    loading.value = false
  }
}

/** 双击节点：以该节点名称重新查询并重建子图，再把同名节点选中。 */
async function onNodeDblClick(node) {
  keyword.value = node.name
  await doSearch()
  const same = nodeOf(node.name)
  selected.value = same || null
}

/** 单击：选中在按下时已完成，这里只做双击判定（同一节点 500ms 内再次按下视为双击）。 */
function onNodePressEnd(node) {
  const now = Date.now()
  if (lastClickNode === node.name && now - lastClickTime < 500) {
    lastClickNode = ''
    lastClickTime = 0
    onNodeDblClick(node)
    return
  }
  lastClickNode = node.name
  lastClickTime = now
}

async function doRebuild() {
  try {
    await ElMessageBox.confirm(
      t('graph.rebuildConfirm'),
      t('graph.rebuildTitle'),
      { type: 'warning', confirmButtonText: t('graph.startRebuild'), cancelButtonText: t('common.cancel') }
    )
  } catch {
    return
  }
  rebuilding.value = true
  try {
    const r = await rebuildGraph(kbId.value, 10)
    if (r.status === 'started') {
      ElMessage.success(t('toast.graphRebuildStarted', { files: r.files }))
    } else {
      ElMessage.warning(t('toast.graphDisabled'))
    }
  } catch (e) {
    ElMessage.error(t('toast.graphRebuildFailed', { msg: e.message }))
  } finally {
    rebuilding.value = false
  }
}

async function doClear() {
  if (kbId.value == null) return
  try {
    await ElMessageBox.confirm(t('graph.clearConfirm'),
      t('graph.clearTitle'), { type: 'warning', confirmButtonText: t('graph.clear'), cancelButtonText: t('common.cancel') })
  } catch {
    return
  }
  try {
    const r = await clearGraph(kbId.value)
    ElMessage.success(t('toast.graphCleared', { documents: r.documents ?? 0, entities: r.entities ?? 0 }))
    graph.nodes = []
    graph.edges = []
    selected.value = null
    loadStatus()
  } catch (e) {
    ElMessage.error(t('toast.graphClearFailed', { msg: e.message }))
  }
}

/** 容器尺寸变化时整体重新布局，保证分量排布与标签避让跟得上画布尺寸。 */
function relayout() {
  if (!graph.nodes.length) return
  layoutGraph(graph.nodes, graph.edges, canvas.w, canvas.h)
}

// ---------- 节点拖拽 / 单击 / 双击 ----------
let dragNode = null
// 拖拽与点击共用 pointer 事件：位移超过阈值视为拖拽，不再触发单击/双击
let dragMoved = false
let dragStart = { x: 0, y: 0 }
// 双击判定：pointerdown 上的 preventDefault 会让 click/dblclick 不可靠，
// 这里在 pointerup 上自己做时间窗判断
let lastClickNode = ''
let lastClickTime = 0

function toSvg(ev) {
  const rect = svgRef.value.getBoundingClientRect()
  return {
    x: ((ev.clientX - rect.left) / rect.width) * canvas.w,
    y: ((ev.clientY - rect.top) / rect.height) * canvas.h,
  }
}

function startDrag(ev, node) {
  dragNode = node
  dragMoved = false
  dragStart = { x: ev.clientX, y: ev.clientY }
  // 按下即选中：避免"按下后被判成拖拽"导致详情面板不出现
  selected.value = node
  if (svgRef.value && svgRef.value.setPointerCapture) {
    svgRef.value.setPointerCapture(ev.pointerId)
  }
}

/**
 * 指针按下统一在 SVG 上处理：节点上单独绑事件在指针捕获/事件重定向下不可靠，
 * 这里用 event.target 反查所属节点（g.node 上有 data-name）。
 */
function onPointerDown(ev) {
  const target = ev.target
  const g = target && target.closest ? target.closest('g.node') : null
  if (!g) {
    return
  }
  ev.preventDefault()
  const node = nodeOf(g.dataset.name)
  if (node) {
    startDrag(ev, node)
  }
}

function onDrag(ev) {
  if (!dragNode || !svgRef.value) return
  if (Math.abs(ev.clientX - dragStart.x) + Math.abs(ev.clientY - dragStart.y) > 10) {
    dragMoved = true
  }
  const p = toSvg(ev)
  dragNode.x = Math.max(40, Math.min(canvas.w - 40, p.x))
  dragNode.y = Math.max(30, Math.min(canvas.h - 30, p.y))
}

/** 指针抬起（指针捕获会把 pointerup 重定向到 svg，所以在这里结算点击）。 */
function endDrag() {
  const node = dragNode
  const moved = dragMoved
  dragNode = null
  if (!node || moved) return
  onNodePressEnd(node)
}

/** 指针离开画布：仅取消拖拽状态，不结算点击。 */
function cancelDrag() {
  dragNode = null
}

let canvasObserver = null

/** 读取画布容器实际像素尺寸；尺寸变化时按新尺寸等比缩放节点坐标，避免固定 viewBox 缩放后图变小、四周留白。 */
function syncCanvasSize() {
  const el = canvasBox.value
  if (!el) return
  const w = Math.max(320, Math.round(el.clientWidth))
  const h = Math.max(240, Math.round(el.clientHeight))
  if (w === canvas.w && h === canvas.h) return
  const changed = Math.abs(w - canvas.w) + Math.abs(h - canvas.h) > 40
  canvas.w = w
  canvas.h = h
  // 展开/收起属性卡片会明显改变画布尺寸：重新做一次整体布局与适配，避免节点重叠或留白
  if (changed && graph.nodes.length) {
    relayout()
  }
}

onMounted(() => {
  syncCanvasSize()
  if (canvasBox.value && typeof ResizeObserver !== 'undefined') {
    canvasObserver = new ResizeObserver(() => syncCanvasSize())
    canvasObserver.observe(canvasBox.value)
  }
  if (props.compact) {
    kbId.value = props.kbFilter ?? null
  } else {
    loadKbs()
    loadStatus()
  }
  if (props.initialKeyword) {
    keyword.value = props.initialKeyword
    doSearch()
  }
})

onBeforeUnmount(() => {
  if (canvasObserver) {
    canvasObserver.disconnect()
    canvasObserver = null
  }
})
</script>

<template>
  <el-container class="page" :class="{ compact }">
    <el-header v-if="!compact" class="header">
      <h1 class="title">{{ t('nav.graphTitle') }}</h1>
      <div class="header-right">
        <el-select v-model="kbId" class="kb-select" :placeholder="t('common.allKbs')" :title="t('graph.kbSelectHint')">
          <el-option :label="t('common.allKbs')" :value="null" />
          <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="k.id" />
        </el-select>
        <el-input
          v-model="keyword"
          class="kw-input"
          :placeholder="t('graph.keywordPlaceholder')"
          clearable
          @keyup.enter="doSearch"
        />
        <el-button type="primary" :loading="loading" @click="doSearch">{{ t('common.search') }}</el-button>
        <el-button :loading="statusLoading" @click="loadStatus">{{ t('graph.refreshStatus') }}</el-button>
        <el-button v-if="isLoggedIn()" type="warning" plain :loading="rebuilding" @click="doRebuild">
          {{ t('graph.rebuild') }}
        </el-button>
        <el-button v-if="isLoggedIn()" type="danger" plain :disabled="kbId == null" @click="doClear">
          {{ t('graph.clear') }}
        </el-button>
        <el-button :icon="Back" @click="emit('back')">{{ t('header.backToQa') }}</el-button>
        <LangSwitch />
      </div>
    </el-header>

    <!-- 内嵌模式：只保留关键词查询，方便在看来源时换实体重新定位子图 -->
    <el-header v-else class="compact-header">
      <el-input
        v-model="keyword"
        size="small"
        :placeholder="t('graph.keywordPlaceholder')"
        clearable
        @keyup.enter="doSearch"
      />
      <el-button type="primary" size="small" :loading="loading" @click="doSearch">{{ t('common.search') }}</el-button>
    </el-header>

    <el-main class="main">
      <template v-if="!compact">
        <el-alert
          v-if="!status.enabled"
          class="tip"
          type="info"
          show-icon
          :closable="false"
          :title="t('graph.disabledTitle')"
          :description="t('graph.disabledDesc')"
        />
        <div v-else class="stats">
          {{ t('graph.entities') }} <b>{{ status.entities }}</b> · {{ t('graph.relations') }} <b>{{ status.relations }}</b> ·
          {{ t('graph.chunks') }} <b>{{ status.documents }}</b>
          <span v-if="status.error" class="err">（{{ status.error }}）</span>
        </div>
      </template>

      <div class="content">
        <div ref="canvasBox" class="canvas-wrap" v-loading="loading">
          <svg
            v-if="graph.nodes.length"
            ref="svgRef"
            class="canvas"
            :viewBox="`0 0 ${canvas.w} ${canvas.h}`"
            preserveAspectRatio="xMidYMid meet"
            @pointerdown="onPointerDown"
            @pointermove="onDrag"
            @pointerup="endDrag"
            @pointerleave="cancelDrag"
          >
            <defs>
              <marker id="g-arrow" viewBox="0 0 10 10" refX="22" refY="5"
                      markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 0 L 10 5 L 0 10 z" fill="#b8c2cc" />
              </marker>
            </defs>

            <g v-for="(e, i) in graph.edges" :key="'edge-' + i">
              <line
                :x1="xOf(e.source)" :y1="yOf(e.source)"
                :x2="xOf(e.target)" :y2="yOf(e.target)"
                class="edge-line"
                :class="{ 'edge-strong': (e.weight || 1) >= 5.5 }"
                :stroke-width="edgeWidth(e.weight)"
                :style="{ strokeOpacity: (e.weight || 1) >= 5.5 ? 0.6 : 0.32 }"
                marker-end="url(#g-arrow)"
              />
              <text
                v-if="edgeLabelVisible(e, selectedName, hovered)"
                :x="(xOf(e.source) + xOf(e.target)) / 2"
                :y="(yOf(e.source) + yOf(e.target)) / 2 - 4"
                class="edge-label"
                text-anchor="middle"
              >{{ e.type }}</text>
            </g>

            <g
              v-for="n in graph.nodes"
              :key="'node-' + n.name"
              class="node"
              :data-name="n.name"
              :class="{ active: selectedName === n.name, hovered: hovered === n.name }"
              :transform="`translate(${n.x}, ${n.y})`"
              @mouseenter="hovered = n.name"
              @mouseleave="hovered = null"
            >
              <circle :r="n.r" :fill="color(n.type)" />
              <text
                v-if="visibleLabelNames.has(n.name)"
                :y="n.r + 15"
                text-anchor="middle"
                class="node-label"
              >{{ labelText(n.name) }}</text>
            </g>
          </svg>
          <el-empty v-else :description="t('graph.empty')" />
        </div>

        <aside v-if="selected" class="detail">
          <!-- 抽屉内嵌时属性面板做成可收起的矮卡片，收起后画布恢复满高 -->
          <button v-if="compact" class="detail-close" :title="t('graph.collapseDetail')" @click="selected = null">×</button>
          <h3>{{ selected.name }}</h3>
          <div class="tag-row">
            <el-tag size="small" :color="color(selected.type)" effect="dark">{{ typeLabel(selected.type) }}</el-tag>
            <span v-if="selected.kbId && selected.kbId !== '0'" class="kb-tag">{{ t('graph.kbTag', { id: selected.kbId }) }}</span>
          </div>
          <div class="node-meta">
            {{ t('graph.nodeMeta', { links: selected.linkCount || 0, mentions: selected.mentions || 0 }) }}
          </div>
          <p class="desc">{{ selected.description || t('graph.noDescription') }}</p>
          <el-divider />
          <div class="rel-title">{{ t('graph.relationsTitle', { count: selectedEdges.length }) }}</div>
          <div v-for="(e, i) in selectedEdges" :key="'rel-' + i" class="rel-item">
            <div class="rel-head">
              {{ e.source }} <span class="rel-type">{{ e.type }}</span> {{ e.target }}
              <span class="rel-weight">{{ t('graph.strength', { weight: (e.weight || 1).toFixed(1) }) }}</span>
            </div>
            <div v-if="e.description" class="rel-desc">{{ e.description }}</div>
          </div>
          <div class="detail-hint" v-if="!compact">{{ t('graph.detailHint') }}</div>
        </aside>
      </div>
    </el-main>
  </el-container>
</template>

<style scoped>
.page {
  height: 100vh;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  background: #f5f7fa;
}
.page.compact {
  /* 抽屉 body 已取消内边距，这里直接撑满；任何溢出都裁掉，避免出现右侧/底部滚动条 */
  height: 100%;
  min-height: 0;
  overflow: hidden;
}
.compact-header {
  display: flex;
  align-items: center;
  gap: 8px;
  height: auto;
  padding: 8px 12px;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
}
.page.compact .main {
  padding: 8px 10px 10px;
  overflow: hidden; /* el-main 默认 overflow:auto，会自带一条滚动条 */
}
/* 抽屉内改为上下布局：画布占满剩余空间，属性面板作为矮卡片横铺在下方 */
.page.compact .content {
  flex-direction: column;
  gap: 8px;
  min-height: 0;
  overflow: hidden;
}
.page.compact .canvas-wrap {
  flex: 1 1 auto;
  min-height: 0;
}
.page.compact .detail {
  width: 100%;
  box-sizing: border-box; /* 100% 宽 + 内边距不能撑出水平滚动条 */
  flex: 0 0 auto;
  /* 属性控件高度至少翻倍（原 148px），够放下描述与多条关系后仍可内部滚动 */
  max-height: 300px;
  min-height: 220px;
  padding: 8px 26px 8px 12px;
}
.page.compact .detail h3 {
  font-size: 14px;
  margin: 0 0 4px;
}
.page.compact .tag-row {
  margin-bottom: 6px;
}
.page.compact .desc {
  font-size: 12px;
  line-height: 1.6;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.page.compact .detail :deep(.el-divider) {
  display: none;
}
.page.compact .rel-title {
  font-size: 12px;
  margin: 6px 0 2px;
}
.page.compact .rel-item {
  font-size: 12px;
  padding: 2px 0;
  border-bottom: none;
}
.detail-close {
  position: absolute;
  top: 4px;
  right: 6px;
  width: 20px;
  height: 20px;
  line-height: 1;
  border: none;
  background: transparent;
  color: #909399;
  font-size: 16px;
  cursor: pointer;
  padding: 0;
}
.detail-close:hover {
  color: #303133;
}
.header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 20px;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
}
.title {
  font-size: 18px;
  font-weight: 600;
  margin: 0;
}
.header-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.kb-select {
  width: 180px;
}
.kw-input {
  width: 260px;
}
.main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 12px 20px 20px;
}
.tip {
  margin-bottom: 12px;
}
.stats {
  margin-bottom: 10px;
  color: #606266;
  font-size: 13px;
}
.stats b {
  color: #303133;
}
.err {
  color: #f56c6c;
}
.content {
  flex: 1;
  display: flex;
  gap: 12px;
  min-height: 0;
}
.canvas-wrap {
  flex: 1;
  min-width: 0;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: center;
  overflow: hidden;
}
.canvas {
  width: 100%;
  height: 100%;
  touch-action: none;
}
.edge-line {
  stroke: #c8d0d8;
  stroke-width: 1.4;
}
.edge-label {
  font-size: 11px;
  fill: #8a949e;
}
.node {
  cursor: grab;
}
.node circle {
  stroke: #fff;
  stroke-width: 2;
  transition: stroke 0.15s;
}
.node.active circle {
  stroke: #303133;
}
.node.hovered circle {
  stroke: #409eff;
}
.node-label {
  font-size: 12px;
  fill: #303133;
  pointer-events: none;
  user-select: none;
}
.detail {
  width: 320px;
  flex: none;
  position: relative;
  overflow: auto;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 14px;
}
.detail h3 {
  margin: 0 0 8px;
  font-size: 16px;
  word-break: break-all;
}
.tag-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}
.kb-tag {
  font-size: 12px;
  color: #909399;
}
.node-meta {
  font-size: 12px;
  color: #909399;
  margin: -4px 0 8px;
}
.node-meta b {
  color: #303133;
}
.desc {
  margin: 0;
  font-size: 13px;
  color: #606266;
  line-height: 1.7;
  white-space: pre-wrap;
}
.rel-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 8px;
}
.rel-item {
  padding: 6px 0;
  border-bottom: 1px dashed #ebeef5;
  font-size: 13px;
  color: #303133;
  word-break: break-all;
}
.rel-type {
  color: #409eff;
  margin: 0 4px;
}
.rel-weight {
  float: right;
  color: #c0c4cc;
  font-size: 11px;
}
.rel-desc {
  margin-top: 3px;
  color: #909399;
  font-size: 12px;
}
.detail-hint {
  margin-top: 12px;
  font-size: 12px;
  color: #909399;
}
</style>

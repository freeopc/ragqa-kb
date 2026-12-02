<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="88%"
    class="gallery-drawer"
    :with-header="false"
    destroy-on-close
  >
    <div class="ig">
      <div class="ig-head">
        <div class="ig-title">
          {{ t('gallery.title') }}
          <span v-if="total" class="ig-count">{{ t('gallery.total', { total }) }}</span>
        </div>
        <div class="ig-tools">
          <el-select
            v-model="kbId"
            clearable
            :placeholder="t('common.allKbs')"
            size="small"
            style="width: 150px"
            @change="reload"
          >
            <el-option v-for="kb in kbs" :key="kb.id" :label="kb.name" :value="kb.id" />
          </el-select>
          <el-select
            v-model="sourceRef"
            clearable
            filterable
            :placeholder="t('gallery.allSources')"
            size="small"
            style="width: 240px"
            @change="reload"
          >
            <el-option
              v-for="s in sources"
              :key="s.sourceRef"
              :label="`${s.sourceName} (${s.count})`"
              :value="s.sourceRef"
            />
          </el-select>
          <el-input
            v-model="keyword"
            size="small"
            clearable
            :placeholder="t('gallery.searchPlaceholder')"
            style="width: 200px"
            @input="onSearchInput"
          />
          <el-button size="small" :loading="loading" @click="reload">{{ t('common.refresh') }}</el-button>
        </div>
      </div>

      <div v-if="errorText" class="ig-error">{{ errorText }}</div>
      <div v-else-if="!loading && !items.length" class="ig-empty">
        {{ t('gallery.empty') }}
      </div>

      <div v-else ref="scroller" class="ig-scroll" @scroll="onScroll">
        <div class="ig-grid">
          <div
            v-for="(it, i) in items"
            :key="it.id"
            class="ig-card"
            @click="openViewer(i)"
          >
            <img :src="rawUrl(it.storageRef)" :alt="it.sourceName" loading="lazy" class="ig-img" />
            <button type="button" class="ig-open" @click.stop="openSource(it)">{{ t('gallery.origin') }}</button>
            <div class="ig-meta">
              <span class="ig-src" :title="it.sourceName">{{ it.sourceName }}</span>
              <span v-if="it.page" class="ig-page">{{ t('gallery.page', { page: it.page }) }}</span>
            </div>
          </div>
        </div>
        <div v-if="loading" class="ig-more">{{ t('gallery.loadMore') }}</div>
        <div v-else-if="items.length >= total" class="ig-more">{{ t('gallery.allLoaded') }}</div>
      </div>

      <el-image-viewer
        v-if="viewerIndex >= 0"
        :url-list="viewerUrls"
        :initial-index="viewerIndex"
        hide-on-click-modal
        teleported
        @close="viewerIndex = -1"
      />
    </div>
  </el-drawer>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { fetchImages, fetchImageSources, rawUrl } from './api.js'

const { t } = useI18n()

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  // 问答页当前选中的知识库，打开时作为默认筛选
  kbId: { type: [Number, String], default: '' },
  kbs: { type: Array, default: () => [] },
})

const emit = defineEmits(['update:modelValue', 'open-source'])

const PAGE_SIZE = 30

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const kbId = ref('')
const keyword = ref('')
const sourceRef = ref('')
const sources = ref([])
const items = ref([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
// 错误文案存「词条 key + 参数」，切换语言后仍能按当前语言重新渲染
const error = ref(null)
const errorText = computed(() => (error.value ? t(error.value.key, error.value.params) : ''))
const viewerIndex = ref(-1)
const scroller = ref(null)

const viewerUrls = computed(() => items.value.map((it) => rawUrl(it.storageRef)))

let searchTimer = null

/** 首次打开：跟随问答页当前知识库并加载第一页 */
watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    kbId.value = props.kbId === '' || props.kbId == null ? '' : props.kbId
    keyword.value = ''
    sourceRef.value = ''
    viewerIndex.value = -1
    reload()
  }
)

function reload() {
  items.value = []
  total.value = 0
  page.value = 0
  error.value = null
  loadSources()
  loadMore()
}

async function loadSources() {
  try {
    sources.value = await fetchImageSources(kbId.value || undefined)
    // 知识库变了，来源筛选里已不存在的项要清掉
    if (sourceRef.value && !sources.value.some((s) => s.sourceRef === sourceRef.value)) {
      sourceRef.value = ''
    }
  } catch (e) {
    sources.value = []
  }
}

async function loadMore() {
  if (loading.value) return
  if (total.value && items.value.length >= total.value) return
  loading.value = true
  try {
    const res = await fetchImages({
      kbId: kbId.value || undefined,
      keyword: keyword.value.trim() || undefined,
      sourceRef: sourceRef.value || undefined,
      page: page.value + 1,
      size: PAGE_SIZE,
    })
    page.value = res.page || page.value + 1
    total.value = res.total || 0
    items.value = items.value.concat(res.items || [])
  } catch (e) {
    error.value = { key: 'gallery.loadFailed', params: { msg: e.message } }
  } finally {
    loading.value = false
  }
}

function onScroll() {
  const el = scroller.value
  if (!el) return
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 240) {
    loadMore()
  }
}

/** 关键字输入防抖：每停 350ms 查一次 */
function onSearchInput() {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    items.value = []
    total.value = 0
    page.value = 0
    error.value = null
    loadMore()
  }, 350)
}

function openViewer(index) {
  viewerIndex.value = index
}

/** 跳到来源文档：PDF 会直接定位到对应页 */
function openSource(it) {
  emit('open-source', {
    storageRef: it.sourceRef,
    fileName: it.sourceName,
    page: it.page || 0,
  })
}
</script>

<style scoped>
.ig {
  height: 100%;
  display: flex;
  flex-direction: column;
  padding: 14px 18px 8px;
  box-sizing: border-box;
}
.ig-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding-bottom: 10px;
  border-bottom: 1px solid #ebeef5;
}
.ig-title {
  font-size: 16px;
  font-weight: 600;
  color: #303133;
}
.ig-count {
  margin-left: 8px;
  font-size: 12px;
  font-weight: 400;
  color: #909399;
}
.ig-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ig-error,
.ig-empty {
  padding: 60px 0;
  text-align: center;
  color: #909399;
  font-size: 13px;
  line-height: 1.8;
}
.ig-error {
  color: #f56c6c;
}
.ig-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 14px 0 8px;
}
.ig-grid {
  column-count: 5;
  column-gap: 12px;
}
@media (max-width: 1500px) {
  .ig-grid {
    column-count: 4;
  }
}
@media (max-width: 1100px) {
  .ig-grid {
    column-count: 3;
  }
}
.ig-card {
  position: relative;
  break-inside: avoid;
  margin-bottom: 12px;
  border-radius: 8px;
  overflow: hidden;
  background: #f5f7fa;
  cursor: zoom-in;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08);
  transition: box-shadow 0.2s;
}
.ig-card:hover {
  box-shadow: 0 4px 14px rgba(0, 0, 0, 0.16);
}
.ig-img {
  display: block;
  width: 100%;
}
.ig-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 8px;
  background: #fff;
  font-size: 12px;
  color: #606266;
}
.ig-src {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ig-page {
  flex: none;
  color: #909399;
}
.ig-open {
  position: absolute;
  top: 6px;
  right: 6px;
  padding: 2px 8px;
  border: none;
  border-radius: 10px;
  background: rgba(0, 0, 0, 0.55);
  color: #fff;
  font-size: 12px;
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.2s;
}
.ig-card:hover .ig-open {
  opacity: 1;
}
.ig-more {
  padding: 14px 0 4px;
  text-align: center;
  font-size: 12px;
  color: #909399;
}
</style>

<style>
/* 抽屉本体在 Element Plus 内部结构中，需要非 scoped 样式去掉默认内边距 */
.gallery-drawer .el-drawer__body {
  padding: 0;
  overflow: hidden;
}
</style>

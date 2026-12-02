<script setup>
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { Check } from '@element-plus/icons-vue'
import { SUPPORTED_LOCALES, locale, setLocale } from '../i18n'

// 顶栏语言切换器：下拉里列出全部受支持语言，切换后整站（含 Element Plus 组件与对话框）立即生效。
const { t } = useI18n()

const current = computed(
  () => SUPPORTED_LOCALES.find((l) => l.value === locale.value) || SUPPORTED_LOCALES[0],
)
</script>

<template>
  <el-dropdown trigger="click" @command="setLocale">
    <el-button text :title="t('header.language')">{{ current.short }}</el-button>
    <template #dropdown>
      <el-dropdown-menu>
        <el-dropdown-item
          v-for="item in SUPPORTED_LOCALES"
          :key="item.value"
          :command="item.value"
          :disabled="item.value === current.value"
        >
          <span class="lang-item">
            <span class="lang-label">{{ item.label }}</span>
            <el-icon v-if="item.value === current.value" class="lang-check"><Check /></el-icon>
          </span>
        </el-dropdown-item>
      </el-dropdown-menu>
    </template>
  </el-dropdown>
</template>

<style scoped>
.lang-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
  min-width: 110px;
}

.lang-check {
  color: #409eff;
}
</style>

<script setup>
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { login } from './api'
import { setSession } from './auth'

// 登录对话框：由 App.vue 全局挂载，v-model 控制显隐；登录成功 emit('success') 让调用方继续原操作。
defineProps({ modelValue: { type: Boolean, default: false } })
const emit = defineEmits(['update:modelValue', 'success'])

const { t } = useI18n()

const username = ref('')
const password = ref('')
const loading = ref(false)

function close() {
  emit('update:modelValue', false)
}

async function submit() {
  if (!username.value.trim() || !password.value) {
    ElMessage.warning(t('toast.loginRequired'))
    return
  }
  loading.value = true
  try {
    const r = await login(username.value.trim(), password.value)
    setSession(r.token, r.displayName || r.username)
    username.value = ''
    password.value = ''
    ElMessage.success(t('toast.welcome', { name: r.displayName || r.username }))
    emit('success')
    close()
  } catch (e) {
    ElMessage.error(t('toast.loginFailed', { msg: e.message }))
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="t('login.title')"
    width="400px"
    :close-on-click-modal="false"
    append-to-body
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      class="login-tip"
      type="info"
      :closable="false"
      show-icon
      :title="t('login.tip')"
    />
    <el-form label-width="90px" @submit.prevent="submit">
      <el-form-item :label="t('login.username')">
        <el-input
          v-model="username"
          :placeholder="t('login.usernamePlaceholder')"
          :prefix-icon="User"
          clearable
          @keyup.enter="submit"
        />
      </el-form-item>
      <el-form-item :label="t('login.password')">
        <el-input
          v-model="password"
          type="password"
          :placeholder="t('login.passwordPlaceholder')"
          :prefix-icon="Lock"
          show-password
          @keyup.enter="submit"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="close">{{ t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="loading" @click="submit">{{ t('login.submit') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.login-tip {
  margin-bottom: 14px;
}
</style>

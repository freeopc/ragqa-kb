<script setup>
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { changePassword } from './api'

// 修改密码对话框：由 App.vue 全局挂载，v-model 控制显隐。
defineProps({ modelValue: { type: Boolean, default: false } })
const emit = defineEmits(['update:modelValue'])

const { t } = useI18n()

const oldPassword = ref('')
const newPassword = ref('')
const confirmPassword = ref('')
const loading = ref(false)

function close() {
  emit('update:modelValue', false)
}

async function submit() {
  if (!oldPassword.value) {
    ElMessage.warning(t('toast.oldPwdRequired'))
    return
  }
  if (!newPassword.value) {
    ElMessage.warning(t('toast.newPwdRequired'))
    return
  }
  if (newPassword.value.length < 6) {
    ElMessage.warning(t('toast.pwdTooShort'))
    return
  }
  if (newPassword.value === oldPassword.value) {
    ElMessage.warning(t('toast.pwdSameAsOld'))
    return
  }
  if (newPassword.value !== confirmPassword.value) {
    ElMessage.warning(t('toast.pwdMismatch'))
    return
  }
  loading.value = true
  try {
    await changePassword(oldPassword.value, newPassword.value)
    oldPassword.value = ''
    newPassword.value = ''
    confirmPassword.value = ''
    ElMessage.success(t('toast.pwdChanged'))
    close()
  } catch (e) {
    ElMessage.error(t('toast.pwdChangeFailed', { msg: e.message }))
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="t('pwd.title')"
    width="400px"
    :close-on-click-modal="false"
    append-to-body
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-form label-width="90px" @submit.prevent="submit">
      <el-form-item :label="t('pwd.old')">
        <el-input v-model="oldPassword" type="password" show-password :placeholder="t('pwd.oldPlaceholder')" @keyup.enter="submit" />
      </el-form-item>
      <el-form-item :label="t('pwd.new')">
        <el-input v-model="newPassword" type="password" show-password :placeholder="t('pwd.newPlaceholder')" @keyup.enter="submit" />
      </el-form-item>
      <el-form-item :label="t('pwd.confirm')">
        <el-input v-model="confirmPassword" type="password" show-password :placeholder="t('pwd.confirmPlaceholder')" @keyup.enter="submit" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="close">{{ t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="loading" @click="submit">{{ t('pwd.submit') }}</el-button>
    </template>
  </el-dialog>
</template>

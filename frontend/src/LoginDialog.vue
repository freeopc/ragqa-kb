<script setup>
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { login } from './api'
import { setSession } from './auth'

// 登录对话框：由 App.vue 全局挂载，v-model 控制显隐；登录成功 emit('success') 让调用方继续原操作。
defineProps({ modelValue: { type: Boolean, default: false } })
const emit = defineEmits(['update:modelValue', 'success'])

const username = ref('')
const password = ref('')
const loading = ref(false)

function close() {
  emit('update:modelValue', false)
}

async function submit() {
  if (!username.value.trim() || !password.value) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const r = await login(username.value.trim(), password.value)
    setSession(r.token, r.displayName || r.username)
    username.value = ''
    password.value = ''
    ElMessage.success(`欢迎，${r.displayName || r.username}`)
    emit('success')
    close()
  } catch (e) {
    ElMessage.error('登录失败：' + e.message)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="管理登录"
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
      title="知识库管理、日志诊断建库与知识条目维护需要管理员登录"
    />
    <el-form label-width="70px" @submit.prevent="submit">
      <el-form-item label="用户名">
        <el-input
          v-model="username"
          placeholder="请输入管理用户名"
          :prefix-icon="User"
          clearable
          @keyup.enter="submit"
        />
      </el-form-item>
      <el-form-item label="密码">
        <el-input
          v-model="password"
          type="password"
          placeholder="请输入密码"
          :prefix-icon="Lock"
          show-password
          @keyup.enter="submit"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :loading="loading" @click="submit">登 录</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.login-tip {
  margin-bottom: 14px;
}
</style>

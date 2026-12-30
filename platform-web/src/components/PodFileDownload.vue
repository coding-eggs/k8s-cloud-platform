<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { getAccessToken, renewIfDue } from '@/auth/oauth'
import type { K8sPod } from '@/types'

const props = defineProps<{ tenantId: string; clusterId: string; namespace: string; pod: K8sPod }>()
const emit = defineEmits<{ close: [] }>()
const container = ref(props.pod.containers?.[0] ?? '')
const path = ref('')
const busy = ref(false)
const received = ref(0)
const error = ref('')
let socket: WebSocket | undefined
let disposed = false
let timer: ReturnType<typeof setTimeout> | undefined
function stop() {
  clearTimeout(timer)
  const pending = socket
  socket = undefined
  pending?.close()
  busy.value = false
}
function armTimeout() {
  clearTimeout(timer)
  timer = setTimeout(() => { error.value = '等待文件数据超时，请重试'; stop() }, 60000)
}
onBeforeUnmount(() => { disposed = true; stop() })

async function download() {
  if (busy.value || !container.value || !path.value.startsWith('/')) return
  busy.value = true
  received.value = 0
  error.value = ''
  const filename = path.value.split('/').pop() || 'download'
  try {
    await renewIfDue()
    if (disposed) return
    const url = new URL('/api/ws/pod/exec', location.href)
    url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
    url.search = new URLSearchParams({ tenantId: props.tenantId, clusterId: props.clusterId,
      namespace: props.namespace, name: props.pod.name, container: container.value,
      download: path.value, access_token: getAccessToken() ?? '' }).toString()
    const ws = new WebSocket(url)
    socket = ws
    armTimeout()
    const chunks: ArrayBuffer[] = []
    ws.onmessage = event => {
      if (ws !== socket) return
      try {
        const frame = JSON.parse(String(event.data))
        if (frame.type === 'file') {
          const bytes = Uint8Array.from(atob(frame.data), c => c.charCodeAt(0))
          received.value += bytes.length
          if (received.value > 64 * 1024 * 1024) throw new Error('文件超过 64 MiB 下载上限')
          chunks.push(bytes.buffer)
          armTimeout()
        } else if (frame.type === 'exit') {
          if (frame.code !== 0 || received.value !== frame.bytes) throw new Error('文件读取失败或传输不完整，请检查容器、路径和读取权限')
          const link = document.createElement('a')
          link.href = URL.createObjectURL(new Blob(chunks))
          link.download = filename
          link.click()
          setTimeout(() => URL.revokeObjectURL(link.href), 30000)
          stop()
          ElMessage.success('文件已交给浏览器保存')
          emit('close')
        } else if (frame.type === 'error' || frame.type === 'output') {
          throw new Error(frame.message || '服务端未启用文件下载')
        }
      } catch (cause) {
        error.value = cause instanceof Error ? cause.message : '下载失败'
        stop()
      }
    }
    ws.onclose = () => {
      if (ws !== socket) return
      error.value = '下载连接中断，请检查当前租户的 Pod 终端权限及网络后重试。'
      stop()
    }
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '下载连接失败'
    stop()
  }
}
</script>
<template>
  <el-dialog :model-value="true" :title="'下载文件 · ' + pod.name" width="min(480px, 95vw)" @close="emit('close')">
    <el-form label-width="80px" :disabled="busy">
      <el-form-item label="容器"><el-select v-model="container">
        <el-option v-for="item in pod.containers" :key="item" :value="item" />
      </el-select></el-form-item>
      <el-form-item label="文件路径"><el-input v-model="path" placeholder="容器内绝对路径，如 /var/log/app.log" @keyup.enter="download" /></el-form-item>
    </el-form>
    <p class="muted">{{ busy ? '已接收 ' + Math.ceil(received / 1024) + ' KiB' : '支持单个普通文件，最大 64 MiB。' }}</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <template #footer>
      <el-button @click="emit('close')">取消</el-button>
      <el-button type="primary" :loading="busy" :disabled="!container || !path.startsWith('/')" @click="download">下载</el-button>
    </template>
  </el-dialog>
</template>

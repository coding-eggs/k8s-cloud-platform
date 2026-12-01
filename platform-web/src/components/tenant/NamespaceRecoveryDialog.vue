<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import http from '@/api/http'

interface Target {
  id: string
  namespace: string
  clusterId: string
  clusterName?: string
  tenantName?: string
  lifecycle?: string
}
type Action = 'stop' | 'delete' | 'restore'
interface Impact { uid: string; pods: number; volumes: string[]; workloads: string[] }
const emit = defineEmits<{ saved: [] }>()
const target = ref<Target>()
const action = ref<Action>('stop')
const impact = ref<Impact>()
const confirmation = ref('')
const visible = ref(false)
const saving = ref(false)
const needsName = computed(() => action.value === 'delete' || target.value?.lifecycle === 'ACTIVE')
const titles = { stop: '回收资源 · Pod 归零', delete: '删除整个命名空间', restore: '恢复空间' }
let requestId = 0

async function open(row: Target, operation: Action) {
  if (saving.value) return
  const id = ++requestId
  const result = await http.post<never, Impact>('/namespace-requests/preview', { allocationId: row.id })
  if (id !== requestId) return
  target.value = row
  impact.value = result
  action.value = operation
  confirmation.value = ''
  visible.value = true
}
async function submit() {
  if (!target.value || !impact.value || saving.value || (needsName.value && confirmation.value !== target.value.namespace)) return
  saving.value = true
  try {
    await http.post('/namespace-requests/' + action.value, {
      allocationId: target.value.id, uid: impact.value.uid, confirmation: confirmation.value,
    })
    visible.value = false
    ElMessage.success(action.value === 'restore' ? '已提交恢复任务' : '已提交回收任务')
    emit('saved')
  } finally { saving.value = false }
}
defineExpose({ open })
</script>

<template>
  <el-dialog v-model="visible" :title="titles[action]" width="min(540px, 95vw)" append-to-body>
    <template v-if="impact && target">
      <p v-if="target.tenantName">租户 · {{ target.tenantName }}</p>
      <p>{{ target.clusterName || target.clusterId }} / <b>{{ target.namespace }}</b> · {{ impact.pods }} 个 Pod</p>
      <p>控制器 {{ impact.workloads.join('、') || '无' }}</p>
      <p>数据卷与回收策略 {{ impact.volumes.join('、') || '无' }}</p>
      <p v-if="action === 'stop'">将撤销租户访问、暂停 CronJob 并清空 Pod。命名空间、工作负载定义和普通 PVC 保留，Pod 临时数据会丢失。</p>
      <p v-else-if="action === 'delete'">将删除整个命名空间，卷数据可能随回收策略删除。</p>
      <p v-else>将恢复租户访问，解除 Pod 数量限制并恢复本次暂停的 CronJob。独立 Pod 需要手动重建。</p>
      <el-form v-if="needsName" label-position="top" @submit.prevent>
        <el-form-item label="输入完整命名空间名称以确认"><el-input v-model="confirmation" :placeholder="target.namespace" /></el-form-item>
      </el-form>
    </template>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button :type="action === 'restore' ? 'primary' : 'danger'" :disabled="needsName && confirmation !== target?.namespace"
        :loading="saving" @click="submit">{{ action === 'restore' ? '确认恢复' : action === 'delete' ? '确认删除空间' : '确认归零' }}</el-button>
    </template>
  </el-dialog>
</template>

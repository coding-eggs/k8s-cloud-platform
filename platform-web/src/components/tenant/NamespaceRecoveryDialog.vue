<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import http from '@/api/http'
import { fmtDate } from '@/utils/format'
import { deletionTiming } from '@/utils/namespaceRecovery'

interface Target {
  id: string
  namespace: string
  clusterId: string
  clusterName?: string
  tenantName?: string
  lifecycle?: string
  expiresAt?: number | null
}
type Action = 'stop' | 'delete' | 'restore'
interface Impact { uid: string; pods: number; volumes: string[]; workloads: string[]; endpoints: string[]; resources: Record<string, string[]> }
const emit = defineEmits<{ saved: [] }>()
const target = ref<Target>()
const action = ref<Action>('stop')
const impact = ref<Impact>()
const blockers = computed(() => action.value === 'delete' ? impact.value?.resources?.BLOCK ?? [] : [])
const groups = computed(() => Object.entries(impact.value?.resources ?? {}).filter(([key]) => key !== 'BLOCK'))
const confirmation = ref('')
const visible = ref(false)
const saving = ref(false)
const needsName = computed(() => action.value === 'delete' || target.value?.lifecycle === 'ACTIVE')
const titles = { stop: '停止业务', delete: '删除命名空间', restore: '恢复空间' }
const deleteWarning = computed(() => {
  if (target.value?.lifecycle === 'ALLOCATION_FAILED') return '分配未完成。删除将销毁整个命名空间，包括分配前已有的资源。'
  const end = target.value?.expiresAt
  switch (deletionTiming(end)) {
    case 'permanent': return '该命名空间为永久分配。删除后无法恢复。'
    case 'early': return '该命名空间尚未到期（有效期至 ' + fmtDate(end) + '），提前删除无法恢复。'
    case 'expired': return '该命名空间已到期，删除后无法恢复。'
  }
})
let requestId = 0

async function open(row: Target, operation: Action) {
  if (saving.value) return
  const id = ++requestId
  const result = await http.post<never, Impact>('/namespace-requests/preview', { allocationId: row.id })
  if (id !== requestId) return
  target.value = { ...row }
  impact.value = result
  action.value = operation
  confirmation.value = ''
  visible.value = true
}
async function submit() {
  if (!target.value || !impact.value || blockers.value.length || saving.value || (needsName.value && confirmation.value !== target.value.namespace)) return
  saving.value = true
  try {
    await http.post('/namespace-requests/' + action.value, {
      allocationId: target.value.id, uid: impact.value.uid, confirmation: confirmation.value,
      lifecycle: target.value.lifecycle, expiresAt: target.value.expiresAt ?? null,
    })
    visible.value = false
    ElMessage.success(action.value === 'delete' ? '已提交删除任务，可在「待回收空间」查看进度'
      : action.value === 'restore' ? '已提交恢复任务' : '已提交停止任务')
    emit('saved')
  } finally { saving.value = false }
}
defineExpose({ open })
</script>

<template>
  <el-dialog v-model="visible" :title="titles[action]" width="min(660px, 95vw)" append-to-body
    :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving">
    <template v-if="impact && target">
      <div class="recovery-impact">
        <el-alert v-if="action === 'delete'" type="error" :closable="false" show-icon :title="deleteWarning"
          description="将终止该空间内的业务，删除工作负载、配置、Secret 和 PVC。请先确认重要数据已备份。" />
        <div><b>{{ target.namespace }}</b> · {{ target.clusterName || target.clusterId }}<span v-if="target.tenantName"> · {{ target.tenantName }}</span></div>
        <div>当前有 {{ impact.pods }} 个 Pod，{{ impact.volumes.length }} 个 PVC</div>
        <div class="recovery-list">工作负载　{{ impact.workloads.join('、') || '无' }}</div>
        <template v-if="action === 'delete'">
          <div v-if="impact.endpoints?.length" class="recovery-list">服务入口　{{ impact.endpoints.join('、') }}</div>
          <div v-for="[label, values] in groups" :key="label" class="recovery-list">
            {{ label }}（{{ values.length }}）　{{ values.join('、') }}
          </div>
          <el-alert v-if="blockers.length" type="error" :closable="false" title="请先处理以下问题，再重新预览">
            <div v-for="reason in blockers" :key="reason">{{ reason }}</div>
          </el-alert>
          <div>平台只能识别已登记的依赖。请核对直接使用服务地址的外部系统和其他命名空间。</div>
        </template>
        <div v-if="impact.volumes.length" class="recovery-list">PVC 与回收策略　{{ impact.volumes.join('、') }}</div>
        <div v-if="action === 'delete' && impact.volumes.length">
          Delete 可能删除底层数据，Retain 会保留存储卷。策略未知时请先核实。
        </div>
        <div v-if="action === 'stop'">将撤销租户访问、暂停 CronJob 并清空 Pod。保留命名空间、工作负载定义和普通 PVC，Pod 临时数据会丢失。</div>
        <div v-if="action === 'restore'">将恢复租户访问，解除 Pod 数量限制并恢复本次暂停的 CronJob。独立 Pod 需要手动重建。</div>
      </div>
      <el-form v-if="needsName && !blockers.length" label-position="top" @submit.prevent>
        <el-form-item label="输入完整命名空间名称以确认"><el-input v-model="confirmation" :placeholder="target.namespace" /></el-form-item>
      </el-form>
    </template>
    <template #footer>
      <el-button :disabled="saving" @click="visible = false">取消</el-button>
      <el-button :type="action === 'restore' ? 'primary' : 'danger'" :disabled="!!blockers.length || (needsName && confirmation !== target?.namespace)"
        :loading="saving" @click="submit">{{ action === 'restore' ? '确认恢复' : action === 'delete' ? '确认删除命名空间' : '确认停止' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.recovery-impact { display: grid; gap: 12px; max-height: 52vh; overflow-y: auto; padding-right: 6px; line-height: 1.6; margin-bottom: 18px; overflow-wrap: anywhere; }
.recovery-list { max-height: 120px; overflow-y: auto; }
</style>

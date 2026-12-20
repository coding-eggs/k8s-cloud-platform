<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { admissionError } from '@/utils/admissionDiagnosis'
import { workloadApi } from '@/api'
import { useResourceContext } from '@/stores/context'
import type { WorkloadKind } from '@/types/workload'
import { approvedGpuOptions, type ApprovedGpuSpec, type PodTemplate } from '@/api/workloadGpu'
import { podGpuKeys, workloadGpuDemand } from '@/utils/workloadGpu'

const rejection = ref('')
const emit = defineEmits<{ saved: [] }>()
const { state } = useResourceContext()
const visible = ref(false)
const saving = ref(false)
const restriction = ref('')
const original = ref(1)
const gpu = ref<{ template: PodTemplate; option: ApprovedGpuSpec }>()
const checking = ref(false)
const unavailable = ref(false)
const demand = computed(() => gpu.value && target.value && replicas.value != null
  ? workloadGpuDemand(gpu.value.template, gpu.value.option, target.value.kind, replicas.value, original.value > 0)
  : null)
const increasing = computed(() => (replicas.value ?? 0) > original.value)
const blocked = computed(() => increasing.value && (checking.value || !!restriction.value || !!demand.value?.error))
const replicas = ref<number | undefined>(1)
const target = ref<{ name: string; kind: WorkloadKind }>()
watch(() => [state.clusterId, state.namespace, state.tenantId], () => { visible.value = false })
async function open(row: { name: string; kind?: string; replicas?: number | null; scaleUpBlockedReason?: string | null }) {
  if (row.kind !== 'deployment' && row.kind !== 'statefulset') return
  rejection.value = ''
  gpu.value = undefined
  checking.value = true
  unavailable.value = false
  target.value = { name: row.name, kind: row.kind }
  original.value = replicas.value = row.replicas ?? 1
  restriction.value = row.scaleUpBlockedReason ?? ''
  visible.value = true
  const current = target.value
  try {
    const scope = { tenantId: state.tenantId!, clusterId: state.clusterId!, namespace: state.namespace! }
    const detail = await workloadApi.get(row.name, scope)
    if (!visible.value || current !== target.value || current.kind !== detail.kind) return
    if (replicas.value === original.value) replicas.value = detail.replicas ?? 1
    original.value = detail.replicas ?? 1
    restriction.value = detail.scaleUpBlockedReason ?? ''
    const template = detail.podTemplate
    const key = podGpuKeys(template)[0]
    if (!key || !template) return
    const { rows } = await approvedGpuOptions(scope)
    if (!visible.value || current !== target.value) return
    const option = rows.find(o => o.resourceKey === key)
    if (option) gpu.value = { template, option }
    else unavailable.value = true
  } catch {
    if (current === target.value) unavailable.value = true
  } finally {
    if (current === target.value) checking.value = false
  }
}
async function save() {
  if (blocked.value || !target.value || !Number.isInteger(replicas.value) || replicas.value! < 0 || saving.value) return
  rejection.value = ''
  const current = target.value
  saving.value = true
  try {
    await workloadApi.update(target.value.name, { tenantId: state.tenantId!, clusterId: state.clusterId! },
      { ...target.value, namespace: state.namespace!, replicasOnly: true, replicas: replicas.value })
    visible.value = false
    ElMessage.success('期望副本数已更新')
    emit('saved')
  } catch (e) {
    if (visible.value && current === target.value) rejection.value = admissionError(e)
  } finally { saving.value = false }
}
defineExpose({ open })
</script>

<template>
  <el-dialog v-model="visible" :title="'调整副本数 · ' + target?.name" width="420px">
    <el-form label-width="100px"><el-form-item label="期望副本数">
      <el-input-number v-model="replicas" :min="0" :max="64" step-strictly />
    </el-form-item></el-form>
    <div v-if="gpu && demand" class="gpu-scale" aria-live="polite">
      <b>{{ gpu.option.product }} · {{ gpu.option.nominalGb }} GB</b>
      <div>{{ demand.summary }}</div>
      <div>配额上限 {{ gpu.option.hard }} 张，剩余 {{ gpu.option.remaining ?? '未知' }} 张</div>
      <div v-if="demand.error" class="excess">{{ demand.error }}{{ increasing ? '' : '仍可缩容。' }}</div>
      <div v-else-if="increasing && demand.warning" class="notice">{{ demand.warning }}</div>
    </div>
    <p v-else-if="checking && increasing" role="status">正在核对模板和资源配额…</p>
    <p v-else-if="unavailable && increasing" role="status">暂时无法预估用量，提交时将由服务端校验。</p>
    <el-alert v-if="restriction" type="warning" :closable="false" show-icon
      title="当前模板暂不能扩容，仍可缩容" :description="restriction" />
    <el-alert v-if="replicas === 0" type="warning" :closable="false" title="缩至 0 将停止该工作负载的所有副本" />
    <AdmissionFailure v-if="rejection" :scope="state" :message="rejection" :context="'调整副本数 · ' + target?.name" />
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :disabled="blocked || !Number.isInteger(replicas)" :loading="saving" @click="save">确定</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.gpu-scale { margin-bottom: 12px; line-height: 1.7; overflow-wrap: anywhere; }
.excess { color: var(--el-color-danger); }
.notice { color: var(--el-color-warning-dark-2); }
</style>

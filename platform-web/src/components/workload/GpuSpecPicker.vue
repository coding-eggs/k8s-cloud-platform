<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { gpuSupportLabel, gpuValidationLabel } from '@/utils/gpu'
import { fmtDate } from '@/utils/format'
import { approvedGpuOptions, gpuSchedulingPreview } from '@/api/workloadGpu'
import type { ApprovedGpuSpec, PodTemplate, SchedulingPreview } from '@/api/workloadGpu'

const props = defineProps<{
  tenantId?: string | null; clusterId?: string | null; namespace?: string | null
  modelValue?: string | null; disabled?: boolean; podTemplate?: PodTemplate | null; replicas?: number | null
  kind?: string
}>()
const emit = defineEmits<{
  'update:modelValue': [specId: string]
  select: [option: ApprovedGpuSpec | null]
  resolved: [option: ApprovedGpuSpec | null]
  bindingError: [message: string]
}>()
const options = ref<ApprovedGpuSpec[]>([])
const warnings = ref<string[]>([])
const minimum = ref<number>()
const loading = ref(false)
const loadError = ref('')
const preview = ref<SchedulingPreview | null>(null)
const previewError = ref('')
const scope = computed(() => props.tenantId && props.clusterId && props.namespace
  ? { tenantId: props.tenantId, clusterId: props.clusterId, namespace: props.namespace } : null)
const selected = computed(() => options.value.find(o => o.specId === props.modelValue) ?? null)
const showMemoryFilter = computed(() => new Set(options.value.map(o => o.nominalGb)).size > 1)
const filtered = computed(() => options.value.filter(o => o.nominalGb >= (minimum.value ?? 0)))
const expanded = ref(false)
watch([scope, () => props.modelValue], () => { expanded.value = false })
const retry = ref(0)
watch([scope, retry], async ([current], _, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  minimum.value = undefined
  options.value = []
  warnings.value = []
  loadError.value = ''
  loading.value = !!current
  if (!current) return
  try {
    const result = await approvedGpuOptions(current)
    if (active) {
      options.value = result.rows ?? []
      warnings.value = result.warnings ?? []
    }
  } catch (e) {
    if (active) loadError.value = e instanceof Error ? e.message : '读取此命名空间的 GPU 配额失败'
  } finally {
    if (active) loading.value = false
  }
}, { immediate: true })
watch(selected, value => emit('resolved', value), { immediate: true })

async function choose(id?: string): Promise<void> {
  const option = options.value.find(o => o.specId === id) ?? null
  const previous = props.modelValue
  if (previous && option && previous !== option.specId) {
    const previousScope = scope.value
    try {
      await ElMessageBox.confirm('从 ' + previous + ' 切换到 ' + option.specId + '？新规格的剩余配额为 '
        + (option.remaining ?? '未知') + ' 张。', '切换整卡规格', { confirmButtonText: '切换规格', cancelButtonText: '保留原规格' })
    } catch { return }
    if (previousScope !== scope.value || previous !== props.modelValue || props.disabled) return
  }
  emit('select', option)
  emit('update:modelValue', option?.specId ?? '')
}

watch([scope, () => props.podTemplate, selected], ([current, template, option], _, cleanup) => {
  preview.value = null
  previewError.value = ''
  if (!current || !template || !option) return
  let active = true
  const timer = setTimeout(async () => {
    try {
      const result = await gpuSchedulingPreview(current, template)
      if (active) preview.value = result
    } catch (e) {
      if (active) previewError.value = e instanceof Error ? e.message : '暂时无法估算哪些节点可以运行此 Pod'
    }
  }, 350)
  cleanup(() => { active = false; clearTimeout(timer) })
}, { immediate: true, deep: true })
watch(() => preview.value?.directBindingError, value => emit('bindingError', value ?? ''))
function statuses(values: string[] | undefined, label: (code: string) => string, fallback: string) {
  return values?.length ? [...new Set(values.map(label))].join('、') : fallback
}
const targetDemand = computed(() => preview.value && props.kind !== 'daemonset'
  ? preview.value.perPod * (props.replicas ?? 1) : null)
// 预览的配额提示来自最新查询。多副本总量另算，同一问题只展示一次。
const quotaWarning = computed(() => {
  const result = preview.value
  if (!result || targetDemand.value === 0) return ''
  const note = result.notes.find(isQuotaNote)
  if (note) return note
  const remaining = selected.value?.remaining
  return remaining != null && (targetDemand.value ?? result.perPod) > remaining
    ? '剩余 GPU 配额不足，部分 Pod 可能无法创建。' : ''
})
function isQuotaNote(note: string) {
  return note.includes('剩余额度不足') || note.includes('剩余额度未知')
}
const detailNotes = computed(() => preview.value?.notes.filter(note => !isQuotaNote(note)) ?? [])
</script>

<template>
  <div class="gpu-picker">
    <el-select :model-value="modelValue || undefined" clearable filterable :disabled="disabled" :loading="loading"
               aria-label="已获批的 GPU 规格" placeholder="选择已获批的 GPU 规格" @change="choose"
               @visible-change="(open: boolean) => { if (!open) minimum = undefined }">
      <template v-if="showMemoryFilter" #header>
        <div class="gpu-filter">
          <span>仅显示单卡显存 ≥</span>
          <el-input-number v-model="minimum" aria-label="按最低单卡显存筛选，单位 GB" :min="0" :controls="false"
                           size="small" placeholder="不限" @keydown.enter.stop />
          <span>GB</span>
        </div>
      </template>
      <el-option v-for="o in filtered" :key="o.specId" :value="o.specId"
                 :label="o.product + ' · ' + o.nominalGb + ' GB'" />
    </el-select>
    <div v-for="warning in warnings" :key="warning" class="warn" role="alert">{{ warning }}</div>
    <div v-if="loadError" role="status">{{ loadError }} <el-button link @click="retry++">重试</el-button></div>
    <div v-else-if="scope && !loading && !options.length && !warnings.length">此命名空间暂无可选的 GPU 规格。请先申请 GPU 配额，已有配额时请联系管理员检查节点是否已上报对应的 GPU。</div>
    <div v-if="modelValue && !selected && !loading" role="alert">暂时无法确认原 GPU 规格 {{ modelValue }} 是否可用。</div>
    <template v-if="selected">
      <div class="gpu-summary">
        <span>剩余配额 {{ selected.remaining ?? '未知' }} / {{ selected.hard }} 张</span>
        <span v-if="targetDemand !== null">共需 {{ targetDemand }} 张</span>
        <span v-else-if="preview">每个 Pod 需要 {{ preview.perPod }} 张</span>
        <span v-if="preview" :class="{ warn: !preview.candidates }">预计满足单个 Pod 需求的节点：{{ preview.candidates }} 个</span>
        <el-button link type="primary" size="small" :aria-expanded="expanded" @click="expanded = !expanded">
          {{ expanded ? '收起详情' : '调度详情' }}
        </el-button>
      </div>
      <div v-if="previewError" class="warn" role="status">{{ previewError }}</div>
      <div v-if="preview?.directBindingError" class="warn" role="alert">{{ preview.directBindingError }}</div>
      <div v-if="quotaWarning" class="warn" role="status">{{ quotaWarning }}</div>
      <div v-if="expanded" class="gpu-details">
        <div>规格 ID {{ selected.specId }}</div>
        <div>NVIDIA 官方支持：{{ statuses(selected.officialStatuses, gpuSupportLabel, '暂无法确认') }} · CUDA 验收：{{ statuses(selected.validationStatuses, gpuValidationLabel, '暂无记录') }}</div>
        <template v-if="preview">
          <div>每个 Pod 需要 {{ preview.perPod }} 张 · 符合节点条件的有 {{ preview.matched }} 台 · 单台最多剩余 {{ preview.maxFree ?? '未知' }} 张</div>
          <div v-for="(count, reason) in preview.excluded" :key="reason">{{ reason }}（{{ count }} 个节点）</div>
          <div v-for="note in detailNotes" :key="note">{{ note }}</div>
          <div>估算时间 {{ fmtDate(preview.observedAt) }}</div>
        </template>
      </div>
    </template>
  </div>
</template>

<style scoped>
.gpu-picker {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  width: min(560px, 100%);
  gap: 6px;
  line-height: 1.6;
  font-size: 13px;
  color: var(--el-text-color-regular);
  overflow-wrap: anywhere;
}
.gpu-picker .el-select { width: min(400px, 100%); }
.gpu-filter, .gpu-summary { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 14px; }
.gpu-filter { gap: 6px; font-size: 13px; }
.gpu-filter .el-input-number { width: 80px; }
.gpu-details {
  display: grid;
  gap: 4px;
  padding: 8px 12px;
  border-left: 2px solid var(--el-border-color);
  background: var(--el-fill-color-light);
  font-size: 12px;
}
.warn { color: var(--el-color-warning-dark-2); }
</style>

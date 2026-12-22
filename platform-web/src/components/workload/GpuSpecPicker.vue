<script setup lang="ts">
import { computed, inject, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { gpuSupportLabel, gpuValidationLabel } from '@/utils/gpu'
import { fmtDate } from '@/utils/format'
import { useGpuOptions, useGpuPreview, workloadGpuKey } from '@/composables/useGpuPicker'
import type { ApprovedGpuSpec, PodTemplate } from '@/api/workloadGpu'

const props = defineProps<{
  tenantId?: string | null; clusterId?: string | null; namespace?: string | null
  modelValue?: string | null; disabled?: boolean; podTemplate?: PodTemplate | null; replicas?: number | null
  kind?: string; requiredKey?: string; liveSpecId?: string | null
}>()
const emit = defineEmits<{
  'update:modelValue': [specId: string]
  select: [option: ApprovedGpuSpec | null]
  resolved: [option: ApprovedGpuSpec | null]
}>()
const shared = inject(workloadGpuKey, null)
const { scope, options, warnings, loading, loadError, retry } = shared?.catalog ?? useGpuOptions(props)
const minimum = ref<number>()
const selected = computed(() => options.value.find(o => o.specId === props.modelValue) ?? null)
const showMemoryFilter = computed(() => new Set(options.value.map(o => o.nominalGb)).size > 1)
const filtered = computed(() => options.value.filter(o => o.nominalGb >= (minimum.value ?? 0)))
const canChoose = computed(() => !loading.value && !!scope.value && !loadError.value
  && options.value.some(o => !props.requiredKey || o.resourceKey === props.requiredKey))
const expanded = ref(false)
watch([scope, retry], () => { minimum.value = undefined })
watch([scope, () => props.modelValue], () => { expanded.value = false })
if (!shared) watch(selected, value => emit('resolved', value), { immediate: true })

async function choose(id?: string): Promise<void> {
  const option = options.value.find(o => o.specId === id) ?? null
  if (props.disabled || (id && (!canChoose.value || !option || (props.requiredKey && props.requiredKey !== option.resourceKey)))) return
  const previous = props.modelValue
  if (previous && option && previous !== option.specId) {
    const previousScope = scope.value
    try {
      await ElMessageBox.confirm('从 ' + previous + ' 切换到 ' + option.specId + '？新规格的剩余配额为 '
        + (option.remaining ?? '未知') + ' 张。', '切换整卡规格', { confirmButtonText: '切换规格', cancelButtonText: '保留原规格' })
    } catch { return }
    if (previousScope !== scope.value || previous !== props.modelValue || props.disabled || !options.value.includes(option)) return
  }
  emit('select', option)
  emit('update:modelValue', option?.specId ?? '')
}

const { preview, previewError } = shared?.scheduling ?? useGpuPreview(scope, () => selected.value ? props.podTemplate : null)
function statuses(values: string[] | undefined, label: (code: string) => string, fallback: string) {
  return values?.length ? [...new Set(values.map(label))].join('、') : fallback
}
const demand = computed(() => shared?.demand.value)
const targetDemand = computed(() => preview.value && props.kind !== 'daemonset'
  ? preview.value.perPod * (props.replicas ?? 1) : null)
// 预览的配额提示来自最新查询。多副本总量另算，同一问题只展示一次。
const quotaWarning = computed(() => {
  const result = preview.value
  if (demand.value?.error || demand.value?.total === 0) return ''
  if (demand.value) return demand.value.warning || result?.notes.find(isQuotaNote) || ''
  if (!result || targetDemand.value === 0) return ''
  const note = result.notes.find(isQuotaNote)
  const remaining = selected.value?.remaining
  if (props.liveSpecId && props.liveSpecId === selected.value?.specId && remaining != null
      && (targetDemand.value ?? result.perPod) > remaining)
    return '已用配额包含正在运行的副本。若发布时需要先启动新副本，请预留额度或选择先释放再更新。'
  if (note) return note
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
    <div class="gpu-inputs">
      <el-select :model-value="modelValue || undefined" clearable filterable :disabled="disabled || !canChoose" :loading="loading"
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
                   :disabled="!!requiredKey && o.resourceKey !== requiredKey"
                   :label="o.product + ' · ' + o.nominalGb + ' GB'" />
      </el-select>
      <el-button v-if="modelValue && !canChoose && !loading" link :disabled="disabled" @click="choose()">移除 GPU</el-button>
      <slot name="cards" :option="selected" />
    </div>
    <div v-for="warning in warnings" :key="warning" class="warn" role="alert">{{ warning }}</div>
    <div v-if="!scope" role="status">请选择租户、集群和命名空间后再选择 GPU。</div>
    <div v-else-if="loadError" role="status">{{ loadError }} <el-button link @click="retry++">重试</el-button></div>
    <div v-else-if="scope && !loading && !options.length && !warnings.length">此命名空间暂无可选的 GPU 规格。请先申请 GPU 配额，已有配额时请联系管理员检查节点是否已上报对应的 GPU。</div>
    <div v-else-if="!loading && options.length && !canChoose" role="status">此 Pod 已选用的 GPU 规格当前不可用。</div>
    <div v-if="modelValue && !selected && !loading" role="alert">暂时无法确认原 GPU 规格 {{ modelValue }} 是否可用。</div>
    <slot name="hint" />
    <template v-if="selected">
      <div class="gpu-summary">
        <span>剩余配额 {{ selected.remaining ?? '未知' }} / {{ selected.hard }} 张</span>
        <span v-if="demand" :class="{ 'over-limit': demand.error }">{{ demand.summary }}</span>
        <span v-else-if="targetDemand !== null">所有副本共需 {{ targetDemand }} 张</span>
        <span v-else-if="preview">每个 Pod 需要 {{ preview.perPod }} 张</span>
        <span v-if="preview" :class="{ warn: !preview.candidates }">预计满足单个 Pod 需求的节点：{{ preview.candidates }} 个</span>
        <el-button link type="primary" size="small" :aria-expanded="expanded" @click="expanded = !expanded">
          {{ expanded ? '收起详情' : '调度详情' }}
        </el-button>
      </div>
      <div v-if="previewError" class="warn" role="status">{{ previewError }}</div>
      <div v-if="preview?.directBindingError" class="warn" role="alert">{{ preview.directBindingError }}</div>
      <div v-if="demand?.error" class="over-limit" role="alert">{{ demand.error }}</div>
      <div v-else-if="quotaWarning" class="warn" role="status">{{ quotaWarning }}</div>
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
.gpu-inputs { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.gpu-inputs .el-select { flex: 1 1 260px; max-width: 400px; min-width: 0; }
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
.over-limit { color: var(--el-color-danger); }
.warn { color: var(--el-color-warning-dark-2); }
</style>

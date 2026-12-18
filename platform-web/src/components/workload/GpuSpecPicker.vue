<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { approvedGpuOptions, gpuSchedulingPreview } from '@/api/workloadGpu'
import type { ApprovedGpuSpec, PodTemplate, SchedulingPreview } from '@/api/workloadGpu'

const props = defineProps<{
  tenantId?: string | null; clusterId?: string | null; namespace?: string | null
  modelValue?: string | null; disabled?: boolean; podTemplate?: PodTemplate | null; replicas?: number | null
  kind?: string
  /** 外层表单提供显存筛选值时，隐藏内置筛选框。 */
  minimumGb?: number
}>()
const emit = defineEmits<{
  'update:modelValue': [specId: string]
  select: [option: ApprovedGpuSpec | null]
  resolved: [option: ApprovedGpuSpec | null]
  bindingError: [message: string]
}>()
const options = ref<ApprovedGpuSpec[]>([])
const minimum = ref<number>()
const loading = ref(false)
const loadError = ref('')
const preview = ref<SchedulingPreview | null>(null)
const previewError = ref('')
const scope = computed(() => props.tenantId && props.clusterId && props.namespace
  ? { tenantId: props.tenantId, clusterId: props.clusterId, namespace: props.namespace } : null)
const selected = computed(() => options.value.find(o => o.specId === props.modelValue) ?? null)
const filtered = computed(() => options.value.filter(o => o.nominalGb >= (props.minimumGb ?? minimum.value ?? 0)))
const retry = ref(0)
watch([scope, retry], async ([current], _, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  options.value = []
  loadError.value = ''
  loading.value = !!current
  if (!current) return
  try {
    const result = await approvedGpuOptions(current)
    if (active) options.value = result.rows ?? []
  } catch (e) {
    if (active) loadError.value = e instanceof Error ? e.message : '无法读取当前命名空间的生效 GPU 额度'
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
      await ElMessageBox.confirm('从 ' + previous + ' 切换到 ' + option.specId + '？新规格剩余额度为 '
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
      if (active) previewError.value = e instanceof Error ? e.message : '无法取得当前 GPU 调度快照'
    }
  }, 350)
  cleanup(() => { active = false; clearTimeout(timer) })
}, { immediate: true, deep: true })
watch(() => preview.value?.directBindingError, value => emit('bindingError', value ?? ''))
const names: Record<string, string> = {
  LISTED: '官方支持', UNLISTED: '官方矩阵未列出', UNKNOWN: '尚未确认',
  PENDING: '待验收', WAITING: '等待空闲 GPU', RUNNING: '验收中', PASSED: '通过', FAILED: '计算失败', BLOCKED: '验收受阻',
}
function statuses(values?: string[], fallback = '未知') {
  return values?.length ? values.map(value => names[value] ?? value).join('、') : fallback
}
const targetDemand = computed(() => preview.value && props.kind !== 'daemonset'
  ? preview.value.perPod * (props.replicas ?? 1) : null)
const quotaShort = computed(() => {
  if (!preview.value || selected.value?.remaining == null) return false
  return (targetDemand.value ?? preview.value.perPod) > selected.value.remaining
})
</script>

<template>
  <div class="gpu-picker">
    <div class="gpu-fields">
      <label v-if="minimumGb == null">最低单卡显存
        <el-input-number v-model="minimum" aria-label="最低单卡显存 GB" :min="0" :controls="false" placeholder="GB" />
      </label>
      <el-select :model-value="modelValue || undefined" clearable filterable :disabled="disabled" :loading="loading"
                 aria-label="已获批整卡规格" placeholder="选择已获批整卡规格" @change="choose">
        <el-option v-for="o in filtered" :key="o.specId" :value="o.specId"
                   :label="o.product + ' · ' + o.nominalGb + ' GB'" />
      </el-select>
    </div>
    <div v-if="loadError" role="status">{{ loadError }} <el-button link @click="retry++">重试</el-button></div>
    <div v-else-if="scope && !loading && !options.length">当前命名空间暂无可用的获批整卡规格。请核对命名空间额度及 DRA 设备上报情况。</div>
    <div v-if="modelValue && !selected && !loading" role="alert">原规格 {{ modelValue }} 当前无法核验。</div>
    <template v-if="selected">
      <div>{{ selected.specId }} · 配额剩余 {{ selected.remaining ?? '未知' }} / {{ selected.hard }} 张</div>
      <div>官方矩阵：{{ statuses(selected.officialStatuses) }} · 当前配置实测：{{ statuses(selected.validationStatuses, '待验收') }}</div>
    </template>
    <div v-if="previewError" role="status">{{ previewError }}</div>
    <template v-if="preview">
      <div>每个 Pod 申请 {{ preview.perPod }} 张<span v-if="targetDemand !== null"> · 目标总需求 {{ targetDemand }} 张</span></div>
      <div>匹配硬条件 {{ preview.matched }} 个节点 · 单节点最多空闲 {{ preview.maxFree ?? '未知' }} 张 · 可调度 {{ preview.candidates }} 个节点</div>
      <div>快照 {{ preview.observedAt }}</div>
      <div v-if="quotaShort" class="warn">当前所选规格剩余额度不足，新 Pod 可能被配额拒绝。</div>
      <div v-if="preview.directBindingError" class="warn" role="alert">{{ preview.directBindingError }}</div>
      <div v-for="(count, reason) in preview.excluded" :key="reason">{{ reason }}：{{ count }} 个节点</div>
      <div v-for="note in preview.notes" :key="note">{{ note }}</div>
    </template>
  </div>
</template>

<style scoped>
.gpu-picker { display: grid; gap: 5px; line-height: 1.6; }
.gpu-fields, .gpu-fields label { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.gpu-fields .el-input-number { width: 84px; }
.gpu-fields .el-select { width: 260px; max-width: 100%; }
.warn { color: var(--el-color-warning-dark-2); }
</style>

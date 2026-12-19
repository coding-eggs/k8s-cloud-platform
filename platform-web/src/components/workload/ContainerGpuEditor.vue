<script setup lang="ts">
import { computed, inject } from 'vue'
import { ElMessage } from 'element-plus'
import type { ContainerDef } from '@/types/workload'
import type { ApprovedGpuSpec } from '@/api/workloadGpu'
import { workloadGpuKey } from '@/composables/useGpuPicker'
import { gpuKeys, gpuQuantityError, gpuSpecId, podGpuKeys, setContainerGpu } from '@/utils/workloadGpu'
import { needsExtraGpuPod } from '@/utils/gpuRollout'
import GpuSpecPicker from './GpuSpecPicker.vue'

const props = defineProps<{ container: ContainerDef }>()
const context = inject(workloadGpuKey)!
const { form, catalog, demand, error } = context
const key = computed(() => gpuKeys(props.container.resources)[0])
const requiredKey = computed(() => podGpuKeys(form.podTemplate, props.container)[0])
const cards = computed(() => key.value ? props.container.resources?.limits?.[key.value] : undefined)
const quantityError = computed(() => gpuQuantityError(props.container.resources, key.value))

function select(option: ApprovedGpuSpec | null, count?: number) {
  const template = form.podTemplate
  if (!template) return
  try {
    setContainerGpu(template, props.container, option, count)
  } catch (e) {
    ElMessage.warning((e as Error).message)
  }
}
</script>

<template>
  <GpuSpecPicker :model-value="gpuSpecId(key)" :required-key="requiredKey"
                 :replicas="form.replicas" :kind="form.kind" @select="select">
    <template #cards="{ option }">
      <div v-if="key" class="gpu-count">
        <el-input-number :model-value="cards" :min="1" :max="2147483647" :step="1" step-strictly
                         :value-on-clear="1" controls-position="right" aria-label="当前容器 GPU 张数"
                         :disabled="!option" :aria-invalid="!!demand?.error"
                         @update:model-value="(n: number | null | undefined) => { if (option && n != null && n !== cards) select(option, n) }" />
        <span>张</span>
      </div>
    </template>
    <template #hint>
      <div v-if="requiredKey && (!key || catalog.options.value.length > 1)" class="tip">同一 Pod 使用同一种 GPU 规格，各容器可单独设置张数。</div>
      <div v-if="quantityError" class="warn" role="alert">{{ quantityError }}</div>
      <div v-else-if="key && error && !catalog.loading.value && catalog.options.value.some(o => o.resourceKey === key)" class="warn">{{ error }}</div>
      <div v-if="key && !demand?.error && form.kind === 'deployment' && needsExtraGpuPod(form.strategy, form.replicas)"
           class="warn">更新时需为一个新副本预留 GPU 和配额。资源紧张时可在「更新策略」选择「先释放再更新」。</div>
    </template>
  </GpuSpecPicker>
</template>

<style scoped>
.gpu-count { display: inline-flex; align-items: center; gap: 6px; }
.gpu-count .el-input-number { width: 112px; }
.tip { color: var(--text-3); }
.warn { color: var(--el-color-warning-dark-2); }
</style>

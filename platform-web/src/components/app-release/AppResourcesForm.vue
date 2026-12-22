<script setup lang="ts">
/**
 * 资源与命令表单项（服务配置页「资源与命令」页签与灰度对话框共用）：CPU / 内存请求与上限、启动命令与参数、拉取策略。
 * 直接改 form 的字段（调用方的响应式表单对象）；只渲染 el-form-item，外层 el-form 由调用方给。
 * 空值的清理（空串、新加的空命令项）由调用方组装提交时做，见 desiredFormUtil.cleanCommandLists。
 */
import { computed, ref } from 'vue'
import GpuSpecPicker from '@/components/workload/GpuSpecPicker.vue'
import type { ApprovedGpuSpec } from '@/api/workloadGpu'
import { applyGpuPlacement } from '@/utils/workloadGpu'
import type { WorkloadDetail } from '@/types/workload'
import { parseQuantity } from '@/utils/quantity'
import AppQuantityInput from './AppQuantityInput.vue'
import StringListEditor from '@/components/StringListEditor.vue'
import type { AppServiceDesired } from '@/types'
import { gpuCardsProblem } from './desiredFormUtil'

const props = defineProps<{
  form: AppServiceDesired
  disabled?: boolean
  ctx: { tenantId: string; clusterId: string; namespace: string }
  liveSpecId?: string | null
  replicas?: number
}>()

const selected = ref<ApprovedGpuSpec | null>(null)
const gpuDisabled = computed(() => props.disabled || !selected.value || selected.value.specId !== props.form.gpuSpecId)
function selectGpu(id: string) {
  if (id) {
    if (props.form.gpuSpecId !== id) delete props.form.gpuUpdateStrategy
    props.form.gpuSpecId = id
    props.form.gpuCards ??= 1
  } else {
    delete props.form.gpuSpecId
    delete props.form.gpuCards
    delete props.form.gpuUpdateStrategy
  }
}

const gpuPreview = computed(() => {
  const option = selected.value
  const form = props.form
  if (!option || option.specId !== form.gpuSpecId || !form.gpuCards) return {}
  const template: NonNullable<WorkloadDetail['podTemplate']> = {
    spec: {
      containers: [{ name: 'app', image: form.imageRepo + ':' + form.imageTag, resources: {
        limits: { cpu: parseQuantity(form.cpuLimit || '1'), memory: parseQuantity(form.memoryLimit || '1Gi'), [option.resourceKey]: form.gpuCards },
        requests: { cpu: parseQuantity(form.cpuRequest || '100m'), memory: parseQuantity(form.memoryRequest || '128Mi') },
      } }],
      nodeSelector: { ...form.nodeSelector },
      affinity: form.affinity ? JSON.parse(JSON.stringify(form.affinity)) : undefined,
      tolerations: form.tolerations,
    },
  }
  try {
    applyGpuPlacement(template, option)
    return { template }
  } catch (err) {
    return { error: err instanceof Error ? err.message : 'GPU 规格与调度约束冲突' }
  }
})

/** 软校验：请求不能大于上限（K8s 会拒绝，发布时才报就晚了） */
const problem = computed(() => {
  const over = (req?: string | null, lim?: string | null): boolean => {
    const r = parseQuantity(req); const l = parseQuantity(lim)
    return Number.isFinite(r) && Number.isFinite(l) && r > l
  }
  const out: string[] = []
  if (over(props.form.cpuRequest, props.form.cpuLimit)) out.push('CPU 请求大于上限')
  if (over(props.form.memoryRequest, props.form.memoryLimit)) out.push('内存请求大于上限')
  return out.join('；')
})
</script>

<template>
  <el-form-item label="CPU 请求"><AppQuantityInput v-model="form.cpuRequest" kind="cpu" :disabled="disabled" placeholder="如 0.1，留空不设" /></el-form-item>
  <el-form-item label="CPU 上限"><AppQuantityInput v-model="form.cpuLimit" kind="cpu" :disabled="disabled" placeholder="如 1，留空不设" /></el-form-item>
  <el-form-item label="内存请求"><AppQuantityInput v-model="form.memoryRequest" kind="memory" :disabled="disabled" placeholder="如 128，留空不设" /></el-form-item>
  <el-form-item label="内存上限">
    <AppQuantityInput v-model="form.memoryLimit" kind="memory" :disabled="disabled" placeholder="如 512，留空不设" />
    <div v-if="problem" class="app-resf__err">{{ problem }}</div>
  </el-form-item>
  <el-form-item label="GPU 整卡规格">
    <GpuSpecPicker :model-value="form.gpuSpecId" :live-spec-id="liveSpecId"
                   :disabled="disabled" :tenant-id="ctx.tenantId"
                   :cluster-id="ctx.clusterId" :namespace="ctx.namespace" :pod-template="gpuPreview.template"
                   :kind="form.persistenceEnabled ? 'statefulset' : 'deployment'" :replicas="replicas ?? form.replicas ?? 1"
                   @update:model-value="selectGpu" @resolved="selected = $event" />
    <div v-if="gpuPreview.error" class="app-resf__err">{{ gpuPreview.error }}</div>
  </el-form-item>
  <el-form-item v-if="form.gpuSpecId" label="每副本 GPU 张数">
    <el-input-number v-model="form.gpuCards" class="app-resf__number" :step="1" :disabled="gpuDisabled" />
    <span class="app-resf__unit">张</span>
    <div v-if="gpuCardsProblem(form)" class="app-resf__err">{{ gpuCardsProblem(form) }}</div>
  </el-form-item>
  <el-form-item v-if="form.gpuSpecId && !form.persistenceEnabled" label="GPU 更新策略">
    <div>
      <el-radio-group :model-value="form.gpuUpdateStrategy ?? 'RollingUpdate'" :disabled="gpuDisabled"
                      @change="(value: string | number | boolean) => form.gpuUpdateStrategy = value === 'ReleaseFirst' ? 'ReleaseFirst' : 'RollingUpdate'">
        <el-radio value="RollingUpdate">默认滚动更新</el-radio>
        <el-radio value="ReleaseFirst">先释放再更新</el-radio>
      </el-radio-group>
      <div v-if="form.gpuUpdateStrategy === 'ReleaseFirst'" class="app-resf__err" role="alert">
        先停止一个旧副本，释放 GPU 后再启动新副本。只有一个副本时会短暂停服。灰度版本仍需额外的 GPU 和配额。
      </div>
      <div v-else>单副本滚动更新需要额外的 GPU 和配额。只有一张卡时，可选择「先释放再更新」。</div>
    </div>
  </el-form-item>
  <el-form-item label="启动命令"><StringListEditor v-model="form.command" :disabled="disabled" placeholder="一个参数，如 sh；留空则用镜像默认" /></el-form-item>
  <el-form-item label="启动参数"><StringListEditor v-model="form.args" :disabled="disabled" placeholder="一个参数，如 -c" /></el-form-item>
  <el-form-item label="拉取策略">
    <el-select v-model="form.imagePullPolicy" clearable placeholder="跟随默认" style="width: 200px" :disabled="disabled">
      <el-option label="Always" value="Always" />
      <el-option label="IfNotPresent" value="IfNotPresent" />
      <el-option label="Never" value="Never" />
    </el-select>
  </el-form-item>
</template>

<style scoped>
.app-resf__number { width: 180px; }
.app-resf__unit { margin-left: 8px; color: var(--el-text-color-regular); font-size: 13px; }
.app-resf__err { width: 100%; margin-top: 6px; color: var(--el-color-danger); font-size: 12px; }
</style>

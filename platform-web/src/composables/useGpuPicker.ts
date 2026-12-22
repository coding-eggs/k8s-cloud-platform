import { computed, ref, type ComputedRef, type InjectionKey, watch } from 'vue'
import { approvedGpuOptions, gpuSchedulingPreview } from '@/api/workloadGpu'
import type { ApprovedGpuSpec, GpuScope, PodTemplate, SchedulingPreview } from '@/api/workloadGpu'
import type { workloadGpuDemand } from '@/utils/workloadGpu'
import type { WorkloadDetail } from '@/types/workload'

type Context = { [K in keyof GpuScope]?: string | null }

export function useGpuOptions(context: Context) {
  const options = ref<ApprovedGpuSpec[]>([])
  const warnings = ref<string[]>([])
  const loading = ref(false)
  const loadError = ref('')
  const scope = computed(() => context.tenantId && context.clusterId && context.namespace
    ? { tenantId: context.tenantId, clusterId: context.clusterId, namespace: context.namespace } : null)
  const retry = ref(0)
  watch([scope, retry], async ([current], _, cleanup) => {
    let active = true
    cleanup(() => { active = false })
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
  }, { immediate: true, flush: 'sync' })
  return { scope, options, warnings, loading, loadError, retry }
}

export function useGpuPreview(scope: ComputedRef<GpuScope | null>, getTemplate: () => PodTemplate | null | undefined) {
  const preview = ref<SchedulingPreview | null>(null)
  const previewError = ref('')
  watch([scope, getTemplate], ([current, template], _, cleanup) => {
    preview.value = null
    previewError.value = ''
    if (!current || !template) return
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
  return { preview, previewError }
}

// 同一工作负载的所有容器共用一次规格查询和一次 Pod 级调度预览。应用发布独立使用选择器。
export const workloadGpuKey: InjectionKey<{
  form: WorkloadDetail
  catalog: ReturnType<typeof useGpuOptions>
  scheduling: ReturnType<typeof useGpuPreview>
  demand: ComputedRef<ReturnType<typeof workloadGpuDemand>>
  error: ComputedRef<string>
}> = Symbol('workloadGpu')

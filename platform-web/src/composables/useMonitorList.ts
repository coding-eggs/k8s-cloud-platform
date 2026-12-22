import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useResourceContext } from '@/stores/context'
import { useClusterComponents } from '@/composables/useClusterComponents'

type Scope = { tenantId: string; clusterId: string; namespace: string }

/** Operator 不可用时不自动请求可能缺失的 CRD，保留手动查看和清理已有对象的入口。 */
export function useMonitorList<T>(read: (scope: Scope) => Promise<T[]>) {
  const { state, ready, currentTenant, currentCluster, load } = useResourceContext()
  const components = useClusterComponents(computed(() => state.clusterId))
  const operatorAvailable = computed(() => components.available('servicemonitor'))
  const operatorReason = computed(() => components.unavailableReason('servicemonitor'))
  const list = shallowRef<T[]>([])
  const loading = ref(false)
  const ctxParams = computed(() => ({
    tenantId: state.tenantId!, clusterId: state.clusterId!, namespace: state.namespace!,
  }))
  const contextDesc = computed(() => ready.value
    ? `${currentTenant.value?.name ?? ''} · ${currentCluster.value?.clusterName ?? ''} / ${state.namespace}`
    : '请在顶栏选择租户 / 集群 / 命名空间')

  let generation = 0
  async function refresh() {
    if (!ready.value) return
    const request = ++generation
    loading.value = true
    try {
      const items = await read(ctxParams.value)
      if (request === generation) list.value = items ?? []
    } catch {
      if (request === generation) list.value = []
    } finally {
      if (request === generation) loading.value = false
    }
  }

  onMounted(() => { void load() })
  watch([ctxParams, ready, operatorAvailable], () => {
    generation++
    list.value = []
    loading.value = false
    if (ready.value && operatorAvailable.value) void refresh()
  }, { immediate: true })

  return { state, ready, components, operatorAvailable, operatorReason, ctxParams, contextDesc, list, loading, refresh }
}

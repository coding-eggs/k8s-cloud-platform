import { computed, ref, watch } from 'vue'
import type { gatewayApi } from '@/api'
import type { WaypointRef } from '@/types'
import { canHandleService, isWaypointGateway, toWaypointRef } from '../utils/waypoint.ts'

type Scope = { tenantId?: string | null; clusterId?: string | null; namespace?: string | null }

/** Service 和应用设置共享服务流量候选。上下文切换或失去权限后，旧请求不能恢复候选。 */
export function useServiceWaypoints(scope: Scope, enabled: () => boolean, list: typeof gatewayApi.list) {
  const waypointOptions = ref<WaypointRef[]>([])
  const waypointLoaded = ref(false)
  const waypointFailed = ref(false)
  watch([() => scope.tenantId, () => scope.clusterId, () => scope.namespace, enabled],
    async ([tenantId, clusterId, namespace, allowed], _, onCleanup) => {
      let current = true
      onCleanup(() => { current = false })
      waypointOptions.value = []
      waypointLoaded.value = false
      waypointFailed.value = false
      if (!allowed || !tenantId || !clusterId || !namespace) return
      try {
        const gateways = await list({ tenantId, clusterId, namespace })
        if (!current) return
        waypointOptions.value = gateways.filter(isWaypointGateway).map(toWaypointRef)
          .sort((a, b) => a.name.localeCompare(b.name))
        waypointLoaded.value = true
      } catch {
        if (current) waypointFailed.value = true
      }
    }, { immediate: true })
  const waypointUsable = computed(() => waypointOptions.value.filter(r => canHandleService(r.waypointFor)))
  return { waypointOptions, waypointUsable, waypointLoaded, waypointFailed }
}

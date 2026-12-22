import { computed, type Ref } from 'vue'
import { useClusterCapability } from '@/composables/useClusterCapability'

/** 展示和提交都按同一集群的组件旗标判断，不用残留的 API group 推断 Istio 可用。 */
export function useMeshStatus(clusterId: Ref<string | null | undefined>) {
  const cap = useClusterCapability(clusterId)
  const comp = cap.components
  const gatewayApiVersions = computed(() => cap.cap.value['gateway.networking.k8s.io'] ?? [])
  const hasGatewayApi = computed(() => gatewayApiVersions.value.length > 0)
  const hasIstio = computed(() => comp.available('service-mesh'))
  const istioAmbient = computed(() => comp.available('ambient-mesh'))
  const gatewayApiReason = computed(() => {
    if (!clusterId.value) return '未选择集群'
    if (cap.loading.value) return '正在检查 Gateway API…'
    if (!cap.probed.value) return '暂时无法获取 Gateway API 状态，请重新探测'
    return hasGatewayApi.value ? '' : '未探测到 Gateway API，请检查安装状态并刷新集群能力'
  })
  const routeReason = computed(() => comp.unavailableReason('routes') || gatewayApiReason.value)
  const waypointReason = computed(() => comp.unavailableReason('ambient-mesh') || gatewayApiReason.value)
  const tracingReason = computed(() => waypointReason.value || comp.unavailableReason('otel-collection'))

  return {
    canRefresh: cap.canRefresh, gatewayApiVersions, hasGatewayApi, hasIstio, istioAmbient,
    ambientKnown: comp.probed, probed: cap.probed, refresh: cap.refresh,
    gatewayApiReason, routeReason, waypointReason, tracingReason,
  }
}

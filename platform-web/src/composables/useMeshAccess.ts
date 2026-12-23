import { computed, type Ref } from 'vue'
import type { createClusterComponentState } from './clusterComponentState'

type MeshComponents = Pick<ReturnType<typeof createClusterComponentState>, 'unavailableReason' | 'warning' | 'notice'>

function combineWarnings(...warnings: string[]) {
  // flags 以全角分号拼接组件共用提示和各功能的独立提示。
  return [...new Set(warnings.flatMap(w => w.split('；')).filter(Boolean))].join(' ')
}

/** Gateway API 是所有控制器的前提。只有依赖 Istio 的资源才显示它的限制或降级提示。 */
export function useMeshAccess(comp: MeshComponents, gatewayApiReason: Ref<string>) {
  const routeReason = computed(() => gatewayApiReason.value || comp.unavailableReason('routes'))
  const waypointReason = computed(() => gatewayApiReason.value || comp.unavailableReason('ambient-mesh'))
  const tracingReason = computed(() => waypointReason.value || comp.unavailableReason('otel-collection'))
  const routeWarning = computed(() => routeReason.value ? '' : comp.warning('routes'))
  const ambientWarning = computed(() => comp.warning('ambient-mesh'))
  const ambientNotice = computed(() => comp.notice('ambient-mesh'))
  const gatewayWarning = computed(() => combineWarnings(routeWarning.value,
    waypointReason.value ? '' : ambientWarning.value))
  // Waypoint 的提示已在页头展示，追踪开关旁只需补充采集端的提示。
  const tracingWarning = computed(() => {
    if (tracingReason.value) return ''
    const warning = comp.warning('otel-collection')
    return warning === ambientWarning.value ? '' : warning
  })

  function controllerAccess(external: boolean, waypoint = false) {
    if (waypoint) return { reason: waypointReason.value, notice: waypointReason.value || ambientWarning.value }
    if (external) return { reason: gatewayApiReason.value, notice: gatewayApiReason.value }
    return { reason: routeReason.value, notice: routeReason.value || routeWarning.value }
  }
  return {
    routeReason, waypointReason, tracingReason, routeWarning, ambientWarning, ambientNotice,
    gatewayWarning, tracingWarning, controllerAccess,
  }
}

/** 网格与监控都可用时保持自动刷新。组件降级只影响提示。 */
export function useMeshCollection(comp: MeshComponents) {
  const collectionIssue = computed(() => comp.unavailableReason('service-mesh') || comp.unavailableReason('metrics-charts'))
  const collectionNotice = computed(() => collectionIssue.value
    || combineWarnings(comp.warning('service-mesh'), comp.warning('metrics-charts')))
  return { collectionIssue, collectionNotice }
}

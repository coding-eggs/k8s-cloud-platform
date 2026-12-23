import { computed, ref, watch, type Ref } from 'vue'
import { gatewayApi, meshApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { useMeshStatus } from '@/composables/useMeshStatus'
import { useGatewayClassQuery } from '@/composables/useGatewayClassQuery'
import { isWaypointClassName } from '@/utils/waypoint'
import type { K8sRouteParentRef } from '@/types'
import type { RouteCtx } from '@/utils/routeKinds'

export function externalController(controller?: string | null): boolean {
  return !!controller?.includes('/') && !controller.trim().startsWith('istio.io/')
}

/** 仅明确由其他控制器管理的 Gateway 及本命名空间对应路由可以独立于 Istio。 */
export function useGatewayAccess(clusterId: Ref<string | null | undefined>, options: {
  routeScope?: Ref<RouteCtx>
  loadClasses?: boolean
} = {}) {
  const mesh = useMeshStatus(clusterId)
  const perm = usePermission()
  // 控制器候选是集群级数据，切换命名空间时只重查父网关。
  const needClasses = computed(() => mesh.hasGatewayApi.value && (
    !!options.loadClasses || !!mesh.routeReason.value || (!!options.routeScope && !!mesh.routeWarning.value)
  ))
  const classes = useGatewayClassQuery(clusterId, needClasses, meshApi.gatewayClassRefs)
  const classOptions = computed(() => classes.data.value ?? [])
  const classLoading = computed(() => classes.state.value === 'loading')
  const externalParents = ref(new Set<string>())
  const externalClasses = computed(() => new Set(classOptions.value
    .filter(row => externalController(row.controllerName)).map(row => row.name)))
  const isExternal = (name?: string | null) =>
    !!name && !isWaypointClassName(name) && externalClasses.value.has(name)

  watch([externalClasses, () => options.routeScope?.value],
    async ([controllers, scope], _, onCleanup) => {
      externalParents.value = new Set()
      if (!scope || scope.clusterId !== clusterId.value || !scope.tenantId || !scope.namespace
        || !controllers.size || !perm.has(apiCodes.gatewayList)) return
      let active = true
      onCleanup(() => { active = false })
      try {
        const gateways = await gatewayApi.list(scope)
        if (active) externalParents.value = new Set(gateways.filter(g => isExternal(g.gatewayClassName)).map(g => g.name))
      } catch {
        // 无法核实其他控制器时保留原有门禁，平台网关仍可按正常能力提交。
      }
    }, { immediate: true })

  const gatewayAccess = (name?: string | null) =>
    mesh.controllerAccess(isExternal(name), isWaypointClassName(name))
  const routeAccess = (refs?: K8sRouteParentRef[] | null) => {
    const ns = options.routeScope?.value.namespace
    const external = !!refs?.length && refs.every(p => (!p.kind || p.kind === 'Gateway')
      && (p.group == null || p.group === 'gateway.networking.k8s.io')
      && (!p.namespace || p.namespace === ns) && !!p.name && externalParents.value.has(p.name))
    return mesh.controllerAccess(external)
  }
  const canCreate = computed(() => !mesh.routeReason.value || (mesh.hasGatewayApi.value
    && (options.routeScope ? externalParents.value.size > 0 : externalClasses.value.size > 0)))
  return { mesh, classOptions, classLoading, canCreate, gatewayAccess, routeAccess }
}

import { computed, ref, watch, type Ref } from 'vue'
import { gatewayApi, meshApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { useMeshStatus } from '@/composables/useMeshStatus'
import { isWaypointClassName } from '@/utils/waypoint'
import type { K8sGatewayClass, K8sRouteParentRef } from '@/types'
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
  const classOptions = ref<K8sGatewayClass[]>([])
  const classLoading = ref(false)
  const externalParents = ref(new Set<string>())
  const externalClasses = computed(() => new Set(classOptions.value
    .filter(row => externalController(row.controllerName)).map(row => row.name)))
  const isExternal = (name?: string | null) =>
    !!name && !isWaypointClassName(name) && externalClasses.value.has(name)

  // 仅在需要区分控制器时查询，避免向其他控制器的路由编辑器显示 Istio 的降级提示。
  const checkController = computed(() => !!mesh.routeReason.value || (!!options.routeScope && !!mesh.routeWarning.value))
  watch([clusterId, mesh.hasGatewayApi, checkController, () => options.routeScope?.value],
    async ([id, hasApi, check, scope], _, onCleanup) => {
      let active = true
      onCleanup(() => { active = false })
      classOptions.value = []
      externalParents.value = new Set()
      classLoading.value = false
      if (!id || !hasApi || (!check && !options.loadClasses)) return
      classLoading.value = true
      try {
        const classes = await meshApi.gatewayClassRefs(id)
        if (!active) return
        classOptions.value = classes ?? []
        if (!scope || scope.clusterId !== id || !scope.tenantId || !scope.namespace
          || !externalClasses.value.size || !perm.has(apiCodes.gatewayList)) return
        const gateways = await gatewayApi.list(scope)
        if (active) externalParents.value = new Set(gateways.filter(g => isExternal(g.gatewayClassName)).map(g => g.name))
      } catch {
        // 无法核实其他控制器时保留原有门禁，平台网关仍可按正常能力提交。
      } finally {
        if (active) classLoading.value = false
      }
    }, { immediate: true, flush: 'sync' })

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

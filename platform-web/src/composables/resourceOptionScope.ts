import { effectScope, onScopeDispose, reactive, watch, type EffectScope } from 'vue'
import { apiCodes } from '../apiCodes.ts'
import type { storageClassApi } from '@/api'
import type { usePermission } from '@/stores/permission'

type Target = Parameters<typeof storageClassApi.options>[0]
type Permission = Pick<ReturnType<typeof usePermission>, 'ready' | 'permissions' | 'currentTenant' | 'has'>
type Names = Record<'configMaps' | 'secrets' | 'keySecrets' | 'fileSecrets' | 'pvcs' | 'storageClasses' | 'namespaces', string[]>

export function canReadOptions(target: Target, perm: Permission): boolean {
  return perm.ready && (!perm.currentTenant || perm.currentTenant.tenantId === target.tenantId)
}

/** 复制应用时传目标应用的空间，不能用当前工作负载的全局上下文代替。 */
export async function storageClassNames(target: Target, perm: Permission, api: Pick<typeof storageClassApi, 'options' | 'list'>) {
  if (!canReadOptions(target, perm)) return []
  if (!perm.currentTenant && perm.has(apiCodes.clusterManage)) {
    const rows = await api.list({ tenantId: target.tenantId, clusterId: target.clusterId })
    return rows.map(row => row.name)
  }
  return perm.has(apiCodes.pvcList) ? api.options(target) : []
}

function empty(): Names {
  return { configMaps: [], secrets: [], keySecrets: [], fileSecrets: [], pvcs: [], storageClasses: [], namespaces: [] }
}

/** 多个编辑器共享一次取数。监听独立于首个组件，在最后一个编辑器销毁时释放。 */
export function createResourceOptions(
  target: () => Target | null,
  perm: Permission,
  load: (target: Target) => Promise<Partial<Names>>,
) {
  const options = reactive({ ...empty(), loading: false })
  let scope: EffectScope | undefined
  let subscribers = 0
  let generation = 0

  function clear() {
    ++generation
    Object.assign(options, empty(), { loading: false })
  }
  async function reload() {
    clear()
    const ctx = target()
    if (!ctx || !canReadOptions(ctx, perm)) return
    const request = generation
    options.loading = true
    // 切换上下文会在同一轮依次更新租户、集群和空间。同步清空，但只为最终选择发请求。
    await Promise.resolve()
    if (request !== generation) return
    try {
      const result = await load(ctx)
      if (request === generation) Object.assign(options, result)
    } finally {
      if (request === generation) options.loading = false
    }
  }
  return function useResourceOptions() {
    if (!scope) {
      scope = effectScope(true)
      scope.run(() => watch(
        [target, () => perm.ready, () => perm.currentTenant?.tenantId, () => perm.permissions],
        reload, { immediate: true, flush: 'sync' },
      ))
    }
    ++subscribers
    onScopeDispose(() => {
      if (--subscribers !== 0) return
      scope?.stop()
      scope = undefined
      clear()
    })
    return { options, reload }
  }
}

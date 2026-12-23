import { configMapApi, namespaceApi, pvcApi, secretApi, storageClassApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { useResourceContext } from '@/stores/context'
import { usePermission } from '@/stores/permission'
import { createResourceOptions, storageClassOptions } from './resourceOptionScope'
export { storageProblem, storageWarning } from './resourceOptionScope'

const { state, ready } = useResourceContext()
const perm = usePermission()

/** 候选按权限加载。某一项失败时，其余下拉仍可使用，也允许手动填写。 */
function names<T extends { name?: string | null }>(p: Promise<T[]>): Promise<string[]> {
  return p.then(arr => arr.map(x => x.name ?? '').filter(Boolean)).catch(() => [])
}

export const useResourceOptions = createResourceOptions(
  () => ready.value ? { tenantId: state.tenantId!, clusterId: state.clusterId!, namespace: state.namespace! } : null,
  perm,
  async ctx => {
    const [configMaps, secs, pvcs, storageClasses, namespaces] = await Promise.all([
      perm.has(apiCodes.configmapList) ? names(configMapApi.list(ctx)) : [],
      perm.has(apiCodes.secretList) ? secretApi.list(ctx).catch(() => []) : [],
      perm.has(apiCodes.pvcList) ? names(pvcApi.list(ctx)) : [],
      storageClassOptions(ctx, perm, storageClassApi),
      perm.has(apiCodes.allocationList) ? names(namespaceApi.list(ctx.clusterId)) : [],
    ])
    return {
      configMaps, pvcs, ...storageClasses, namespaces,
      secrets: secs.filter(s => s.purpose === 'GENERAL').map(s => s.name),
      keySecrets: secs.filter(s => s.purpose === 'GENERAL' || s.purpose === 'DEPENDENCY').map(s => s.name),
      fileSecrets: secs.filter(s => s.purpose === 'GENERAL' || s.purpose === 'TLS').map(s => s.name),
    }
  },
)

import { effectScope, onScopeDispose, reactive, watch, type EffectScope } from 'vue'
import { apiCodes } from '../apiCodes.ts'
import type { secretApi, storageClassApi } from '@/api'
import type { usePermission } from '@/stores/permission'
import { canUseSecret } from '../utils/secretUsage.ts'

type Target = Parameters<typeof storageClassApi.options>[0]
type Permission = Pick<ReturnType<typeof usePermission>, 'ready' | 'permissions' | 'currentTenant' | 'has'>
interface StorageOptions {
  storageClasses: string[]
  storageErrors: Record<string, string>
  storageWarnings: Record<string, string>
  storageDefault: string
  storageError: string
}
type Names = Record<'configMaps' | 'secrets' | 'keySecrets' | 'fileSecrets' | 'pullSecrets' | 'pvcs' | 'namespaces', string[]> & StorageOptions

export function canReadOptions(target: Target, perm: Permission): boolean {
  return perm.ready && (!perm.currentTenant || perm.currentTenant.tenantId === target.tenantId)
}

/** 复制应用时传目标应用的空间，不能用当前工作负载的全局上下文代替。 */
export async function storageClassOptions(target: Target, perm: Permission,
  api: Pick<typeof storageClassApi, 'availability' | 'list'>): Promise<StorageOptions> {
  const result: StorageOptions = { storageClasses: [], storageErrors: Object.create(null), storageWarnings: Object.create(null),
    storageDefault: '', storageError: '' }
  const admin = !perm.currentTenant && perm.has(apiCodes.clusterManage)
  if (!canReadOptions(target, perm) || (!admin && !perm.has(apiCodes.pvcList))) {
    result.storageError = '当前身份无权读取存储类状态，无法新建存储卷'
    return result
  }
  try {
    const rows = admin ? await api.list({ tenantId: target.tenantId, clusterId: target.clusterId }) : await api.availability(target)
    for (const row of rows) {
      result.storageClasses.push(row.name)
      if (row.isDefault) result.storageDefault = row.name
      if (row.unavailableReason) {
        result.storageErrors[row.name] = row.unavailableReason
        if (row.isDefault) result.storageErrors[''] = '默认存储类 ' + row.name + ' 不可用，' + row.unavailableReason
      } else if (row.warning) {
        result.storageWarnings[row.name] = row.warning
      }
    }
  } catch {
    result.storageError = '暂时无法获取存储类状态，请刷新重试'
  }
  return result
}

export function storageProblem(options: StorageOptions & { loading: boolean }, name?: string | null): string {
  if (options.loading) return '正在检查存储类及驱动状态…'
  const key = name?.trim() ?? ''
  return options.storageError || options.storageErrors[key] ||
    (key && !options.storageClasses.includes(key) ? '未找到存储类 ' + key + '，请刷新后重新选择' : '')
}

/** 仅在当前存储类仍可使用时显示降级说明。选默认类时也要显示实际驱动的提示。 */
export function storageWarning(options: StorageOptions & { loading: boolean }, name?: string | null): string {
  if (storageProblem(options, name)) return ''
  const key = name?.trim() || options.storageDefault
  const warning = options.storageWarnings[key]
  return warning && !name?.trim() ? '默认存储类 ' + key + '，' + warning : warning || ''
}

function empty(): Names {
  return { configMaps: [], secrets: [], keySecrets: [], fileSecrets: [], pullSecrets: [], pvcs: [], storageClasses: [], namespaces: [],
    storageErrors: Object.create(null), storageWarnings: Object.create(null),
    storageDefault: '', storageError: '暂时无法获取存储类状态，请刷新重试' }
}

/** 多个编辑器共享一次取数。监听独立于首个组件，在最后一个编辑器销毁时释放。 */
export function createResourceOptions(
  target: () => Target | null,
  perm: Permission,
  load: (target: Target) => Promise<Partial<Names>>,
  getSecret?: typeof secretApi.get,
) {
  const options = reactive({ ...empty(), loading: false })
  const envSecretKeys = reactive(new Map<string, string[]>())
  const fileSecretKeys = reactive(new Map<string, string[]>())
  let scope: EffectScope | undefined
  let subscribers = 0
  let generation = 0

  function clear() {
    ++generation
    envSecretKeys.clear()
    fileSecretKeys.clear()
    Object.assign(options, empty(), { loading: false })
  }
  /** 依赖 Secret 可能含运维专用键，仍由用户按依赖约定手填。 */
  function canListEnvKeys(name: string) {
    return perm.has(apiCodes.secretGet) && options.secrets.includes(name)
  }
  /** 在需要选择键时再加载详情。按当前用途复核，切换空间或撤权后丢弃旧请求。 */
  async function loadSecretKeys(name: string, use: 'env' | 'file') {
    const ctx = target()
    if (!ctx || !getSecret || !name || name.startsWith('@copy-') || !canReadOptions(ctx, perm)) return
    if (!perm.has(apiCodes.secretGet) || (use === 'env' && !canListEnvKeys(name))) return
    const cache = use === 'env' ? envSecretKeys : fileSecretKeys
    if (cache.has(name)) return
    const request = generation
    try {
      const item = await getSecret(name, ctx)
      if (generation === request && perm.has(apiCodes.secretGet) && canUseSecret(item, use)) {
        cache.set(name, item.keys ?? [])
      }
    } catch { /* 详情暂时不可用时仍可手填，下次聚焦时重试。 */ }
  }
  const loadEnvSecretKeys = (name: string) => loadSecretKeys(name, 'env')
  const loadFileSecretKeys = (name: string) => loadSecretKeys(name, 'file')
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
    return { options, reload, envSecretKeys, canListEnvKeys, loadEnvSecretKeys, fileSecretKeys, loadFileSecretKeys }
  }
}

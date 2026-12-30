/**
 * 应用所在命名空间的 Secret 候选（名 + 键），给环境变量的 Secret 行和外部依赖的 Secret 登记用。
 *
 * - 外部依赖和环境变量都按键注入，按需加载键名，没有详情权限时仍可手填。
 * - 没有 tenant:secret:list 就不发请求（候选是锦上添花，下拉都允许手填）。
 * - 失败只置空，不阻塞编辑。
 */
import { ref, watch, type Ref } from 'vue'
import { secretApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { canUseSecret } from '@/utils/secretUsage'

export interface SecretCtx { tenantId?: string; clusterId: string; namespace: string }
export interface SecretOption { name: string; type: string; keyCount: number; keys: string[] }

export function useNamespaceSecrets(ctx: Ref<SecretCtx>) {
  const perm = usePermission()
  const options = ref<SecretOption[]>([])
  const loading = ref(false)
  const canList = (): boolean => perm.ready && perm.has(apiCodes.secretList)
    && (!perm.currentTenant || perm.currentTenant.tenantId === ctx.value.tenantId)
  let generation = 0
  // 切换租户或命名空间时，同名 Secret 的候选和键名不可沿用。
  watch([() => ctx.value.tenantId, () => ctx.value.clusterId, () => ctx.value.namespace, canList], () => {
    ++generation
    options.value = []
    loading.value = false
  }, { flush: 'sync' })

  async function reload(): Promise<void> {
    const c = ctx.value
    if (!c.clusterId || !c.namespace || !canList()) {
      options.value = []
      return
    }
    const request = ++generation
    loading.value = true
    try {
      const list = await secretApi.list({ tenantId: c.tenantId ?? '', clusterId: c.clusterId, namespace: c.namespace })
      if (request !== generation) return
      options.value = (list ?? [])
        .filter(s => canUseSecret(s, 'env'))
        .map(s => ({ name: s.name, type: s.type, keyCount: s.keyCount ?? 0, keys: [] }))
        .sort((a, b) => a.name.localeCompare(b.name))
    } catch {
      if (request === generation) options.value = []
    } finally {
      if (request === generation) loading.value = false
    }
  }

  async function loadKeys(name?: string | null): Promise<string[]> {
    const row = options.value.find(s => s.name === name)
    if (!row || !perm.has(apiCodes.secretGet)) return []
    if (row.keys.length) return row.keys
    const c = ctx.value
    try {
      const item = await secretApi.get(row.name, { ...c, tenantId: c.tenantId ?? '' })
      if (!options.value.includes(row) || !perm.has(apiCodes.secretGet) || !canUseSecret(item, 'env')) return []
      row.keys = item.keys ?? []
      return row.keys
    } catch { return [] }
  }

  function keysOf(name?: string | null): string[] {
    if (!perm.has(apiCodes.secretGet)) return []
    return options.value.find((o) => o.name === name)?.keys ?? []
  }

  return { options, loading, reload, loadKeys, keysOf, canList }
}

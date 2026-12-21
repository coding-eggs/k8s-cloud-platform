/**
 * 应用所在命名空间的 Secret 候选（名 + 键），给环境变量的 Secret 行和外部依赖的 Secret 登记用。
 *
 * - 列表只取可引用的普通凭据。按需加载键名，不能查看详情时仍可手填。
 * - 没有 tenant:secret:list 就不发请求（候选是锦上添花，下拉都允许手填）。
 * - 失败只置空，不阻塞编辑。
 */
import { ref, type Ref } from 'vue'
import { secretApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'

export interface SecretCtx { tenantId?: string; clusterId: string; namespace: string }
export interface SecretOption { name: string; type: string; keyCount: number; keys: string[] }

export function useNamespaceSecrets(ctx: Ref<SecretCtx>) {
  const perm = usePermission()
  const options = ref<SecretOption[]>([])
  const loading = ref(false)
  const canList = (): boolean => perm.has(apiCodes.secretList)

  async function reload(): Promise<void> {
    const c = ctx.value
    if (!c.clusterId || !c.namespace || !canList()) {
      options.value = []
      return
    }
    const key = `${c.tenantId}|${c.clusterId}|${c.namespace}`
    loading.value = true
    try {
      const list = await secretApi.list({ tenantId: c.tenantId ?? '', clusterId: c.clusterId, namespace: c.namespace })
      const cur = ctx.value
      if (key !== `${cur.tenantId}|${cur.clusterId}|${cur.namespace}`) return
      options.value = (list ?? [])
        .filter(s => s.purpose === 'GENERAL')
        .map(s => ({ name: s.name, type: s.type, keyCount: s.keyCount ?? 0, keys: [] }))
        .sort((a, b) => a.name.localeCompare(b.name))
    } catch {
      options.value = []
    } finally {
      loading.value = false
    }
  }

  async function loadKeys(name?: string | null): Promise<string[]> {
    const row = options.value.find(s => s.name === name)
    if (!row || !perm.has(apiCodes.secretGet)) return []
    if (row.keys.length) return row.keys
    const c = ctx.value
    try {
      const item = await secretApi.get(row.name, { ...c, tenantId: c.tenantId ?? '' })
      if (!options.value.includes(row) || item.purpose !== 'GENERAL') return []
      row.keys = item.keys ?? []
      return row.keys
    } catch { return [] }
  }

  function keysOf(name?: string | null): string[] {
    return options.value.find((o) => o.name === name)?.keys ?? []
  }

  return { options, loading, reload, loadKeys, keysOf, canList }
}

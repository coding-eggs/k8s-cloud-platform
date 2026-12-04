import type { AppCopyItem, AppCopyRequest, ApplicationTarget } from '../../types'

export const targetKey = (target: Pick<ApplicationTarget, 'clusterId' | 'namespace'>) => `${target.clusterId}/${target.namespace}`

export const isCopyDependency = (item: AppCopyItem) => item.kind === 'DEPENDENCY' || item.kind === 'EXTERNAL'

export function copyChecklistRows(items: AppCopyItem[]) {
  const groups = new Map<string, { item: AppCopyItem; locations: string[]; required: boolean }>()
  for (const item of items) {
    const key = isCopyDependency(item) ? JSON.stringify([item.kind, item.logicalName])
      : JSON.stringify([item.serviceKey, item.path, item.kind, item.slotId])
    const group = groups.get(key) ?? { item, locations: [], required: false }
    const where = item.serviceKey === '@app' ? '应用' : item.serviceKey || '应用'
    const location = `${where} · ${item.path}`
    if (!group.locations.includes(location)) group.locations.push(location)
    group.required ||= item.required
    groups.set(key, group)
  }
  return Array.from(groups.values()).sort((a, b) => Number(b.required) - Number(a.required))
}

export function copyConfigSection(path: string) {
  if (path.startsWith('env[')) return 'env'
  if (path.startsWith('configFiles[')) return 'files'
  if (path.startsWith('volumes[')) return 'volumes'
  if (/^(nodeSelector|tolerations|affinity)/.test(path)) return 'scheduling'
  if (path.startsWith('otel')) return 'observability'
  if (path.startsWith('metrics')) return 'advanced'
  return 'basic'
}

export function copyBlockedReason(permitted: boolean, status: string, releaseNo: number, canary: boolean, running: boolean) {
  if (!permitted) return '复制需要应用读取和创建权限'
  if (status === 'OFFLINE') return '应用已下线，请重新上线后复制'
  if (!releaseNo) return '应用尚未发布，请先发布一个线上版本'
  if (canary) return '服务正在灰度，请在灰度结束后复制'
  if (running || status === 'DEPLOYING') return '发布执行中，请在结束后核对线上版本'
  if (status === 'FAILED') return '上次发布失败，请恢复稳定的线上版本后再复制'
  if (status === 'INTERRUPTED') return '上次发布已中断，请恢复稳定的线上版本后再复制'
  if (status !== 'READY') return '等待应用进入稳定的线上状态'
  return ''
}

type CopyInput = {
  appId: string; tenantId?: string; releaseNo: number; name: string; target: ApplicationTarget
}
type CopyStore = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>
const pendingKey = (appId: string, tenantId?: string) => 'application.copy.pending.' + JSON.stringify([tenantId, appId])

export function pendingCopy(appId: string, tenantId: string | undefined, store: CopyStore): AppCopyRequest | undefined {
  const key = pendingKey(appId, tenantId)
  const raw = store.getItem(key)
  if (!raw) return
  try {
    const p = JSON.parse(raw) as AppCopyRequest
    if (p.appId === appId && p.tenantId === tenantId && typeof p.requestId === 'string' && Number.isInteger(p.releaseNo)
        && p.name && p.targetClusterId && p.targetNamespace) return p
  } catch { /* ignore an incomplete session record */ }
  store.removeItem(key)
}

export function matchesCopy(p: AppCopyRequest, input: CopyInput) {
  return p.appId === input.appId && p.tenantId === input.tenantId && p.releaseNo === input.releaseNo
    && p.targetClusterId === input.target.clusterId && p.targetNamespace === input.target.namespace && p.name === input.name.trim()
}

export function copyRequest(input: CopyInput, store: CopyStore) {
  const { appId, tenantId, releaseNo, name, target } = input
  const draft = { appId, tenantId, releaseNo, name: name.trim(), targetClusterId: target.clusterId, targetNamespace: target.namespace }
  const key = 'application.copy.' + JSON.stringify(draft)
  const previous = pendingCopy(appId, tenantId, store)
  let requestId = previous && matchesCopy(previous, input) ? previous.requestId : store.getItem(key)
  if (!requestId) {
    requestId = Array.from(crypto.getRandomValues(new Uint8Array(16)), v => v.toString(16).padStart(2, '0')).join('')
    store.setItem(key, requestId)
  }
  const payload: AppCopyRequest = { ...draft, requestId }
  return {
    payload,
    uncertain: () => store.setItem(pendingKey(appId, tenantId), JSON.stringify(payload)),
    complete: () => {
      store.removeItem(key)
      if (pendingCopy(appId, tenantId, store)?.requestId === requestId) store.removeItem(pendingKey(appId, tenantId))
    },
  }
}

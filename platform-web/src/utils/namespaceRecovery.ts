export const namespaceStates: Record<string, string> = {
  ALLOCATING: '正在分配', ALLOCATION_FAILED: '分配失败',
  ACTIVE: '使用中', EXPIRED: '已到期', STOPPING: '正在停止', STOPPED: '已停止',
  DELETING: '删除中', RESTORING: '恢复中',
}

interface Permission {
  currentTenant: unknown
  has(code: string): boolean
}

export function hasNamespaceDestroyPermission(perm: Permission): boolean {
  return !perm.currentTenant && perm.has('platform:namespace:reclaim') && perm.has('platform:namespace:destroy')
}

export function canDestroyNamespace(perm: Permission, lifecycle?: string): boolean {
  return hasNamespaceDestroyPermission(perm) && ['ACTIVE', 'EXPIRED', 'STOPPED', 'ALLOCATION_FAILED'].includes(lifecycle ?? '')
}

export function deletionTiming(expiresAt?: number | null): 'permanent' | 'early' | 'expired' {
  if (expiresAt == null) return 'permanent'
  return expiresAt > Date.now() ? 'early' : 'expired'
}

type Task = { lifecycle?: string; expiresAt?: number | null; requested?: boolean; lifecycleAttemptAt?: number }

export function canRetryRecovery(row: Task, now = Date.now()): boolean {
  return ['STOPPING', 'DELETING', 'RESTORING'].includes(row.lifecycle ?? '')
    || (row.lifecycle === 'ACTIVE' && row.expiresAt != null && row.expiresAt <= now)
}

export function canRetryAllocation(row: Task, now = Date.now()): boolean {
  return row.requested === false && (row.lifecycle === 'ALLOCATION_FAILED'
    || (row.lifecycle === 'ALLOCATING' && !!row.lifecycleAttemptAt && row.lifecycleAttemptAt < now - 600000))
}

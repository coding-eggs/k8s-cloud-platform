import http from './http'
import type { K8sNamespaceResourceStat } from '@/types'
import type { UsageHistory } from '@/utils/expansionUsage'

export interface UsageTarget { id: string; review: boolean }

interface Comparison {
  current?: K8sNamespaceResourceStat
  sampledAt?: number
  history?: UsageHistory
}

export function getExpansionUsage(target: UsageTarget, part: 'CURRENT' | 'HISTORY') {
  const path = target.review ? '/namespace-requests/review-usage' : '/namespace-requests/usage'
  const params = target.review ? { requestId: target.id, part } : { allocationId: target.id, part }
  return http.post<never, Comparison>(path, null, { params, silent403: part === 'HISTORY' })
}

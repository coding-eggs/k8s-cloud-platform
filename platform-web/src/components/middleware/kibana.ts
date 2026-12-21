import type { MiddlewareInstanceLive } from '@/types'

/** 空列表表示未部署，读取失败时保留未知状态。 */
export function kibanaStatus(
  live?: Pick<MiddlewareInstanceLive, 'kind' | 'relatedCrs' | 'unreadableRelatedKinds'> | null,
): boolean | null {
  if (live?.kind !== 'Elasticsearch' || live.unreadableRelatedKinds?.includes('Kibana')
    || !Array.isArray(live.relatedCrs)) return null
  return live.relatedCrs.some((cr) => cr.kind === 'Kibana')
}

export function kibanaChange(installed: boolean | null, requested: boolean | null): boolean | undefined {
  if (installed == null || requested == null || requested === installed) return undefined
  return requested
}

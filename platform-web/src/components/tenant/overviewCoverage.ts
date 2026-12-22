import type { K8sTenantClusterSummary } from '@/types'

/** 同一集群同一原因只提示一次，保留完整命名空间列表供排查。 */
export function overviewCoverage(clusters: K8sTenantClusterSummary[]) {
  let total = 0
  let sampled = 0
  const problems: { cluster: string; reason: string; namespaces: string[] }[] = []
  for (const c of clusters) {
    const cluster = c.clusterName || c.clusterId
    const failures = Object.entries(c.namespaceErrors ?? {})
    total += c.namespaceCount
    if (c.available) sampled += c.namespaceCount - failures.length
    if (!c.available && !failures.length) {
      problems.push({ cluster, reason: '暂时无法读取命名空间资源', namespaces: [] })
    }
    const byReason = new Map<string, string[]>()
    for (const [ns, reason] of failures) {
      if (!byReason.has(reason)) byReason.set(reason, [])
      byReason.get(reason)!.push(ns)
    }
    for (const [reason, namespaces] of byReason) problems.push({ cluster, reason, namespaces })
  }
  return { total, sampled, problems }
}

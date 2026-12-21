import type { K8sCluster, K8sClusterOverview, K8sComponentStatus } from '../types.ts'

export const versionLabels = {
  version: 'Kubernetes 版本', containerRuntime: '容器运行时', istioVersion: 'Istio 版本', calicoVersion: 'Calico 版本',
} as const
export type VersionField = keyof typeof versionLabels

/** 实时数据优先。组件明确未安装时不能重新显示旧版号。 */
export function clusterVersion(cluster: K8sCluster, field: VersionField,
    components: K8sComponentStatus[] = [], overview?: K8sClusterOverview | null) {
  const saved = cluster.probedVersions?.[field]
  const manual = cluster[field]?.trim()
  const fallback = manual ? `手工登记：${manual}` : '未手工登记'
  let live: string | undefined | null
  if (field === 'version' || field === 'containerRuntime') {
    if (overview && (!saved || !overview.sampledAt || overview.sampledAt >= saved.sampledAt))
      live = field === 'version' ? overview.serverVersion : overview.containerRuntime
  } else {
    const item = components.find(c => c.code === (field === 'istioVersion' ? 'istio' : 'calico'))
    if (item?.state === 'NOT_INSTALLED') live = '未安装'
    else if (item?.state.startsWith('INSTALLED_')) live = item.version
  }
  if (live) return { value: live, source: '实时探测', tip: `实时探测 · ${fallback}` }
  if (saved) return { value: saved.value ?? '未安装', source: '上次探测',
    tip: `上次探测：${new Date(saved.sampledAt).toLocaleString()} · ${fallback}` }
  return { value: manual || null, source: '手工登记', tip: `${fallback}，可重新探测并保存版本` }
}

export function probeMessage(saved: string[]) {
  const missing = (Object.keys(versionLabels) as VersionField[]).filter(field => !saved.includes(field))
  if (!missing.length) return { type: 'success' as const, message: '已保存 Kubernetes、容器运行时、Istio 和 Calico 探测结果' }
  return { type: 'warning' as const, message: saved.length
    ? `部分结果已保存。${missing.map(field => versionLabels[field]).join('、')} 未更新，保留原值`
    : '未保存新的版本信息，已保留原值。请检查集群连接后重试' }
}

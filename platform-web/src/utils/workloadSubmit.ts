import type { NodeSelectorTerm, ProjectedVolume, WorkloadDetail } from '@/types/workload'

/** 回填时去除未选择的互斥子结构，避免空对象被表单当作实际来源。 */
export function workloadForEdit(detail: WorkloadDetail): WorkloadDetail {
  return normalizeEmpty(detail) as WorkloadDetail
}

function normalizeEmpty(value: unknown, parent = ''): unknown {
  if (Array.isArray(value)) return value.length ? value.map(item => normalizeEmpty(item, parent)) : null
  if (value === null || typeof value !== 'object') return value

  const result: Record<string, unknown> = {}
  for (const [key, raw] of Object.entries(value)) {
    const normalized = normalizeEmpty(raw, key)
    // 信任根的 {} 匹配该签名者的全部对象。省略和 null 表示不匹配，不能补成 {}。
    const explicitSelector = parent === 'clusterTrustBundle' && key === 'labelSelector'
      && raw !== null && typeof raw === 'object' && !Array.isArray(raw)
    result[key] = explicitSelector && normalized === null ? {} : normalized
  }
  // 空字符串、零和 false 均有业务含义。
  if (Object.values(result).some(item => item !== null)) return result
  // Downward API 可以没有文件。只在整行没有其他已选来源时保留它，避免把空占位当作第二个来源。
  if (parent === 'sources' && 'downwardAPI' in value && value.downwardAPI !== null
      && typeof value.downwardAPI === 'object' && !Array.isArray(value.downwardAPI)) {
    return { ...result, downwardAPI: {} }
  }
  return null
}

/** 数字框设置上下限时会把越界输入改写为边界值，尤其不能把 644 自动改成 511（0777）。 */
export function projectedModeProblem(projected?: ProjectedVolume | null): string {
  const invalid = (mode?: number | null) => mode != null && (!Number.isInteger(mode) || mode < 0 || mode > 511)
  const hint = '权限须填 0 到 511 的十进制整数，420 对应八进制 0644'
  if (invalid(projected?.defaultMode)) return '投影卷默认' + hint
  for (const source of projected?.sources ?? []) {
    const items = source?.configMap?.items ?? source?.secret?.items ?? source?.downwardAPI?.items
    if (items?.some(item => invalid(item?.mode))) return '投影文件' + hint
  }
  return ''
}

export function workloadForSubmit(form: WorkloadDetail, staticIpAllowed: boolean): WorkloadDetail {
  // 只清理独立的请求快照，避免响应式表单在异步序列化前重新写入空行。
  const body: WorkloadDetail = JSON.parse(JSON.stringify(form))
  normalizeForSubmit(body, staticIpAllowed)
  if (body.kind === 'daemonset') body.replicas = null
  return body
}

function termHasContent(t: NodeSelectorTerm): boolean {
  return (t.matchExpressions?.length ?? 0) > 0 || (t.matchFields?.length ?? 0) > 0
}

function normalizeForSubmit(form: WorkloadDetail, staticIpAllowed: boolean): void {
  // STS：空壳的保留策略 / ordinals 归一化为 null（避免提交 {} 被 SSA 建出空对象）
  const pol = form.persistentVolumeClaimRetentionPolicy
  if (pol && !pol.whenDeleted && !pol.whenScaled) form.persistentVolumeClaimRetentionPolicy = null
  if (form.ordinals && form.ordinals.start == null) form.ordinals = null

  // 固定 IP：trim 去空；门控不满足（daemonset/多副本）强制置 null，防旧值随行提交
  const pt0 = form.podTemplate
  if (pt0?.staticIps) {
    const kept = pt0.staticIps.map((s) => s.trim()).filter(Boolean)
    pt0.staticIps = staticIpAllowed && kept.length > 0 ? kept : null
  }

  const spec = form.podTemplate?.spec
  if (!spec) return

  // 镜像拉取凭据：空名行剔除；全空 → null。不剔的话会提交 {name:""}，K8s 直接拒（"name required"）
  if (spec.imagePullSecrets) {
    const kept = spec.imagePullSecrets
      .map((s) => ({ name: (s.name ?? '').trim() }))
      .filter((s) => s.name)
    spec.imagePullSecrets = kept.length > 0 ? kept : null
  }

  for (const c of [...spec.containers, ...(spec.initContainers ?? [])]) {
    if (c.imagePullPolicy === '') c.imagePullPolicy = null
    for (const k of ['livenessProbe', 'readinessProbe', 'startupProbe'] as const) {
      const p = c[k]
      if (p && !p.httpGet && !p.tcpSocket && !p.exec) c[k] = null
    }
    if (c.ports) {
      const kept = c.ports.filter(p => p.containerPort != null)
      c.ports = kept.length > 0 ? kept : null
    }
  }
  const aff = spec.affinity
  if (!aff) return
  const na = aff.nodeAffinity
  if (na) {
    if (na.required) {
      const kept = na.required.nodeSelectorTerms.filter(termHasContent)
      na.required = kept.length > 0 ? { nodeSelectorTerms: kept } : null
    }
    if (na.preferred) {
      const keptPref = na.preferred.filter((p) => termHasContent(p.preference))
      na.preferred = keptPref.length > 0 ? keptPref : null
    }
    if (!na.required && !na.preferred) aff.nodeAffinity = null
  }
  const pa = aff.podAntiAffinity
  if (pa) {
    if (pa.required && pa.required.length === 0) pa.required = null
    if (pa.preferred && pa.preferred.length === 0) pa.preferred = null
    if (!pa.required && !pa.preferred) aff.podAntiAffinity = null
  }
  const pf = aff.podAffinity
  if (pf) {
    if (pf.required && pf.required.length === 0) pf.required = null
    if (pf.preferred && pf.preferred.length === 0) pf.preferred = null
    if (!pf.required && !pf.preferred) aff.podAffinity = null
  }
  if (!aff.nodeAffinity && !aff.podAffinity && !aff.podAntiAffinity) spec.affinity = null
}

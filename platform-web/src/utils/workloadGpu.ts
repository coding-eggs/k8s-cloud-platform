import type { ApprovedGpuSpec, PodTemplate } from '@/api/workloadGpu'
import type { NodeSelectorTerm, NodeSelectorRequirement, Resources } from '@/types/workload'

export const GPU_SPEC_LABEL = 'platform.io/gpu-spec'
const EDITOR_PLACEMENT = 'platform.io/gpu-editor-placement'
const GENERIC_GPU = 'nvidia.com/gpu'

function permits(expression: NodeSelectorRequirement, value: string): boolean {
  const values = expression.values ?? []
  switch (expression.operator) {
    case 'In': return values.includes(value)
    case 'NotIn': return !values.includes(value)
    case 'Exists': return true
    case 'DoesNotExist': return false
    case 'Gt': return Number(value) > Number(values[0])
    case 'Lt': return Number(value) < Number(values[0])
    default: return false
  }
}

function intersectTerms(template: PodTemplate, selectors: Record<string, string>[]): NodeSelectorTerm[] {
  if (!selectors?.length || selectors.some(selector => !Object.keys(selector).length))
    throw new Error('无法唯一限定整卡节点池，请补齐整卡模式和规格标签')
  const fixed = template.spec.nodeSelector ?? {}
  const affinity = template.spec.affinity?.nodeAffinity?.required
  const original = affinity?.nodeSelectorTerms ?? []
  const terms: NodeSelectorTerm[] = []
  for (const term of affinity ? original : [{}]) {
    const expressions = term.matchExpressions ?? []
    // Kubernetes treats an explicitly empty term as matching no nodes.
    if (affinity && !expressions.length && !term.matchFields?.length) continue
    for (const selector of selectors) {
      const entries = Object.entries(selector)
      if (entries.some(([key, value]) => (key in fixed && fixed[key] !== value)
        || expressions.some(e => e.key === key && !permits(e, value)))) continue
      const extra = entries.filter(([key, value]) => !expressions.some(e =>
        e.key === key && e.operator === 'In' && e.values?.length === 1 && e.values[0] === value))
      terms.push({ ...term, matchExpressions: [...expressions,
        ...extra.map(([key, value]) => ({ key, operator: 'In', values: [value] }))] })
    }
  }
  if (!terms.length) throw new Error('已有节点选择器或必需节点亲和性与整卡池标签冲突，请调整调度条件')
  return terms
}

export function applyGpuPlacement(template: PodTemplate, option: ApprovedGpuSpec): void {
  const label = template.labels?.[GPU_SPEC_LABEL]
  if (label && label !== option.specId) throw new Error('Pod 模板中的 GPU 规格标签与所选规格冲突')
  const terms = intersectTerms(template, option.selectors)
  const affinity = template.spec.affinity ??= {}
  const nodeAffinity = affinity.nodeAffinity ??= {}
  // Track the original terms independently of the other affinity and nodeSelector fields.
  const original = nodeAffinity.required?.nodeSelectorTerms ?? null
  template.annotations = { ...template.annotations, [EDITOR_PLACEMENT]: JSON.stringify({
    specId: option.specId, resourceKey: option.resourceKey, original, rendered: terms,
  }) }
  template.labels = { ...template.labels, [GPU_SPEC_LABEL]: option.specId }
  nodeAffinity.required = { nodeSelectorTerms: terms }
}

function termSignature(terms?: NodeSelectorTerm[] | null): string {
  return JSON.stringify((terms ?? []).map(term => [term.matchExpressions, term.matchFields].map(items =>
    (items ?? []).map(e => [e.key, e.operator, e.values ?? []]))))
}

/** Strip only the generated part on read. A live change to the terms is preserved as user input. */
export function openGpuPlacement(template: PodTemplate): string | undefined {
  const raw = template.annotations?.[EDITOR_PLACEMENT]
  if (typeof raw !== 'string') return
  try {
    const saved = JSON.parse(raw)
    if (!saved || saved.specId !== template.labels?.[GPU_SPEC_LABEL] || typeof saved.resourceKey !== 'string' || !saved.resourceKey.includes('/')
      || !Array.isArray(saved.rendered) || (saved.original !== null && !Array.isArray(saved.original))) return
    const node = template.spec.affinity?.nodeAffinity
    if (node?.required && termSignature(node.required.nodeSelectorTerms) === termSignature(saved.rendered)) {
      node.required = saved.original === null ? null : { nodeSelectorTerms: saved.original }
    }
    delete template.annotations![EDITOR_PLACEMENT]
    return saved.resourceKey
  } catch {
    return
  }
}

/** Open both platform-edited and externally authored templates without adopting native scheduling fields. */
export function readGpuDraft(template: PodTemplate): { id: string; key?: string; native: boolean } {
  const managedKey = openGpuPlacement(template)
  const containers = [...template.spec.containers, ...(template.spec.initContainers ?? [])]
  const active = new Set<string>()
  for (const c of containers) {
    const limits = c.resources?.limits ?? {}, requests = c.resources?.requests ?? {}
    for (const key of new Set([GENERIC_GPU, managedKey])) {
      if (key && (limits[key] ?? 0) === 0 && (requests[key] ?? 0) === 0) {
        delete limits[key]
        delete requests[key]
      }
    }
    for (const key of [...Object.keys(limits), ...Object.keys(requests)]) if (key.includes('/')) active.add(key)
  }
  const id = template.labels?.[GPU_SPEC_LABEL] ?? ''
  if (managedKey && !active.has(managedKey)) {
    if (template.labels) delete template.labels[GPU_SPEC_LABEL]
    return { id: '', native: false }
  }
  if (!id || !active.size) return { id: '', native: false }
  return { id, key: managedKey ?? (active.has(GENERIC_GPU) ? GENERIC_GPU : undefined), native: !managedKey }
}

export function gpuQuantityError(resources?: Resources | null, selectedKey?: string): string {
  for (const key of new Set([GENERIC_GPU, selectedKey].filter((s): s is string => !!s))) {
    const limits = resources?.limits ?? {}, requests = resources?.requests ?? {}
    if (!(key in limits) && !(key in requests)) continue
    const limit = limits[key]
    if (limit == null || !Number.isInteger(limit) || limit < 1 || limit > 2147483647)
      return key + ' 的 limit 必须为正整数'
    if (key in requests && requests[key] !== limit) return key + ' 的显式 request 必须等于 limit'
  }
  return ''
}

export function changeGpuKey(template: PodTemplate, oldKey: string | undefined, newKey: string | undefined): void {
  if (!oldKey || oldKey === newKey) return
  const containers = [...template.spec.containers, ...(template.spec.initContainers ?? [])]
  for (const c of containers) {
    if (newKey && (newKey in (c.resources?.limits ?? {}) || newKey in (c.resources?.requests ?? {})))
      throw new Error('容器「' + c.name + '」已有目标资源键 ' + newKey + '，请先处理冲突')
  }
  for (const c of containers) {
    for (const values of [c.resources?.limits, c.resources?.requests]) {
      if (!values || !(oldKey in values)) continue
      if (newKey) values[newKey] = values[oldKey]!
      delete values[oldKey]
    }
  }
}

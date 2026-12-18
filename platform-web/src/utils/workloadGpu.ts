import type { ApprovedGpuSpec, PodTemplate } from '@/api/workloadGpu'
import type { Resources } from '@/types/workload'

export const GPU_SPEC_LABEL = 'platform.io/gpu-spec'
const PREFIX = 'deviceclass.resource.kubernetes.io/'

export function applyGpuPlacement(template: PodTemplate, option: ApprovedGpuSpec): void {
  if (option.resourceKey !== PREFIX + option.specId) throw new Error('DRA 资源键与规格不匹配')
  const label = template.labels?.[GPU_SPEC_LABEL]
  if (label && label !== option.specId) throw new Error('Pod 模板中的 GPU 规格标签与所选规格冲突')
  ;(template.labels ??= {})[GPU_SPEC_LABEL] = option.specId
  const tolerations = template.spec.tolerations ??= []
  if (!tolerations.some(t => t.key === 'nvidia.com/gpu'))
    tolerations.push({ key: 'nvidia.com/gpu', operator: 'Exists', effect: 'NoSchedule' })
}

export function readGpuDraft(template: PodTemplate): { id: string; key?: string } {
  const id = template.labels?.[GPU_SPEC_LABEL] ?? ''
  if (!id) return { id: '' }
  const key = PREFIX + id
  const containers = [...template.spec.containers, ...(template.spec.initContainers ?? [])]
  if (containers.some(c => c.resources?.limits?.[key] || c.resources?.requests?.[key])) return { id, key }
  if (template.labels) delete template.labels[GPU_SPEC_LABEL]
  return { id: '' }
}

export function gpuQuantityError(resources?: Resources | null, selectedKey?: string): string {
  for (const key of new Set([selectedKey].filter((s): s is string => !!s))) {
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

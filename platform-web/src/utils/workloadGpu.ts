import type { ApprovedGpuSpec, PodTemplate } from '@/api/workloadGpu'
import type { ContainerDef, Resources, WorkloadKind } from '@/types/workload'

export const GPU_SPEC_LABEL = 'platform.io/gpu-spec'
const PREFIX = 'deviceclass.resource.kubernetes.io/'

export function applyGpuPlacement(template: PodTemplate, option: ApprovedGpuSpec): void {
  if (option.resourceKey !== PREFIX + option.specId) throw new Error('GPU 资源名与所选规格不符，请刷新后重新选择')
  const label = template.labels?.[GPU_SPEC_LABEL]
  if (label && label !== option.specId) throw new Error('Pod 模板中的 GPU 规格标签与所选规格冲突')
  ;(template.labels ??= {})[GPU_SPEC_LABEL] = option.specId
  const tolerations = template.spec.tolerations ??= []
  if (!tolerations.some(t => t.key === 'nvidia.com/gpu'))
    tolerations.push({ key: 'nvidia.com/gpu', operator: 'Exists', effect: 'NoSchedule' })
}

export function isGpuKey(key: string): boolean {
  return key.startsWith(PREFIX)
}

export function gpuKeys(resources?: Resources | null): string[] {
  return [...new Set([...Object.keys(resources?.limits ?? {}), ...Object.keys(resources?.requests ?? {})].filter(isGpuKey))]
}

export function gpuSpecId(key?: string) {
  return key?.slice(PREFIX.length) ?? ''
}

export function podGpuKeys(template?: PodTemplate | null, except?: ContainerDef): string[] {
  const spec = template?.spec
  const containers = [...(spec?.containers ?? []), ...(spec?.initContainers ?? [])]
  return [...new Set(containers.filter(c => c !== except).flatMap(c => gpuKeys(c.resources)))]
}

// 普通资源行与 GPU 控件各自编辑自己的键，写回时保留另一侧的最新值。
export function mergeGpuResources(ordinary: Resources, current?: Resources | null): Resources {
  for (const side of ['requests', 'limits'] as const) {
    for (const [key, value] of Object.entries(current?.[side] ?? {})) {
      if (isGpuKey(key)) (ordinary[side] ??= {})[key] = value
    }
  }
  return ordinary
}

export function setContainerGpu(template: PodTemplate, container: ContainerDef,
  option: ApprovedGpuSpec | null, cards?: number): void {
  const previous = gpuKeys(container.resources)[0]
  const key = option?.resourceKey
  if (option) {
    if (key !== PREFIX + option.specId) throw new Error('GPU 资源名与所选规格不符，请刷新后重新选择')
    if (podGpuKeys(template, container).some(other => other !== key))
      throw new Error('同一 Pod 的容器须使用同一种 GPU 规格，请先清除其他容器的 GPU 配置。')
  }
  const requests = { ...container.resources?.requests }
  const limits = { ...container.resources?.limits }
  const count = cards ?? (previous ? limits[previous] ?? requests[previous] : undefined) ?? 1
  if (previous) {
    delete limits[previous]
    delete requests[previous]
  }
  if (key) {
    const error = gpuQuantityError({ limits: { [key]: count } }, key)
    if (error) throw new Error(error)
    requests[key] = limits[key] = count
  }
  container.resources = { requests, limits }
}

export function gpuQuantityError(resources?: Resources | null, key?: string): string {
  if (!key) return ''
  const limits = resources?.limits ?? {}, requests = resources?.requests ?? {}
  if (!(key in limits) && !(key in requests)) return ''
  const limit = limits[key]
  if (limit == null || !Number.isInteger(limit) || limit < 1 || limit > 2147483647)
    return 'GPU 张数必须是正整数'
  if (key in requests && requests[key] !== limit) return 'GPU 的请求张数和上限必须相同'
  return ''
}

// 只在提交和预览的副本中生成 Pod 级标签和容忍，删除最后一个用卡容器时不会留下旧选择。
export function gpuPayloadFor(template: PodTemplate | null | undefined, options: ApprovedGpuSpec[]) {
  const keys = podGpuKeys(template)
  if (!template || !keys.length) return { template: template ?? null, error: '' }
  if (keys.length > 1) return { template: null, error: '同一 Pod 的容器须使用同一种 GPU 规格，请检查各容器的资源设置。' }
  const option = options.find(o => o.resourceKey === keys[0])
  if (!option) return { template: null, error: '当前命名空间无法核验原 GPU 规格，请重新选择或移除规格' }
  const copy: PodTemplate = JSON.parse(JSON.stringify(template))
  try {
    applyGpuPlacement(copy, option)
    return { template: copy, error: '' }
  } catch (error) {
    return { template: null, error: (error as Error).message }
  }
}

// 和 GpuPodInventory.requests 一致。普通初始化容器依次执行，常驻初始化容器会继续占卡。
export function workloadGpuDemand(template: PodTemplate | null, option: ApprovedGpuSpec | undefined,
  kind: WorkloadKind, replicas?: number | null, existing = false) {
  if (!template || !option) return null
  const key = option.resourceKey
  const cards = (c: ContainerDef) => c.resources?.requests?.[key] ?? c.resources?.limits?.[key] ?? 0
  let resident = 0
  let peak = 0
  for (const init of template.spec.initContainers ?? []) {
    const stage = resident + cards(init)
    peak = Math.max(peak, stage)
    if (init.restartPolicy === 'Always') resident = stage
  }
  const running = template.spec.containers.reduce((sum, c) => sum + cards(c), resident)
  const perPod = Math.max(peak, running)
  if (!perPod) return null

  // DaemonSet 由调度时的节点数决定，只核对一个 Pod，与后端保持一致。
  const count = kind === 'daemonset' ? null : (replicas ?? 1)
  const total = perPod * (count ?? 1)
  const summary = count == null ? '每个节点需 ' + perPod + ' 张'
    : '每个 Pod ' + perPod + ' 张 × ' + count + ' 个副本，共需 ' + total + ' 张'
  const excess = total - option.hard
  const error = excess > 0 ? '该规格配额上限为 ' + option.hard + ' 张，已超出 ' + excess + ' 张。' : ''
  const warning = !error && option.remaining != null && total > option.remaining
    ? '剩余配额 ' + option.remaining + ' 张，' + (existing
      ? '现有副本也计入已用配额。新增副本可能需要等待旧 Pod 释放 GPU。'
      : '新 Pod 可能无法创建。') : ''
  return { perPod, total, summary, error, warning }
}

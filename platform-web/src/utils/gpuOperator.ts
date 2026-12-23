import type { GpuCdiSupport, GpuComponentOwnership, GpuOperatorPreflight, K8sComponentStatus, K8sEditableField } from '../types.ts'

export const ownershipLabels: Record<GpuComponentOwnership, string> = {
  ABSENT: '未发现', PLATFORM: '平台管理', EXTERNAL: '外部管理', UNKNOWN: '未知',
}

export function gpuHelmBlock(row: K8sComponentStatus): string | null {
  if (row.code !== 'gpu-operator') return null
  return row.gpuBlockReason || (row.gpuPreflight ? null : '尚未取得 DRA 预检结果，请重新探测')
}

/** 副本未齐不等同于 GPU 资源不可分配。安装、升级仍须满足后端 DRA 预检。 */
export function gpuControllerState(controller: GpuOperatorPreflight['controllers'][number]): string {
  const ready = controller.readyReplicas
  const desired = controller.desiredReplicas
  if (ready != null && desired != null && ready > 0 && ready < desired) return '部分副本就绪'
  return controller.ready == null ? '就绪状态未知' : controller.ready ? '就绪' : '未就绪'
}

export function canRecordGpuReuse(row: K8sComponentStatus): boolean {
  const probe = row.gpuPreflight
  if (!probe?.draAvailable || probe.allocationConflict || probe.unknownScopes?.length !== 0 || probe.reportedGpuNodes == null || probe.discoveredGpuNodes == null) return false
  const sources = [probe.operatorOwnership, probe.releaseOwnership, probe.nfdOwnership, probe.pluginState]
  if (sources.some((source) => !['ABSENT', 'PLATFORM', 'EXTERNAL'].includes(source))) return false
  return probe.controllers.some((controller) => controller.ownership === 'EXTERNAL')
    || probe.pluginState === 'EXTERNAL'
    || (probe.operatorOwnership === 'ABSENT' && probe.releaseOwnership === 'ABSENT' && probe.reportedGpuNodes > 0)
}

type GpuNode = GpuOperatorPreflight['nodes'][number]

export function gpuNodeSummary(probe?: GpuOperatorPreflight | null): string {
  if (!probe || probe.discoveredGpuNodes == null) return 'GPU 节点状态未知'
  return `GPU 节点：发现 ${probe.discoveredGpuNodes} · 已上报 ${probe.reportedGpuNodes ?? '未知'} · 在线可用 ${probe.availableGpuNodes ?? '未知'}`
}

export function gpuAvailability(node: GpuNode): string {
  return { AVAILABLE: '在线可用', OFFLINE: '节点离线', NOT_READY: '节点未就绪', CORDONED: '已暂停调度',
    NO_REPORT: '尚未上报设备', NO_CAPACITY: '无可分配整卡', UNKNOWN: '节点状态未知' }[node.availability ?? 'UNKNOWN']
}

export function offlineGpuNodes(probe?: GpuOperatorPreflight | null): string {
  const names = probe?.nodes?.filter(n => isGpuTarget(n) && n.availability === 'OFFLINE').map(n => n.name) ?? []
  if (!names.length) return ''
  return names.length <= 2 ? `GPU 节点 ${names.join('、')} 离线` : `${names[0]} 等 ${names.length} 个 GPU 节点离线`
}

export function isGpuTarget(node: GpuNode) {
  return node.wslGpuHint === true || node.discovery === 'DISCOVERED' || node.discovery === 'REPORTED'
    || (node.discovery === 'PENDING' && [node.driver?.observed, node.toolkit?.observed]
      .some((owner) => owner === 'EXTERNAL' || owner === 'CONFLICT'))
}

export function gpuRuntimeTargets(nodes: GpuNode[]) {
  return nodes.filter(isGpuTarget)
}

const cdiLabels: Record<GpuCdiSupport, string> = {
  ALWAYS_ENABLED: 'CDI 始终开启',
  DEFAULT_ENABLED: 'CDI 默认开启，实际配置未验证',
  DEFAULT_DISABLED: 'CDI 默认关闭，需启用 enable_cdi',
  UNSUPPORTED: '不支持 CDI',
  UNKNOWN: '无法按版本判断 CDI 状态',
}

export function gpuCdiLabel(node: GpuNode): string {
  return cdiLabels[node.cdiSupport ?? 'UNKNOWN'] ?? cdiLabels.UNKNOWN
}

export function gpuRuntimeSummary(nodes: GpuNode[]): string[] {
  const counts = new Map<string, number>()
  for (const node of gpuRuntimeTargets(nodes)) {
    const runtime = node.runtime?.replace('://', ' ') || '运行时未知'
    const label = runtime + ' · ' + gpuCdiLabel(node)
    counts.set(label, (counts.get(label) ?? 0) + 1)
  }
  return Array.from(counts, ([label, count]) => label + '（' + count + ' 个节点）')
}

export function gpuFeatureLabel(value: boolean | null | undefined): string {
  return value == null ? '未读取到状态' : value ? '已开启' : '已关闭'
}

export function gpuKubeletSummary(probe: GpuOperatorPreflight): string {
  const targets = gpuRuntimeTargets(probe.nodes)
  if (!targets.length) return '暂无待检查的 GPU 节点'
  const metrics = probe.kubeletDraExtendedResource ?? {}
  const enabled = targets.filter(node => metrics[node.name] === true).length
  const disabled = targets.filter(node => metrics[node.name] === false).map(node => node.name)
  const unknown = targets.length - enabled - disabled.length
  return [
    enabled ? enabled + ' 个已开启' : '',
    disabled.length ? '已关闭 · ' + disabled.join('、') : '',
    unknown ? unknown + ' 个未验证' : '',
  ].filter(Boolean).join('，')
}

export const gpuPrivilegeLabels = {
  PASSED: '特权 Pod 模拟创建通过',
  DENIED: '特权 Pod 被拒绝',
  PENDING: '命名空间尚未创建，暂未验证',
  UNKNOWN: '未能验证特权 Pod 准入',
} as const

export function gpuWslBlock(nodes: GpuNode[], driverEnabled: boolean): string | null {
  const wsl = nodes.filter(node => node.wslGpuHint || (isGpuTarget(node) && /wsl/i.test(node.kernelVersion ?? '')))
  const drivers = driverEnabled ? wsl.filter(node => !node.skipDriver).map(node => node.name) : []
  const warnings = []
  if (drivers.length) warnings.push(`WSL 节点 ${drivers.join('、')} 使用 Windows 驱动，请设置 nvidia.com/gpu.deploy.driver=false。`)
  return warnings.length ? warnings.join('') + '设置后请重新探测。' : null
}

export function componentFieldStart(row: K8sComponentStatus, field: K8sEditableField): unknown {
  if (field.key === 'nfd.enabled' && row.gpuPreflight?.nfdOwnership === 'EXTERNAL') return false
  if (field.currentValue != null) return field.currentValue
  return field.defaultValue
}

export const gpuFieldHints: Record<string, string> = {
  'driver.enabled': '开启后，Operator 通过 NVIDIADriver 为适用的 Linux GPU 节点部署驱动。全部使用预装驱动时可关闭。WSL 复用 Windows 驱动，按节点跳过 Linux 驱动。',
  'nfd.enabled': 'NFD 根据硬件特征为节点添加标签。集群已有外部 NFD 时自动复用。关闭平台安装的 NFD 前，请先迁移硬件发现服务。',
}

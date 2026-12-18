import type { GpuComponentOwnership, GpuOperatorPreflight, K8sComponentStatus, K8sEditableField } from '../types.ts'

export const ownershipLabels: Record<GpuComponentOwnership, string> = {
  ABSENT: '未发现', PLATFORM: '平台管理', EXTERNAL: '外部管理', UNKNOWN: '未知',
}

export function gpuHelmBlock(row: K8sComponentStatus): string | null {
  if (row.code !== 'gpu-operator') return null
  return row.gpuBlockReason || (row.gpuPreflight ? null : '尚未取得 DRA 预检结果，请重新探测')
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

function isGpuTarget(node: GpuNode) {
  return node.wslGpuHint === true || node.discovery === 'DISCOVERED' || node.discovery === 'REPORTED'
    || (node.discovery === 'PENDING' && [node.driver?.observed, node.toolkit?.observed]
      .some((owner) => owner === 'EXTERNAL' || owner === 'CONFLICT'))
}

export function gpuRuntimeTargets(nodes: GpuNode[]) {
  const known = nodes.some(isGpuTarget)
  return nodes.filter(node => known ? isGpuTarget(node) : node.discovery !== 'ABSENT')
}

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
  'driver.enabled': '开启后，Operator 会为新增的兼容 GPU 节点自动部署驱动，已有可用驱动时直接复用。WSL 复用 Windows 驱动，需按节点设置 nvidia.com/gpu.deploy.driver=false。',
  'nfd.enabled': 'NFD 根据硬件特征为节点添加标签。集群已有外部 NFD 时自动复用。关闭平台安装的 NFD 前，请先迁移硬件发现服务。',
}

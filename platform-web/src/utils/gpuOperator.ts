import type { GpuComponentOwnership, K8sComponentStatus, K8sEditableField } from '../types.ts'

export const ownershipLabels: Record<GpuComponentOwnership, string> = {
  ABSENT: '未发现', PLATFORM: '平台管理', EXTERNAL: '外部管理', UNKNOWN: '未知',
}

export function gpuHelmBlock(row: K8sComponentStatus): string | null {
  if (row.code !== 'gpu-operator') return null
  return row.gpuBlockReason || (row.gpuPreflight && row.gpuToolkitMode ? null : '尚未取得 GPU 运行时策略，请重新探测')
}

export function canRecordGpuReuse(row: K8sComponentStatus): boolean {
  const probe = row.gpuPreflight
  if (!probe || probe.unknownScopes?.length !== 0 || probe.reportedGpuNodes == null || probe.discoveredGpuNodes == null) return false
  const sources = [probe.operatorOwnership, probe.releaseOwnership, probe.nfdOwnership, probe.pluginState]
  if (sources.some((source) => !['ABSENT', 'PLATFORM', 'EXTERNAL'].includes(source))) return false
  return probe.controllers.some((controller) => controller.ownership === 'EXTERNAL')
    || probe.pluginState === 'EXTERNAL'
    || (probe.operatorOwnership === 'ABSENT' && probe.releaseOwnership === 'ABSENT' && probe.reportedGpuNodes > 0)
}

export function componentFieldStart(row: K8sComponentStatus, field: K8sEditableField): unknown {
  if (field.key === 'nfd.enabled' && row.gpuPreflight?.nfdOwnership === 'EXTERNAL') return false
  if (field.currentValue != null) return field.currentValue
  if (field.key === 'toolkit.enabled' && row.gpuPreflight) {
    if (row.gpuToolkitMode === 'HOST') return false
    const targets = row.gpuPreflight.nodes.filter((node) => node.discovery === 'DISCOVERED' || node.discovery === 'REPORTED'
      || (node.discovery === 'PENDING' && [node.driver?.observed, node.toolkit?.observed].some((owner) => owner === 'EXTERNAL' || owner === 'CONFLICT')))
    if (targets.length && targets.every((node) => node.toolkit?.observed === 'EXTERNAL')
      && !row.gpuPreflight.nodes.some((node) => node.discovery === 'PENDING' && node.toolkit?.observed !== 'EXTERNAL')) return false
  }
  return field.defaultValue
}

export function showGpuField(key: string, mode: K8sComponentStatus['gpuToolkitMode'], toolkitEnabled: boolean) {
  if (key === 'containerdConfig' || key === 'containerdSocket') return mode === 'CONTAINERD' && toolkitEnabled
  return true
}

export const gpuFieldHints: Record<string, string> = {
  'driver.enabled': '集群级开关。混合节点池建议保持开启，逐节点复用可用的预装驱动。仅当所有目标节点（含新增节点）均由镜像提供驱动时关闭。',
  'toolkit.enabled': '开启后 Operator 可改写运行时配置并请求重载。混合节点池请先为预装节点设置 nvidia.com/gpu.deploy.container-toolkit=false。全池预装时可关闭此项，并核对 runtime handler 或 CDI 配置。',
  'nfd.enabled': '已有外部 NFD 时强制复用。若当前 NFD 随平台 release 安装，关闭前请先迁移硬件发现服务。',
  containerdConfig: '目标 GPU 节点上的有效 containerd 配置文件绝对路径。请与各池的节点镜像基线核对。',
  containerdSocket: '目标 GPU 节点上 containerd 服务的 socket 绝对路径。Toolkit 使用它请求重载。',
}

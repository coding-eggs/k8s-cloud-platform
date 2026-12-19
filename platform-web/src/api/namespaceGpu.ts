import http from './http'

export interface GpuOption {
  specId: string
  product: string | null
  nominalGb: number | null
  resourceKey: string
  mode: string
  hard: number | null
  used: number | null
  remaining: number | null
}
export interface GpuOptions {
  namespaceUid: string | null
  revision: number
  state: string
  rows: GpuOption[]
}
export interface GpuDraft { specId: string; targetValue?: number }
export interface GpuSnapshot extends GpuDraft {
  baseline: number | null
  product: string
  nominalGb: number
  used: number | null
  mode: string
}
export const gpuMode: Record<string,string> = {
  CLASS_MISSING: '未创建 DeviceClass，请联系管理员修复',
  CLASS_CONFLICT: '同名 DeviceClass 的管理方或配置不符，请联系管理员检查',
  CLASS_UNKNOWN: '无法读取 DeviceClass，请检查集群连接和权限',
  DRA: 'DRA 整卡', UNAVAILABLE: '暂无节点提供此规格',
}
export const gpuState: Record<string,string> = {
  NEW: '待开通', UNMANAGED: '尚未设置配额', EFFECTIVE: '已生效', PENDING: '等待生效', ERROR: '配额设置异常',
}
export function canRequest(row?: GpuOption) {
  return row != null && row.mode === 'DRA'
}
export const gpuOptions = (scope: { allocationId?: string; clusterId?: string }) =>
  http.post<never,GpuOptions>('/namespace-requests/gpu-options', scope)
export const reviewGpu = (requestId: string) =>
  http.post<never,GpuOptions>('/namespace-requests/review-gpu', null, { params: { requestId } })

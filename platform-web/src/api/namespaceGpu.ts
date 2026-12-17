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
  totalLimits: Record<string,number>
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
  NATIVE_KEY: '独立资源键', ADMISSION: '分规格准入', VERIFY_ON_APPROVAL: '审批时启用并核验准入',
  TOTAL_ONLY: '仅总量', UNAVAILABLE: '当前无匹配供给',
}
export const gpuState: Record<string,string> = {
  NEW: '待开通', UNMANAGED: '尚未授予额度', EFFECTIVE: '已生效', PENDING: '等待生效', ERROR: '执行异常',
}
export function canRequest(row?: GpuOption) {
  return row != null && ['NATIVE_KEY','ADMISSION','VERIFY_ON_APPROVAL'].includes(row.mode)
}
export const gpuOptions = (scope: { allocationId?: string; clusterId?: string }) =>
  http.post<never,GpuOptions>('/namespace-requests/gpu-options', scope)
export const reviewGpu = (requestId: string) =>
  http.post<never,GpuOptions>('/namespace-requests/review-gpu', null, { params: { requestId } })

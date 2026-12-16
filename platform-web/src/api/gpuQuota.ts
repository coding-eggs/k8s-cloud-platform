import http from './http'

export interface GpuQuotaRow {
  specId: string
  resourceKey: string | null
  mode: 'NATIVE_KEY' | 'ADMISSION' | 'TOTAL_ONLY' | 'UNAVAILABLE'
  hard: number | null
  used: number | null
  remaining: number | null
  selectors: Record<string, string>[]
}

export interface GpuQuotaView {
  namespaceUid: string
  revision: number
  state: 'UNMANAGED' | 'PENDING' | 'EFFECTIVE' | 'ERROR'
  message: string | null
  admissionReady: boolean
  admissionInstalled?: boolean
  admissionGateway?: string | null
  admissionPolicy?: string | null
  rows: GpuQuotaRow[]
  totalLimits: Record<string, number>
}

type Scope = { clusterId: string; namespace: string }
type Versioned = Scope & Pick<GpuQuotaView, 'namespaceUid' | 'revision'>

export const gpuQuotaApi = {
  get: (scope: Scope) => http.post<never, GpuQuotaView>('/cluster/gpu-quotas', scope),
  apply: (change: Versioned & { limits: Record<string, number>; revoke: string[] }) =>
    http.post<never, GpuQuotaView>('/cluster/gpu-quotas/apply', change),
  enable: (change: Versioned) =>
    http.post<never, GpuQuotaView>('/cluster/gpu-quotas/enable-admission', change),
  disable: (change: Versioned) =>
    http.post<never, GpuQuotaView>('/cluster/gpu-quotas/disable-admission', change),
}

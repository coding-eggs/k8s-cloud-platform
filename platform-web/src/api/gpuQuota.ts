import http from './http'

export interface GpuQuotaRow {
  specId: string
  product: string | null
  nominalGb: number | null
  resourceKey: string | null
  mode: 'DRA' | 'UNAVAILABLE' | 'CLASS_MISSING' | 'CLASS_CONFLICT' | 'CLASS_UNKNOWN'
  hard: number | null
  used: number | null
  remaining: number | null
  allocatable: number | null
}

export interface GpuQuotaView {
  namespaceUid: string
  revision: number
  state: 'UNMANAGED' | 'PENDING' | 'EFFECTIVE' | 'ERROR'
  message: string | null
  rows: GpuQuotaRow[]
}

type Scope = { clusterId: string; namespace: string }
type Versioned = Scope & Pick<GpuQuotaView, 'namespaceUid' | 'revision'>

export const gpuQuotaApi = {
  get: (scope: Scope) => http.post<never, GpuQuotaView>('/cluster/gpu-quotas', scope),
  apply: (change: Versioned & { limits: Record<string, number>; revoke: string[] }) =>
    http.post<never, GpuQuotaView>('/cluster/gpu-quotas/apply', change),
}

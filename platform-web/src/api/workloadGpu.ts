import http from './http'
import type { WorkloadDetail } from '@/types/workload'

export type PodTemplate = NonNullable<WorkloadDetail['podTemplate']>
export interface GpuScope { tenantId: string; clusterId: string; namespace: string }
export interface ApprovedGpuSpec {
  specId: string
  product: string
  nominalGb: number
  resourceKey: string
  mode: string
  hard: number
  used: number | null
  remaining: number | null
  selectors: Record<string, string>[]
  validationStatuses: string[]
  officialStatuses: string[]
}
export interface SchedulingPreview {
  observedAt: string
  candidates: number
  matched: number
  maxFree: number | null
  perPod: number
  excluded: Record<string, number>
  directBindingError?: string | null
  notes: string[]
}
export const approvedGpuOptions = (scope: GpuScope) =>
  http.post<never, { state: string; rows: ApprovedGpuSpec[] }>('/workloads/gpu-options', scope, { silent403: true })
export const gpuSchedulingPreview = (scope: GpuScope, podTemplate: PodTemplate) =>
  http.post<never, SchedulingPreview>('/workloads/gpu-preview', { ...scope, podTemplate }, { silent403: true })

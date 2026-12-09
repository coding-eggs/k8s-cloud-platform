import http from './http'

export interface SnapshotScope { tenantId: string; clusterId: string; namespace: string }
export interface ScheduleInput {
  pvcName: string
  className: string
  localTime: string
  zoneId: string
  retainCount: number
  channel?: string
}
export interface SnapshotPlan extends ScheduleInput { id: string; paused: boolean; nextAt: number | null }
export interface SnapshotRun {
  id: string
  kind: 'SNAPSHOT' | 'VERIFY'
  planId: string | null
  snapshotName: string
  state: 'PENDING' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED'
  dueAt: number
  finishedAt: number | null
  message: string | null
  cleanupPending: boolean
  noticeState: string | null
  noticeError: string | null
}
export interface SnapshotHistory {
  plans: SnapshotPlan[]
  runs: SnapshotRun[]
  channels: { code: string; name: string }[]
}
export const snapshotAutomation = {
  overview: (scope: SnapshotScope) => http.post<never, SnapshotHistory>('/snapshot-automation/overview', scope),
  plan: (scope: SnapshotScope, form: ScheduleInput) => http.post<never, void>('/snapshot-automation/plan', { ...scope, ...form }),
  pause: (scope: SnapshotScope, id: string, paused: boolean) => http.post<never, void>('/snapshot-automation/pause', { ...scope, id, paused }),
  verify: (scope: SnapshotScope, input: { snapshotName: string; storageClassName: string; size: string; accessMode: string }) =>
    http.post<never, void>('/snapshot-automation/verify', { ...scope, ...input }),
}

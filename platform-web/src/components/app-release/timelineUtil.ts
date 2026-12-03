import type { AppEvent, AppExecutionLog, AppObjectRef, PlatformAlertEvent } from '@/types'

const MINUTE = 60_000
const PLATFORM_OFFSET = 8 * 60 * MINUTE

// MySQL-backed APIs use the platform's GMT+8 format. Kubernetes uses RFC 3339.
export function instant(value?: string | number | null): number {
  if (typeof value === 'number') return value
  if (!value) return NaN
  const normalized = /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d+)?$/.test(value)
    ? value.replace(' ', 'T') + '+08:00' : value
  return Date.parse(normalized)
}

export function apiDate(time: number): string {
  return new Date(time + PLATFORM_OFFSET).toISOString().slice(0, 19).replace('T', ' ')
}

export function releaseWindow(createdAt: string | null | undefined, logs: AppExecutionLog[], now: number) {
  const times = [instant(createdAt), ...logs.map(l => instant(l.createdAt))].filter(Number.isFinite)
  if (!times.length) return null
  const from = Math.min(...times) - 5 * MINUTE
  const to = Math.min(now, Math.max(...times) + 15 * MINUTE)
  return from <= to ? { from, to } : null
}

export function eventInstant(event: AppEvent, window: { from: number; to: number }): number | undefined {
  return [instant(event.lastTimestamp), instant(event.firstTimestamp)].find(t => t >= window.from && t <= window.to)
}

// A namespace may host unrelated applications. Only match a named object from this release.
export function alertObject(alert: PlatformAlertEvent, objects: AppObjectRef[]): AppObjectRef | undefined {
  let labels: Record<string, unknown>
  try { labels = JSON.parse(alert.labels ?? '{}') } catch { return undefined }
  if (!labels || typeof labels !== 'object') return undefined
  return objects.find(obj => {
    if (obj.namespace !== alert.namespace) return false
    const kind = obj.kind.toLowerCase()
    const targetKind = String(labels.platform_target_kind ?? '').toLowerCase()
    const targetMatches = targetKind === kind ||
      (targetKind === 'workload' && ['deployment', 'statefulset', 'daemonset'].includes(kind))
    return (targetMatches && labels.platform_target_name === obj.name) || labels[kind] === obj.name
  })
}

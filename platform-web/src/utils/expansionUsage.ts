export type ResourceName = 'cpu' | 'memory'

export interface UsageSummary {
  mean: number | null
  peak: number | null
  samples: number
  first: number | null
  last: number | null
  missingRequest: number
  missingUsage: number
  workloads: { workload: string; gap: number; samples: number }[]
}
export interface UsageHistory {
  start: number
  end: number
  step: number
  expected: number
  cpu: UsageSummary
  memory: UsageSummary
}

export function formatUsage(resource: ResourceName, value?: number | null, signed = false): string {
  if (value == null || !Number.isFinite(value)) return '无数据'
  let magnitude = Math.abs(value)
  const units = resource === 'cpu' ? ['核'] : ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB']
  let index = 0
  while (magnitude >= 1024 && index < units.length - 1) {
    index++
    magnitude /= 1024
  }
  const prefix = value < 0 ? '-' : signed && value > 0 ? '+' : ''
  return prefix + magnitude.toLocaleString('zh-CN', { maximumSignificantDigits: 4 }) + ' ' + units[index]
}

/** Each dialog owns its sequence so a slower previous response cannot replace the selected request. */
export function latestUsage<T>() {
  let sequence = 0
  return async (fetch: () => Promise<T>, apply: (value: T) => void, failed: (error: unknown) => void) => {
    const current = ++sequence
    try {
      const value = await fetch()
      if (current === sequence) apply(value)
    } catch (error) {
      if (current === sequence) failed(error)
    }
  }
}

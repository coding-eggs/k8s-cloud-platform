import type { Strategy } from '@/types/workload'

export type GpuRolloutMode = 'default' | 'release' | 'custom'

export function gpuRolloutMode(strategy?: Strategy | null): GpuRolloutMode {
  if (strategy?.type === 'Recreate') return 'custom'
  const surge = strategy?.rollingUpdate?.maxSurge ?? '25%'
  const unavailable = strategy?.rollingUpdate?.maxUnavailable ?? '25%'
  if (surge === '25%' && unavailable === '25%') return 'default'
  if ((surge === '0' || surge === '0%') && unavailable === '1') return 'release'
  return 'custom'
}

export function gpuRolloutPreset(mode: Exclude<GpuRolloutMode, 'custom'>): Strategy {
  return {
    type: 'RollingUpdate',
    rollingUpdate: mode === 'release'
      ? { maxSurge: '0', maxUnavailable: '1' }
      : { maxSurge: '25%', maxUnavailable: '25%' },
  }
}

// maxSurge 百分比向上取整，maxUnavailable 向下取整。两项取整后都为 0 时可先停一个 Pod。
export function needsExtraGpuPod(strategy?: Strategy | null, count?: number | null): boolean {
  const replicas = count ?? 1
  if (replicas < 1 || strategy?.type === 'Recreate') return false
  const surge = strategy?.rollingUpdate?.maxSurge ?? '25%'
  const unavailable = strategy?.rollingUpdate?.maxUnavailable ?? '25%'
  const canStop = unavailable.endsWith('%')
    ? Math.floor(Number.parseInt(unavailable, 10) * replicas / 100)
    : Number(unavailable)
  return Number.parseInt(surge, 10) > 0 && canStop === 0
}

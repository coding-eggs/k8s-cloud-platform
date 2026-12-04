import type { MetricPoint } from '../../types/metrics'

type Sample = [number, number | null]
type Dot = { value: Sample; symbolSize: number }

export function metricLineData(points: MetricPoint[], transform: (value: number) => number, step?: number) {
  const data: Array<Sample | Dot> = []
  const maxGap = step == null ? Infinity : step * 1.5
  for (const [index, point] of points.entries()) {
    const before = points[index - 1]
    const after = points[index + 1]
    const gapBefore = before != null && point.ts - before.ts > maxGap
    if (gapBefore && step != null) data.push([(before.ts + step) * 1000, null])
    const isolated = (!before || gapBefore) && (!after || after.ts - point.ts > maxGap)
    const value: Sample = [point.ts * 1000, transform(point.value)]
    data.push(isolated || points.length === 2 ? { value, symbolSize: 6 } : value)
  }
  return data
}

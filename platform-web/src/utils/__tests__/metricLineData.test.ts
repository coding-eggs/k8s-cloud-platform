import assert from 'node:assert/strict'
import test from 'node:test'
import { metricLineData } from '../../components/workload/metricLineData.ts'

test('shows an isolated zero sample and keeps empty windows empty', () => {
  assert.deepEqual(metricLineData([], Number, 30), [])
  assert.deepEqual(metricLineData([{ ts: 10, value: 0 }], Number, 30), [{ value: [10000, 0], symbolSize: 6 }])
})

test('draws adjacent samples and breaks the line on either side of an isolated sample', () => {
  const points = [0, 30, 180, 300, 330].map(ts => ({ ts, value: 2 }))
  assert.deepEqual(metricLineData(points, v => v * 10, 30), [
    [0, 20], [30000, 20], [60000, null], { value: [180000, 20], symbolSize: 6 },
    [210000, null], [300000, 20], [330000, 20],
  ])
})

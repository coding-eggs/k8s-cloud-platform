import assert from 'node:assert/strict'
import test from 'node:test'
import { overviewCoverage } from '../overviewCoverage.ts'

test('部分命名空间被拒时只扣掉失败的行，保留集群名和具体原因', () => {
  const result = overviewCoverage([
    { clusterId: 'c1', clusterName: 'coding-cluster', namespaceCount: 4, available: true,
      namespaceErrors: { a: '无权读取配额', b: '无权读取配额', c: '读取超时' } },
    { clusterId: 'c2', namespaceCount: 3, available: true },
  ])
  assert.equal(result.total, 7)
  assert.equal(result.sampled, 4)
  assert.deepEqual(result.problems, [
    { cluster: 'coding-cluster', reason: '无权读取配额', namespaces: ['a', 'b'] },
    { cluster: 'coding-cluster', reason: '读取超时', namespaces: ['c'] },
  ])
})

test('全失败和旧版未返回具体原因时都不能显示健康或零用量', () => {
  const result = overviewCoverage([
    { clusterId: 'c1', namespaceCount: 2, available: false },
    { clusterId: 'c2', namespaceCount: 1, available: false, namespaceErrors: { a: '读取超时' } },
  ])
  assert.equal(result.sampled, 0)
  assert.equal(result.problems.length, 2)
  assert.equal(result.problems[0].cluster, 'c1')
  assert.equal(result.problems[1].reason, '读取超时')
})

test('空范围和全部成功时不产生告警', () => {
  assert.deepEqual(overviewCoverage([]), { total: 0, sampled: 0, problems: [] })
  assert.deepEqual(overviewCoverage([{ clusterId: 'c', namespaceCount: 1, available: true }]),
    { total: 1, sampled: 1, problems: [] })
})

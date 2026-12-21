import assert from 'node:assert/strict'
import test from 'node:test'
import { clusterVersion, probeMessage } from '../clusterVersions.ts'
import { compareClusters } from '../clusterComparison.ts'
import type { K8sCluster, K8sComponentStatus } from '../../types.ts'

const clusters = ['a', 'b', 'c'].map(clusterId => ({ clusterId, clusterName: clusterId, enabled: 1 } as K8sCluster))
const installed: K8sComponentStatus = {
  code: 'mesh', name: '网格', state: 'INSTALLED_HEALTHY', version: '1.2', features: [],
}

test('集群概览和对比优先使用实测和保存值，未安装不回退到历史版本', () => {
  const cluster = { ...clusters[0]!, version: 'v1.35.7', containerRuntime: 'docker', calicoVersion: '1.34',
    probedVersions: {
      version: { value: 'v1.37.4', sampledAt: 200 },
      containerRuntime: { value: 'containerd', sampledAt: 200 },
      calicoVersion: { value: '3.30.2', sampledAt: 200 },
      istioVersion: { value: null, sampledAt: 200 },
    } }
  const calico = { ...installed, code: 'calico', version: 'v3.30.3' }
  const rows = compareClusters([cluster, clusters[1]!], { a: [calico] })
  assert.equal(rows.find(r => r.key === 'version')?.values[0], 'v1.37.4')
  assert.equal(rows.find(r => r.key === 'containerRuntime')?.values[0], 'containerd')
  assert.equal(rows.find(r => r.key === 'calicoVersion')?.values[0], 'v3.30.3')
  assert.equal(rows.find(r => r.key === 'istioVersion')?.values[0], '未安装')
  assert.equal(rows.find(r => r.key === 'calico:version'), undefined)
  assert.equal(clusterVersion(cluster, 'calicoVersion', [{ ...calico, state: 'UNKNOWN' }]).value, '3.30.2')
  assert.equal(clusterVersion(cluster, 'calicoVersion', [{ ...calico, state: 'NOT_INSTALLED' }]).value, '未安装')
  assert.equal(clusterVersion(cluster, 'version', [], { serverVersion: 'v1.35.7', sampledAt: 100 }).value, 'v1.37.4')
  assert.equal(clusterVersion(cluster, 'version', [], { serverVersion: 'v1.38.0', sampledAt: 300 }).value, 'v1.38.0')
  assert.equal(clusterVersion({ ...cluster, probedVersions: {} }, 'version').value, 'v1.35.7')
  assert.match(probeMessage(['version', 'containerRuntime', 'calicoVersion']).message, /Istio 版本 未更新/)
})

test('已知版本差异与第三个集群的数据缺失同时呈现', () => {
  const rows = compareClusters(clusters, { a: [installed], b: [{ ...installed, version: '1.3' }] })
  const version = rows.find(r => r.key === 'mesh:version')!
  assert.equal(version.different, true)
  assert.equal(version.incomplete, true)
})

test('已安装配置按快照值比较，失败尝试和配方默认值不会算作已生效配置', () => {
  const replicas = { type: 'number' as const, key: 'replicas', label: '副本数', defaultValue: 1, currentValue: 2 }
  const a = { ...installed, installedChartVersion: '3.0', editableFields: [replicas] }
  const b = { ...a, editableFields: [{ ...replicas, currentValue: 3 }] }
  const c = { ...b, installedChartVersion: null }
  const config = compareClusters(clusters, { a: [a], b: [b], c: [c] }).find(r => r.key === 'mesh:setting:replicas')!
  assert.deepEqual(config.values, ['2', '3', null])
  assert.ok(config.different && config.incomplete)
})

test('未安装、未探测及未登记在比较中含义不同', () => {
  const rows = compareClusters(clusters, { a: [installed],
    b: [{ ...installed, state: 'NOT_INSTALLED' }], c: [{ ...installed, state: 'UNKNOWN' }] })
  const state = rows.find(r => r.key === 'mesh:state')!
  assert.deepEqual(state.values, ['已安装 · 健康', '未安装', null])
  assert.equal(state.different, true)
  const version = rows.find(r => r.key === 'mesh:version')!
  assert.equal(version.different, false)
  assert.equal(version.incomplete, true)
})

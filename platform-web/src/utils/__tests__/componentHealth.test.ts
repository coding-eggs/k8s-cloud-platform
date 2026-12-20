import assert from 'node:assert/strict'
import test from 'node:test'
import { healthSummary, replicaStatus } from '../componentHealth.ts'
import type { K8sComponentStatus } from '../../types.ts'

const calico: K8sComponentStatus = {
  code: 'calico', name: 'Calico', features: ['network'], state: 'INSTALLED_UNHEALTHY',
  ready: 3, desired: 4, healthIssues: [{ category: 'OFFLINE', message: '节点 gpu-node1 离线，1 个副本未就绪' }],
}

test('部分就绪时保留节点原因，全部未就绪时不宣称部分可用', () => {
  assert.equal(replicaStatus(calico), '部分可用')
  assert.equal(healthSummary(calico), '部分可用 · 节点离线')
  assert.equal(healthSummary({ ...calico, ready: 0 }), '未就绪 · 节点离线')
})

test('组件和节点同时异常时同时展示两种原因，同类原因只列一次', () => {
  const combined: K8sComponentStatus = { ...calico, healthIssues: [...calico.healthIssues!,
    { category: 'WORKLOAD', message: '镜像拉取失败' }, { category: 'WORKLOAD', message: '反复重启' }] }
  assert.equal(healthSummary(combined), '部分可用 · 节点离线 · 组件异常')
})

test('无副本和过期的探测结果单独说明', () => {
  assert.equal(replicaStatus({ ...calico, ready: 0, desired: 0, healthIssues: [] }), '无就绪副本')
  assert.equal(healthSummary({ ...calico, healthIssues: [{ category: 'STALE', message: '重新探测' }] }), '待重新探测')
  assert.equal(healthSummary({ ...calico, healthIssues: null }), '部分可用')
})

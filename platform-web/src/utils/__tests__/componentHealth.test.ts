import assert from 'node:assert/strict'
import test from 'node:test'
import { canServe, componentDimension, componentSummary, healthSummary, replicaStatus } from '../componentHealth.ts'
import type { K8sComponentStatus } from '../../types.ts'

const calico: K8sComponentStatus = {
  code: 'calico', name: 'Calico', features: ['network'], state: 'INSTALLED_UNHEALTHY',
  ready: 3, desired: 4, healthIssues: [{ category: 'OFFLINE', message: '节点 gpu-node1 离线，1 个副本未就绪' }],
}

test('组件安装依赖允许部分可用，缩到零、探测未知和未安装都阻断', () => {
  assert.equal(canServe(calico), true)
  assert.equal(canServe({ ...calico, ready: 0 }), false)
  assert.equal(canServe({ ...calico, desired: 0 }), false)
  assert.equal(canServe({ ...calico, desired: null }), false)
  assert.equal(canServe({ ...calico, state: 'UNKNOWN' }), false)
  assert.equal(canServe({ ...calico, state: 'NOT_INSTALLED' }), false)
})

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

const operator = { name: 'operator', kind: 'deployment', namespace: 'monitor', ready: 1, desired: 1 }
const exporter = { name: 'node-exporter', kind: 'daemonset', namespace: 'monitor',
  ready: 3, desired: 4, issues: calico.healthIssues }
const monitoring: K8sComponentStatus = {
  name: 'Prometheus', code: 'prometheus-operator', features: [], state: 'INSTALLED_HEALTHY',
  coreServices: [operator], nodeCoverage: [exporter],
}

test('离线节点不影响核心服务，概览和关联资源仍提示覆盖不足', () => {
  const core = componentDimension(monitoring, 'coreServices')
  assert.equal(core.label, '已就绪')
  assert.equal(core.counts, '1/1 副本')
  const coverage = componentDimension(monitoring, 'nodeCoverage')
  assert.equal(coverage.label, '部分覆盖')
  assert.equal(coverage.counts, '3/4 节点')
  assert.match(coverage.issues[0]!.message, /gpu-node1/)
  assert.equal(healthSummary(monitoring), '核心服务已就绪 · 节点部分覆盖 · 节点离线')
  assert.match(componentSummary([monitoring]), /1 个组件的节点覆盖需检查/)
  assert.doesNotMatch(componentSummary([monitoring]), /核心服务未/)
})

test('Istio 和 Calico 两项均部分覆盖时直接展示每项的节点进度，保留各项名称和原因', () => {
  for (const [first, second] of [['ztunnel', 'istio-cni-node'], ['calico-node', 'csi-node-driver']] as const) {
    const row = { ...monitoring, nodeCoverage: [{ ...exporter, name: first }, { ...exporter, name: second }] }
    const nodes = componentDimension(row, 'nodeCoverage')
    assert.equal(nodes.label, '部分覆盖')
    assert.equal(nodes.counts, '2 项各 3/4 节点')
    assert.deepEqual(nodes.items.map(i => [i.name, i.counts, i.issues[0]?.category]),
      [[first, '3/4 节点', 'OFFLINE'], [second, '3/4 节点', 'OFFLINE']])
  }
})

test('不同目标节点数和未知状态各自列出，核心服务仍按就绪项数统计', () => {
  const unknown = { ...exporter, name: 'unknown', ready: null, desired: null, issues: [] }
  const row = { ...monitoring,
    nodeCoverage: [exporter, { ...exporter, name: 'cni', ready: 1, desired: 2 }, unknown],
    coreServices: [operator, { ...operator, name: 'gateway', ready: 0 }] }
  assert.equal(componentDimension(row, 'nodeCoverage').counts, '3/4 节点、1/2 节点、1 项未知')
  assert.equal(componentDimension(row, 'coreServices').counts, '1/2 项')
  const missing = { ...unknown, name: 'missing', issues: [{ category: 'WORKLOAD' as const, message: '未找到工作负载' }] }
  assert.equal(componentDimension({ ...row, nodeCoverage: [exporter, missing] }, 'nodeCoverage').counts,
    '3/4 节点、1 项未就绪')
})

test('两项全部就绪、全部未就绪和状态未知时不混淆工作负载数与节点数', () => {
  for (const [ready, label, counts] of [
    [4, '全部覆盖', '2 项各 4/4 节点'],
    [0, '未覆盖', '2 项各 0/4 节点'],
    [null, '状态未知', '2 项未知'],
  ] as const) {
    const nodeCoverage = ['cni', 'ztunnel'].map(name => ({ ...exporter, name, ready, issues: [] }))
    const status = componentDimension({ ...monitoring, nodeCoverage }, 'nodeCoverage')
    assert.equal(status.label, label)
    assert.equal(status.counts, counts)
  }
})

test('多个 DaemonSet 各用自己的目标节点数，零目标不会掩盖其他节点的异常', () => {
  const idle = { ...exporter, name: 'wsl', ready: 0, desired: 0,
    issues: [{ category: 'CONFIG' as const, message: '没有 WSL 节点' }] }
  const row = { ...monitoring, nodeCoverage: [idle, exporter, { ...exporter, name: 'cni', ready: 4, issues: [] }] }
  const nodes = componentDimension(row, 'nodeCoverage')
  assert.equal(nodes.counts, '3/4 节点、4/4 节点')
  assert.deepEqual(nodes.items.map(item => item.counts), ['0/0 节点', '3/4 节点', '4/4 节点'])
  assert.equal(nodes.issues[0]?.category, 'OFFLINE')
  assert.equal(componentDimension({ ...row, nodeCoverage: [idle] }, 'nodeCoverage').label, '无目标节点')
  assert.equal(componentDimension({ ...row, nodeCoverage: [{ ...exporter, ready: 0, desired: 1 }] },
    'nodeCoverage').label, '未覆盖')
})

test('副本数相等但存在待更新提示时，核心服务不能展示已就绪', () => {
  const pending = { ...operator, issues: [{ category: 'PENDING' as const, message: '正在更新' }] }
  const row = { ...monitoring, coreServices: [pending], nodeCoverage: [] }
  assert.equal(componentDimension(row, 'coreServices').level, 'warning')
  assert.equal(componentDimension(row, 'nodeCoverage').label, '无需逐节点部署')
  assert.match(componentSummary([row]), /核心服务未完全就绪/)
  assert.doesNotMatch(componentSummary([row]), /节点覆盖需检查/)
})

test('未安装、探测失败和没有目标工作负载各自处理，旧版 DaemonSet 不充当核心服务', () => {
  assert.equal(componentDimension({ ...monitoring, state: 'NOT_INSTALLED' }, 'coreServices').label, '—')
  assert.equal(componentDimension({ ...monitoring, state: 'UNKNOWN' }, 'coreServices').label, '未探测')
  assert.equal(componentDimension({ ...monitoring, coreServices: [] }, 'coreServices').label, '无独立服务')
  assert.equal(componentDimension({ ...monitoring, nodeCoverage: null }, 'nodeCoverage').level, 'unknown')
  const unknown = { ...monitoring, coreServices: [{ ...operator, ready: null }] }
  assert.equal(componentDimension(unknown, 'coreServices').level, 'unknown')
  const legacy = { ...calico, workloadName: 'calico-node', workloadKind: 'daemonset' }
  assert.equal(componentDimension(legacy, 'nodeCoverage').counts, '3/4 节点')
  assert.equal(componentDimension(legacy, 'coreServices').level, 'unknown')
  assert.equal(componentDimension({ ...legacy, coreServices: null, nodeCoverage: null },
    'nodeCoverage').counts, '3/4 节点')
})

test('明确缺失的必需工作负载与读取失败都没有副本数，展示不同结果', () => {
  const missing = { ...operator, ready: null, desired: null,
    issues: [{ category: 'WORKLOAD' as const, message: '未找到预期的工作负载' }] }
  assert.equal(componentDimension({ ...monitoring, coreServices: [missing] }, 'coreServices').label, '未就绪')
  const unknown = { ...missing, issues: [{ category: 'UNKNOWN' as const, message: '读取失败' }] }
  assert.equal(componentDimension({ ...monitoring, coreServices: [unknown] }, 'coreServices').label, '状态未知')
  const absentDaemon = { ...missing, name: 'exporter', kind: 'daemonset' }
  assert.equal(componentDimension({ ...monitoring, nodeCoverage: [absentDaemon] }, 'nodeCoverage').label, '未覆盖')
})

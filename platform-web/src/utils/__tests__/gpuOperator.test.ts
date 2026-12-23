import test from 'node:test'
import assert from 'node:assert/strict'
import type { GpuOperatorPreflight, K8sComponentStatus, K8sEditableField } from '../../types.ts'
import { gpuNodeSummary, gpuAvailability, gpuControllerState, offlineGpuNodes, componentFieldStart, gpuCdiLabel, gpuRuntimeSummary, gpuFeatureLabel, gpuKubeletSummary, gpuHelmBlock, gpuRuntimeTargets, gpuWslBlock, canRecordGpuReuse } from '../gpuOperator.ts'

type GpuNode = GpuOperatorPreflight['nodes'][number]
const pending = { name: 'node1', discovery: 'PENDING', runtime: 'docker://29.8.1', resourceKeys: [] }
const wsl = {
  name: 'wsl-gpu', discovery: 'REPORTED', runtime: 'containerd://1.7.0', resourceKeys: ['deviceclass.resource.kubernetes.io/gpu-test'],
  kernelVersion: '6.6.87.2-microsoft-standard-WSL2', skipDriver: true,
}
const linux = { name: 'linux-gpu', discovery: 'DISCOVERED', runtime: 'containerd://1.7.1', resourceKeys: [] }
test('离线节点保留上报记录，在线可用数为零，旧接口缺失字段时保持未知', () => {
  const offline: GpuNode = { ...wsl, availability: 'OFFLINE' }
  const probe = { discoveredGpuNodes: 1, reportedGpuNodes: 1, availableGpuNodes: 0, nodes: [offline] } as GpuOperatorPreflight
  assert.equal(gpuAvailability(offline), '节点离线')
  assert.equal(offlineGpuNodes(probe), 'GPU 节点 wsl-gpu 离线')
  assert.equal(offlineGpuNodes({ ...probe, nodes: [{ ...offline, discovery: 'ABSENT' }] }), '')
  assert.equal(gpuNodeSummary(probe), 'GPU 节点：发现 1 · 已上报 1 · 在线可用 0')
  assert.match(gpuNodeSummary({ ...probe, availableGpuNodes: undefined }), /在线可用 未知/)
  assert.equal(gpuAvailability({ ...wsl, availability: 'CORDONED' }), '已暂停调度')
})

test('GPU Operator 部分副本就绪给出提示，升级仍按真实预检结果判断', () => {
  const ctl = { namespace: 'gpu-operator', name: 'controller', ownership: 'PLATFORM' as const,
    ready: false, readyReplicas: 1, desiredReplicas: 2 }
  assert.equal(gpuControllerState(ctl), '部分副本就绪')
  assert.equal(gpuControllerState({ ...ctl, readyReplicas: 0 }), '未就绪')
  assert.equal(gpuControllerState({ ...ctl, ready: null, readyReplicas: null }), '就绪状态未知')
  const row = { code: 'gpu-operator', featureWarning: '部分就绪', gpuPreflight: { controllers: [ctl] } } as K8sComponentStatus
  assert.equal(gpuHelmBlock(row), null)
  assert.equal(gpuHelmBlock({ ...row, gpuBlockReason: 'DRA 不可用' }), 'DRA 不可用')
})

test('DRA operator checks discovery and ownership before reuse', () => {
  const row = { code: 'gpu-operator', gpuPreflight: {
    draAvailable: true, allocationConflict: false, unknownScopes: [], controllers: [],
    operatorOwnership: 'ABSENT', releaseOwnership: 'ABSENT', nfdOwnership: 'EXTERNAL',
    pluginState: 'EXTERNAL', reportedGpuNodes: 1, discoveredGpuNodes: 1, nodes: [linux],
  }} as K8sComponentStatus
  assert.equal(gpuHelmBlock(row), null)
  assert.equal(componentFieldStart(row, {key:'nfd.enabled', defaultValue:true} as K8sEditableField), false)
  assert.ok(canRecordGpuReuse(row))
  row.gpuPreflight!.allocationConflict = true
  assert.equal(canRecordGpuReuse(row), false)
  row.gpuPreflight!.allocationConflict = false
  row.gpuPreflight!.draAvailable = false
  assert.equal(canRecordGpuReuse(row), false)
})
test('WSL uses host driver and pending CPU nodes are excluded', () => {
  const nodes: GpuNode[] = [linux, wsl, pending]
  assert.deepEqual(gpuRuntimeTargets(nodes), [linux, wsl])
  assert.equal(gpuWslBlock(nodes, true), null)
  assert.match(gpuWslBlock([{...wsl, skipDriver:false}], true)!, /Windows/)
  assert.deepEqual(gpuRuntimeTargets([pending]), [])
})

test('groups GPU runtime versions without treating defaults as live configuration', () => {
  const current = { ...linux, runtime: 'containerd://2.4.3', cdiSupport: 'ALWAYS_ENABLED' as const }
  const earlier = { ...wsl, runtime: 'containerd://2.2.1', cdiSupport: 'DEFAULT_ENABLED' as const }
  assert.deepEqual(gpuRuntimeSummary([current, { ...current, name: 'gpu2' }, earlier, pending]), [
    'containerd 2.4.3 · CDI 始终开启（2 个节点）',
    'containerd 2.2.1 · CDI 默认开启，实际配置未验证（1 个节点）',
  ])
  assert.match(gpuCdiLabel({ ...linux, cdiSupport: 'DEFAULT_DISABLED' }), /默认关闭/)
  assert.match(gpuCdiLabel({ ...linux, cdiSupport: 'UNSUPPORTED' }), /不支持/)
  assert.match(gpuCdiLabel(linux), /无法按版本判断/)
  assert.deepEqual(gpuRuntimeSummary([pending]), [])
})

test('reports only observed kubelet feature states and keeps unknown distinct from disabled', () => {
  const probe = {nodes: [pending, linux, wsl]} as GpuOperatorPreflight
  assert.equal(gpuFeatureLabel(null), '未读取到状态')
  assert.equal(gpuFeatureLabel(false), '已关闭')
  assert.equal(gpuFeatureLabel(true), '已开启')
  assert.equal(gpuKubeletSummary(probe), '2 个未验证')
  probe.kubeletDraExtendedResource = { [linux.name]: true, [pending.name]: false }
  assert.equal(gpuKubeletSummary(probe), '1 个已开启，1 个未验证')
  probe.kubeletDraExtendedResource[wsl.name] = false
  assert.equal(gpuKubeletSummary(probe), '1 个已开启，已关闭 · wsl-gpu')
  probe.nodes = [pending]
  assert.equal(gpuKubeletSummary(probe), '暂无待检查的 GPU 节点')
})

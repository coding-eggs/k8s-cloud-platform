import test from 'node:test'
import assert from 'node:assert/strict'
import type { GpuOperatorPreflight, K8sComponentStatus, K8sEditableField } from '../../types.ts'
import { componentFieldStart, gpuHelmBlock, gpuRuntimeTargets, gpuWslBlock, canRecordGpuReuse } from '../gpuOperator.ts'

type GpuNode = GpuOperatorPreflight['nodes'][number]
const pending = { name: 'node1', discovery: 'PENDING', runtime: 'docker://29.8.1', resourceKeys: [] }
const wsl = {
  name: 'wsl-gpu', discovery: 'REPORTED', runtime: 'containerd://1.7.0', resourceKeys: ['deviceclass.resource.kubernetes.io/gpu-test'],
  kernelVersion: '6.6.87.2-microsoft-standard-WSL2', skipDriver: true,
}
const linux = { name: 'linux-gpu', discovery: 'DISCOVERED', runtime: 'containerd://1.7.1', resourceKeys: [] }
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
})

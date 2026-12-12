import test from 'node:test'
import assert from 'node:assert/strict'
import type { K8sComponentStatus, K8sEditableField } from '../../types.ts'
import { componentFieldStart, gpuHelmBlock, showGpuField } from '../gpuOperator.ts'

function gpuRow(mode?: 'CONTAINERD' | 'CRIO' | 'HOST') {
  return { code: 'gpu-operator', gpuToolkitMode: mode, gpuPreflight: { nodes: [
    { name: 'node1', discovery: 'PENDING', runtime: 'docker://29.8.1' },
  ] } } as K8sComponentStatus
}

test('unconfirmed Docker hardware cannot default to a containerd Toolkit rollout', () => {
  const field = { key: 'toolkit.enabled', defaultValue: true } as K8sEditableField
  assert.equal(componentFieldStart(gpuRow('HOST'), field), false)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD'), field), true)
  assert.equal(componentFieldStart(gpuRow('CRIO'), field), true)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD'), { ...field, currentValue: false }), false)
})

test('a preflight from a server without runtime policy must be refreshed before applying', () => {
  assert.ok(gpuHelmBlock(gpuRow()))
  assert.equal(gpuHelmBlock(gpuRow('HOST')), null)
})

test('only a managed containerd Toolkit shows or submits the host paths', () => {
  for (const key of ['containerdConfig', 'containerdSocket']) {
    assert.equal(showGpuField(key, 'CONTAINERD', true), true)
    assert.equal(showGpuField(key, 'CONTAINERD', false), false)
    assert.equal(showGpuField(key, 'HOST', true), false)
    assert.equal(showGpuField(key, 'CRIO', true), false)
  }
  assert.equal(showGpuField('driver.enabled', 'HOST', false), true)
})

import test from 'node:test'
import assert from 'node:assert/strict'
import type { GpuOperatorPreflight, K8sComponentStatus, K8sEditableField } from '../../types.ts'
import { componentFieldStart, gpuHelmBlock, gpuToolkitTargets, gpuWslBlock, showGpuField } from '../gpuOperator.ts'

type GpuNode = GpuOperatorPreflight['nodes'][number]
const pending = { name: 'node1', discovery: 'PENDING', runtime: 'docker://29.8.1', resourceKeys: [] }
const wsl = {
  name: 'wsl-gpu', discovery: 'REPORTED', runtime: 'containerd://1.7.0', resourceKeys: ['nvidia.com/gpu'],
  kernelVersion: '6.6.87.2-microsoft-standard-WSL2', skipDriver: true, skipToolkit: true,
}
const linux = { name: 'linux-gpu', discovery: 'DISCOVERED', runtime: 'containerd://1.7.1', resourceKeys: [] }
const external = { observed: 'EXTERNAL', expected: 'EXTERNAL' }
const toolkit = { key: 'toolkit.enabled', defaultValue: true } as K8sEditableField

function gpuRow(mode?: K8sComponentStatus['gpuToolkitMode'], nodes: GpuNode[] = [pending]) {
  return { code: 'gpu-operator', gpuToolkitMode: mode, gpuPreflight: { nodes } } as K8sComponentStatus
}

test('unconfirmed Docker hardware cannot default to a containerd Toolkit rollout', () => {
  assert.equal(componentFieldStart(gpuRow('HOST'), toolkit), false)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD'), toolkit), true)
  assert.equal(componentFieldStart(gpuRow('CRIO'), toolkit), true)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD'), { ...toolkit, currentValue: false }), false)
})

test('AUTO keeps Toolkit enabled for future GPUs without changing a saved choice', () => {
  const row = gpuRow('AUTO', [pending, { ...wsl, toolkit: external }])
  assert.equal(componentFieldStart(row, { ...toolkit, defaultValue: false }), true)
  assert.equal(componentFieldStart(row, { ...toolkit, currentValue: false }), false)
  assert.equal(componentFieldStart(row, { ...toolkit, key: 'driver.enabled', currentValue: false }), false)
  assert.equal(gpuHelmBlock(row), null)
})

test('runtime selection ignores pending CPU nodes once any GPU is found, even a skipped WSL GPU', () => {
  assert.deepEqual(gpuToolkitTargets([pending]), [pending])
  assert.deepEqual(gpuToolkitTargets([pending, wsl]), [])
  assert.deepEqual(gpuToolkitTargets([pending, wsl, linux]), [linux])
  assert.deepEqual(gpuToolkitTargets([{ ...pending, discovery: 'ABSENT' }]), [])
  for (const evidence of [{ driver: external }, { toolkit: { ...external, observed: 'CONFLICT' } }]) {
    const node = { ...linux, ...evidence, discovery: 'PENDING' }
    assert.deepEqual(gpuToolkitTargets([pending, node]), [node])
  }
})

test('only default to preinstalled Toolkit when every non-skipped candidate has evidence', () => {
  const host = { ...linux, toolkit: external }
  assert.equal(componentFieldStart(gpuRow('CONTAINERD', [wsl, host]), toolkit), false)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD', [pending, wsl, host]), toolkit), true)
  assert.equal(componentFieldStart(gpuRow('CONTAINERD', [host]), { ...toolkit, currentValue: true }), true)
})

test('WSL requires only the labels corresponding to enabled components on GPU targets', () => {
  const uncovered = { ...wsl, kernelVersion: 'microsoft-wsl2', skipDriver: false, skipToolkit: false }
  assert.equal(gpuWslBlock([wsl, linux], true, true), null)
  assert.equal(gpuWslBlock([uncovered], false, false), null)
  assert.equal(gpuWslBlock([{ ...uncovered, discovery: 'PENDING' }], true, true), null)
  const preparing = { ...uncovered, discovery: 'PENDING', wslGpuHint: true }
  assert.match(gpuWslBlock([preparing], true, true) ?? '', /gpu\.deploy\.driver=false/)
  assert.equal(gpuWslBlock([{ ...uncovered, skipDriver: true }], true, false), null)
  assert.equal(gpuWslBlock([{ ...uncovered, skipToolkit: true }], false, true), null)
  const missingDriver = gpuWslBlock([{ ...uncovered, skipToolkit: true }], true, true) ?? ''
  assert.match(missingDriver, /wsl-gpu.*nvidia\.com\/gpu\.deploy\.driver=false/)
  assert.doesNotMatch(missingDriver, /container-toolkit/)
  const missingToolkit = gpuWslBlock([{ ...uncovered, discovery: 'PENDING', driver: external }], false, true) ?? ''
  assert.match(missingToolkit, /wsl-gpu.*nvidia\.com\/gpu\.deploy\.container-toolkit=false/)
  assert.doesNotMatch(missingToolkit, /deploy\.driver/)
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
    assert.equal(showGpuField(key, 'AUTO', true), false)
    assert.equal(showGpuField(key, 'CRIO', true), false)
  }
  assert.equal(showGpuField('driver.enabled', 'HOST', false), true)
})

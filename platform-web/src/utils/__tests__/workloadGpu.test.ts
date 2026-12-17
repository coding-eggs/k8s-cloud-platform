import { test } from 'node:test'
import assert from 'node:assert/strict'
import { applyGpuPlacement, changeGpuKey, gpuQuantityError, openGpuPlacement, readGpuDraft } from '../workloadGpu.ts'
import type { ApprovedGpuSpec, PodTemplate } from '../../api/workloadGpu.ts'

const key = 'nvidia.com/gpu'
const base: ApprovedGpuSpec = {
  specId: 'rtx-4090-24gb', product: 'RTX-4090', nominalGb: 24, resourceKey: key,
  mode: 'ADMISSION', hard: 1, used: 1, remaining: 0,
  officialStatuses: ['UNLISTED'], validationStatuses: ['PASSED'],
  selectors: ['east', 'west'].map(pool => ({ pool, product: 'RTX-4090', mode: 'whole' })),
}
const terms = ['batch', 'training'].map(value => ({
  matchExpressions: [{ key: 'team', operator: 'In', values: [value] }],
}))

function template(): PodTemplate {
  return {
    labels: { app: 'worker' }, annotations: { description: 'owned' },
    spec: {
      containers: [{ name: 'trainer', image: 'local', resources: {
        limits: { cpu: 1, [key]: 2, 'corp.example/fpga': 4 }, requests: { [key]: 2 },
      } }],
      initContainers: [{ name: 'prepare', image: 'local', resources: { limits: { [key]: 1 } } }],
      nodeSelector: { arch: 'amd64' },
      affinity: { nodeAffinity: { required: { nodeSelectorTerms: structuredClone(terms) } },
        podAffinity: { required: [{ topologyKey: 'zone', matchLabels: { app: 'db' } }] } },
    },
  }
}

test('selecting an exhausted SKU preserves its identity and intersects every pool with every existing term', () => {
  const p = template()
  applyGpuPlacement(p, base)
  assert.equal(p.labels?.['platform.io/gpu-spec'], base.specId)
  assert.equal(p.spec.affinity?.nodeAffinity?.required?.nodeSelectorTerms.length, 4)
  assert.deepEqual(p.spec.nodeSelector, { arch: 'amd64' })
  const roundTrip = JSON.parse(JSON.stringify(p))
  assert.equal(openGpuPlacement(roundTrip), key)
  assert.deepEqual(roundTrip.spec, template().spec)
  assert.deepEqual(roundTrip.annotations, { description: 'owned' })
})

test('reopening a managed template removes old automatic pool terms while preserving explicit placement', () => {
  const p = template()
  const pool = 'platform.node-restriction.kubernetes.io/gpu-pool'
  const hardware = { 'nvidia.com/gpu.product': 'NVIDIA-GeForce-RTX-4090', 'nvidia.com/gpu.sharing-strategy': 'none' }
  p.spec.nodeSelector = { [pool]: 'east' }
  applyGpuPlacement(p, { ...base, selectors: [{ ...hardware, [pool]: 'east' }] })
  assert.equal(openGpuPlacement(p), key)
  applyGpuPlacement(p, { ...base, selectors: [hardware] })
  assert.deepEqual(p.spec.nodeSelector, { [pool]: 'east' })
  const branches = p.spec.affinity!.nodeAffinity!.required!.nodeSelectorTerms
  assert.equal(branches.length, terms.length)
  for (const branch of branches) {
    assert.equal(branch.matchExpressions?.some(e => e.key === pool), false)
    assert.equal(branch.matchExpressions?.some(e => e.key === 'nvidia.com/gpu.product'), true)
  }
})

test('independent key switch and clear preserve CPU, custom resources and explicit request equality', () => {
  const p = template()
  changeGpuKey(p, key, 'vendor.io/a100')
  assert.deepEqual(p.spec.containers[0]!.resources, {
    limits: { cpu: 1, 'corp.example/fpga': 4, 'vendor.io/a100': 2 }, requests: { 'vendor.io/a100': 2 },
  })
  assert.deepEqual(p.spec.initContainers?.[0]?.resources?.limits, { 'vendor.io/a100': 1 })
  changeGpuKey(p, 'vendor.io/a100', undefined)
  assert.deepEqual(p.spec.containers[0]!.resources?.limits, { cpu: 1, 'corp.example/fpga': 4 })
  assert.deepEqual(p.spec.initContainers?.[0]?.resources?.limits, {})
})

test('conflicting keys and shared or unidentified pools cannot be selected', () => {
  const p = template()
  p.spec.nodeSelector = { mode: 'shared' }
  assert.throws(() => applyGpuPlacement(p, base), /冲突/)
  assert.deepEqual(p.labels, { app: 'worker' })
  assert.throws(() => applyGpuPlacement(p, { ...base, selectors: [] }), /补齐/)
  assert.throws(() => changeGpuKey(p, key, 'corp.example/fpga'), /trainer/)
  assert.equal(p.spec.containers[0]!.resources?.limits?.[key], 2)
})

test('an externally edited hard constraint survives reopening', () => {
  const p = template()
  applyGpuPlacement(p, base)
  const current = p.spec.affinity!.nodeAffinity!.required!.nodeSelectorTerms
  current[0]!.matchExpressions!.push({ key: 'zone', operator: 'In', values: ['unique'] })
  assert.equal(openGpuPlacement(p), key)
  assert.deepEqual(p.spec.affinity!.nodeAffinity!.required!.nodeSelectorTerms, current)
})

test('native templates display their selected SKU without rewriting user placement', () => {
  const p = template()
  p.labels = { 'platform.io/gpu-spec': base.specId }
  const before = structuredClone(p)
  assert.deepEqual(readGpuDraft(p), { id: base.specId, key, native: true })
  assert.deepEqual(p, before)
})

test('old zero GPU values reopen with no request and preserve other resources', () => {
  const p = template()
  const zero = { [key]: 0, cpu: 2 }
  p.spec.containers[0]!.resources = { limits: { ...zero }, requests: { ...zero } }
  p.spec.initContainers = []
  applyGpuPlacement(p, base)
  assert.deepEqual(readGpuDraft(p), { id: '', native: false })
  assert.deepEqual(p.spec.containers[0]!.resources, { limits: { cpu: 2 }, requests: { cpu: 2 } })
  assert.deepEqual(p.labels, { app: 'worker' })
})

test('GPU quantity validation handles fractional, request-only, mismatched and empty values', () => {
  for (const [req, lim] of [[1, undefined], [1, 2], [undefined, 0.5], [undefined, 0], [0, 2]]) {
    const resources = { limits: lim == null ? {} : { [key]: lim }, requests: req == null ? {} : { [key]: req } }
    assert.match(gpuQuantityError(resources), /limit/)
  }
  assert.equal(gpuQuantityError({ limits: { [key]: 1 } }), '')
  assert.equal(gpuQuantityError({ requests: { 'vendor.io/vgpu': 1 } }), '')
  assert.equal(gpuQuantityError({}), '')
})

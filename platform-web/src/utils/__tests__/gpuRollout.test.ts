import { test } from 'node:test'
import assert from 'node:assert/strict'
import { gpuRolloutMode, gpuRolloutPreset, needsExtraGpuPod } from '../gpuRollout.ts'

test('GPU presets distinguish one pod from one percent', () => {
  assert.equal(gpuRolloutMode(), 'default')
  for (const mode of ['default', 'release'] as const) {
    assert.equal(gpuRolloutMode(gpuRolloutPreset(mode)), mode)
  }
  const release = gpuRolloutPreset('release')
  assert.deepEqual(release.rollingUpdate, { maxSurge: '0', maxUnavailable: '1' })
  assert.equal(needsExtraGpuPod(release, 1), false)
  assert.equal(gpuRolloutMode({ rollingUpdate: { maxSurge: '0', maxUnavailable: '1%' } }), 'custom')
  assert.equal(gpuRolloutMode({ type: 'Recreate' }), 'custom')
})

test('only warn for a required overlap after rounding at the requested replica count', () => {
  assert.equal(needsExtraGpuPod(null, 0), false)
  assert.equal(needsExtraGpuPod(null, 1), true)
  assert.equal(needsExtraGpuPod(null, 3), true)
  assert.equal(needsExtraGpuPod(null, 4), false)
  assert.equal(needsExtraGpuPod({ type: 'Recreate' }, 1), false)
  const check = (maxSurge: string, maxUnavailable: string) =>
    needsExtraGpuPod({ rollingUpdate: { maxSurge, maxUnavailable } }, 2)
  assert.equal(check('1%', '49%'), true)
  assert.equal(check('1', '50%'), false)
  assert.equal(check('1', '1'), false)
  assert.equal(check('0', '1%'), false)
})

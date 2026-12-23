import assert from 'node:assert/strict'
import test from 'node:test'
import { mayTolerateControlPlane } from '../controlPlaneScheduling.ts'

test('warn for the current and legacy control-plane toleration keys and wildcard Exists', () => {
  for (const key of ['node-role.kubernetes.io/control-plane', 'node-role.kubernetes.io/master']) {
    assert.equal(mayTolerateControlPlane({ key, operator: 'Equal', value: '' }), true)
    assert.equal(mayTolerateControlPlane({ key, operator: 'Exists' }), true)
  }
  assert.equal(mayTolerateControlPlane({ operator: 'Exists' }), true)
  assert.equal(mayTolerateControlPlane({ key: ' ', operator: 'Exists', effect: 'NoSchedule' }), true)
  assert.equal(mayTolerateControlPlane({ key: 'nvidia.com/gpu', operator: 'Exists' }), false)
  assert.equal(mayTolerateControlPlane({ key: '', operator: 'Equal' }), false)
})

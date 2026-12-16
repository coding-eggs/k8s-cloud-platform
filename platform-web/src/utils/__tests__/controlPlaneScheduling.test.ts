import assert from 'node:assert/strict'
import test from 'node:test'
import { controlPlaneSchedulingChange, mayTolerateControlPlane } from '../controlPlaneScheduling.ts'

test('cluster creation defaults to denying tenant scheduling on the control plane', () => {
  assert.deepEqual(controlPlaneSchedulingChange(undefined, false), { allowTenantControlPlaneScheduling: false })
  assert.deepEqual(controlPlaneSchedulingChange(undefined, true), { allowTenantControlPlaneScheduling: true })
})

test('edit does not overwrite an unchanged setting and sends an explicit false to revoke access', () => {
  assert.deepEqual(controlPlaneSchedulingChange(false, false), {})
  assert.deepEqual(controlPlaneSchedulingChange(true, true), {})
  assert.deepEqual(controlPlaneSchedulingChange(true, false), { allowTenantControlPlaneScheduling: false })
  assert.deepEqual(controlPlaneSchedulingChange(false, true), { allowTenantControlPlaneScheduling: true })
})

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

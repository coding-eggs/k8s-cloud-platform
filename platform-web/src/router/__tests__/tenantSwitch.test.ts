import test from 'node:test'
import assert from 'node:assert/strict'
import { reactive, ref } from 'vue'
import { tenantSwitchPath, useTenantApplicationId } from '../tenantSwitch.ts'

test('switching tenants drops application and service deep links but keeps ordinary pages', () => {
  for (const route of ['application-detail', 'application-service']) {
    assert.equal(tenantSwitchPath('tenant-a', 'tenant-b', route), '/applications')
    assert.equal(tenantSwitchPath('', 'tenant-b', route), '/overview')
    assert.equal(tenantSwitchPath('tenant-a', '', route), '/overview')
  }
  for (const route of ['applications', 'workloads', 'overview', undefined]) {
    assert.equal(tenantSwitchPath('tenant-a', 'tenant-b', route), undefined)
  }
})

test('a tenant switch invalidates the active ID for polling and pending application responses', () => {
  const route = reactive({ params: { id: 'app-a' } })
  const tenant = ref<string | undefined>('tenant-a')
  const id = useTenantApplicationId(route, () => tenant.value)
  assert.equal(id.value, 'app-a')
  route.params.id = 'app-b'
  const inFlight = id.value
  assert.equal(inFlight, 'app-b')
  tenant.value = 'tenant-b'
  assert.equal(id.value, '')
  assert.notEqual(id.value, inFlight)
  route.params.id = 'app-c'
  assert.equal(id.value, '')
})

test('platform administration still resolves application IDs without a tenant token', () => {
  const tenant = ref<string>()
  const id = useTenantApplicationId({ params: { id: 'app-a' } }, () => tenant.value)
  assert.equal(id.value, 'app-a')
  tenant.value = 'tenant-b'
  assert.equal(id.value, '')
})

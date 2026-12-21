import assert from 'node:assert/strict'
import test from 'node:test'
import { canRetryAllocation, canRetryRecovery, canDestroyNamespace, deletionTiming, hasNamespaceDestroyPermission } from '../namespaceRecovery.ts'

const admin = { currentTenant: null, has: () => true }

test('只有平台视图同时具备预览与销毁权限时才展示删除入口', () => {
  assert.equal(hasNamespaceDestroyPermission(admin), true)
  assert.equal(canDestroyNamespace({ ...admin, currentTenant: 'tenant-a' }, 'ACTIVE'), false)
  for (const missing of ['platform:namespace:reclaim', 'platform:namespace:destroy']) {
    assert.equal(canDestroyNamespace({ ...admin, has: code => code !== missing }, 'EXPIRED'), false)
  }
})

test('使用中、已到期、已停止和分配失败的空间允许直接确认删除，处理中和未知状态不能删除', () => {
  for (const state of ['ACTIVE', 'EXPIRED', 'STOPPED', 'ALLOCATION_FAILED']) assert.equal(canDestroyNamespace(admin, state), true)
  for (const state of ['STOPPING', 'DELETING', 'RESTORING', 'UNKNOWN', undefined]) {
    assert.equal(canDestroyNamespace(admin, state), false)
  }
})

test('删除提示区分永久分配、提前退出和到期回收', () => {
  assert.equal(deletionTiming(null), 'permanent')
  assert.equal(deletionTiming(undefined), 'permanent')
  assert.equal(deletionTiming(Date.now() + 86_400_000), 'early')
  assert.equal(deletionTiming(Date.now()), 'expired')
  assert.equal(deletionTiming(0), 'expired')
})

test('只允许重试已到期或已在处理的回收任务', () => {
  assert.equal(canRetryRecovery({ lifecycle: 'ACTIVE', expiresAt: 100 }, 99), false)
  assert.equal(canRetryRecovery({ lifecycle: 'ACTIVE', expiresAt: 100 }, 100), true)
  assert.equal(canRetryRecovery({ lifecycle: 'ACTIVE' }), false)
  for (const lifecycle of ['RESTORING','DELETING','STOPPING']) assert.equal(canRetryRecovery({ lifecycle }), true)
})

test('原申请走审批重试，手工分配仅失败或超时可以重试', () => {
  assert.equal(canRetryAllocation({ lifecycle: 'ALLOCATION_FAILED', requested: true }), false)
  assert.equal(canRetryAllocation({ lifecycle: 'ALLOCATION_FAILED', requested: false }), true)
  const row = { lifecycle: 'ALLOCATING', requested: false, lifecycleAttemptAt: 100 }
  assert.equal(canRetryAllocation(row, 500), false)
  assert.equal(canRetryAllocation(row, 600101), true)
})

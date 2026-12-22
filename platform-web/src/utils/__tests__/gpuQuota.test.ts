import test from 'node:test'
import assert from 'node:assert/strict'
import { canRequest, gpuAllocationReason, gpuLimitError, gpuRequestError } from '../gpuQuota.ts'

const spec = { mode: 'DRA', hard: 1, allocatable: 2 }

test('管理员按集群总量设置上限，允许置零，未知或超量时拒绝新增', () => {
  assert.equal(gpuLimitError(2, 2), '')
  assert.equal(gpuLimitError(0, null), '')
  assert.match(gpuLimitError(3, 2), /最多可设置 2 张/)
  assert.match(gpuLimitError(1, null), /无法确认/)
  assert.ok(gpuLimitError(1.5, 2))
  assert.ok(gpuLimitError(-1, 2))
})

test('新建与扩容按目标总量校验，相同规格可在不同命名空间分别申请', () => {
  assert.equal(gpuRequestError({ ...spec, hard: null }, 2), '')
  assert.equal(gpuRequestError(spec, 2), '')
  assert.ok(gpuRequestError(spec, 1))
  assert.ok(gpuRequestError(spec, 3))
  assert.ok(gpuRequestError(undefined, 1))
  assert.equal(canRequest(spec), true)
  for (const allocatable of [null, 0, 1]) {
    assert.equal(canRequest({ ...spec, allocatable }), false)
    assert.ok(gpuRequestError({ ...spec, allocatable }, 2))
  }
})

test('缩容后拦截超量审批，允许重试确认已写入的目标', () => {
  const current = { ...spec, allocatable: 1, hard: 2 }
  assert.ok(gpuRequestError(current, 2))
  assert.equal(gpuRequestError(current, 2, true), '')
  assert.ok(gpuRequestError(current, 3, true))
  assert.ok(gpuRequestError({ ...current, mode: 'UNAVAILABLE' }, 2, true))
})

test('分配 GPU 配额取决于 DRA 设备供给，与已使用张数无关', () => {
  assert.equal(gpuAllocationReason({ ...spec, hard: 2 }), '')
  assert.match(gpuAllocationReason({ ...spec, allocatable: null }), /无法确认/)
  assert.match(gpuAllocationReason({ ...spec, allocatable: 0 }), /DRA/)
  assert.match(gpuAllocationReason({ ...spec, mode: 'UNAVAILABLE' }), /DeviceClass/)
})

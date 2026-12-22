import assert from 'node:assert/strict'
import test from 'node:test'
import { dependencyModes } from '../dependencyUtil.ts'

test('应用写权限不包含中间件读权限时允许直接添加外部连接', () => {
  assert.deepEqual(dependencyModes(false), { initial: 'EXTERNAL', allowed: ['EXTERNAL'] })
  assert.deepEqual(dependencyModes(true), { initial: 'CREATE', allowed: ['CREATE', 'BIND', 'EXTERNAL'] })
})

test('复制的中间件依赖不能因为缺少读权限而变成外部连接', () => {
  assert.deepEqual(dependencyModes(false, 'DEPENDENCY'), { initial: 'BIND', allowed: [] })
  assert.deepEqual(dependencyModes(true, 'DEPENDENCY'), { initial: 'BIND', allowed: ['CREATE', 'BIND'] })
  for (const allowed of [false, true]) {
    assert.deepEqual(dependencyModes(allowed, 'EXTERNAL'), { initial: 'EXTERNAL', allowed: ['EXTERNAL'] })
  }
})

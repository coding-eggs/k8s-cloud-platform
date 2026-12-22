import assert from 'node:assert/strict'
import test from 'node:test'
import { supportsUserManagement } from '../users.ts'

test('Kafka 的用户页签不依赖创建表单的鉴权开关', () => {
  for (const flag of [undefined, false, true]) {
    assert.equal(supportsUserManagement('kafka', flag), true)
  }
})

test('只有开启鉴权的 Milvus 才能管理用户，其他类型按支持范围显示', () => {
  assert.equal(supportsUserManagement('milvus'), false)
  assert.equal(supportsUserManagement('milvus', false), false)
  assert.equal(supportsUserManagement('milvus', true), true)
  for (const code of ['mysql', 'postgresql', 'redis', 'rabbitmq', 'elasticsearch']) {
    assert.equal(supportsUserManagement(code, false), true)
  }
  assert.equal(supportsUserManagement('nacos', true), false)
  assert.equal(supportsUserManagement(undefined), false)
})

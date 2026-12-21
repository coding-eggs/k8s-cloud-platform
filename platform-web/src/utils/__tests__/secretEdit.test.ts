import test from 'node:test'
import assert from 'node:assert/strict'
import { secretChanges } from '../secretEdit.ts'

test('保留的键与掩码不进入提交数据，只有显式删除的键会被移除', () => {
  const delta = secretChanges([
    { key: 'username', value: '******', keep: true },
    { key: 'password', value: 'new', existing: true },
  ], ['username', 'password', 'obsolete'], ['username', 'password'], false)
  assert.deepEqual({ ...delta.data }, { password: 'new' })
  assert.deepEqual(delta.removedKeys, ['obsolete'])
})

test('没有详情权限时仅更新指定键，不能推断删除其他键', () => {
  const delta = secretChanges([{ key: 'password', value: 'new' }], ['other'], ['username'], true)
  assert.deepEqual(delta.removedKeys, [])
  assert.deepEqual(Object.keys(delta.data), ['password'])
})

test('拒绝重复键、意外清空原值或删除必需键', () => {
  const row = { key: 'name', value: 'value' }
  assert.throws(() => secretChanges([row, row], [], [], false), /重复/)
  assert.throws(() => secretChanges([{ ...row, existing: true, value: '' }], [], [], false), /新值/)
  assert.throws(() => secretChanges([], ['name'], ['name'], false), /必需/)
})

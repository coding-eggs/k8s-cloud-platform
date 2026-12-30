import test from 'node:test'
import assert from 'node:assert/strict'
import { secretChanges } from '../secretEdit.ts'
import { canUseSecret, copySecretUse, protectedSecret, workloadSecretOptions } from '../secretUsage.ts'

test('自建 Secret 可按键或整组注入、挂载和投射，托管凭据保留原用途', () => {
  const purposes = ['GENERAL', 'REFERENCE', 'USER_TLS', 'USER_PULL', 'TLS', 'PULL', 'DEPENDENCY', 'BLOCKED'] as const
  const options = workloadSecretOptions(purposes.map(purpose => ({ name: purpose, purpose })))
  const userSecrets = ['GENERAL', 'REFERENCE', 'USER_TLS', 'USER_PULL']
  assert.deepEqual(options.secrets, userSecrets)
  assert.deepEqual(options.keySecrets, [...userSecrets, 'DEPENDENCY'])
  assert.deepEqual(options.fileSecrets, [...userSecrets, 'TLS'])
  assert.deepEqual(options.pullSecrets, ['PULL', 'USER_PULL'])
  for (const purpose of purposes) {
    assert.equal(canUseSecret({ purpose }, 'gateway'), ['TLS', 'USER_TLS'].includes(purpose))
    assert.equal(protectedSecret({ name: 'test', purpose }), !['GENERAL', 'USER_TLS', 'USER_PULL'].includes(purpose))
  }
  assert.equal(protectedSecret({ name: 'platform-registry-pull', purpose: 'USER_PULL' }), true)
  assert.equal(protectedSecret({ name: 'unknown' }), true)
})

test('应用复制时环境变量和文件都允许自建 Secret，托管证书和拉取凭据不混入环境变量', () => {
  const use = (path: string, kind = 'SECRET') => copySecretUse({ path, kind })
  for (const purpose of ['GENERAL', 'REFERENCE', 'USER_TLS', 'USER_PULL'] as const) {
    assert.equal(canUseSecret({ purpose }, use('env[OPENAI_API_KEY].secretName')), true)
    assert.equal(canUseSecret({ purpose }, use('volumes[data].secret.secretName')), true)
    assert.equal(canUseSecret({ purpose }, use('imagePullSecrets[0]', 'IMAGE_PULL_SECRET')), purpose === 'USER_PULL')
  }
  assert.equal(canUseSecret({ purpose: 'TLS' }, use('env[TLS].secretName')), false)
  assert.equal(canUseSecret({ purpose: 'TLS' }, use('volumes[tls].secret.secretName')), true)
  assert.equal(canUseSecret({ purpose: 'PULL' }, use('imagePullSecrets[0]', 'IMAGE_PULL_SECRET')), true)
  assert.equal(canUseSecret({ purpose: 'PULL' }, 'env'), false)
  assert.equal(canUseSecret({ purpose: 'DEPENDENCY' }, 'env'), false)
  for (const target of ['env', 'workloadEnvKey', 'file', 'pull', 'gateway'] as const) {
    assert.equal(canUseSecret({ purpose: 'BLOCKED' }, target), false)
    assert.equal(canUseSecret({}, target), false)
  }
})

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

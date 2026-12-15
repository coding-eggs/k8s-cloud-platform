import test from 'node:test'
import assert from 'node:assert/strict'
import type { VolumeDef } from '../../types/workload.ts'
import { planTlsMount, usableCertificate } from '../tlsMount.ts'

const cert = { ready: true, secretName: 'web.example-tls' }
const main = { label: '主容器' }
const path = '/etc/tls'
const defaultName = 'tls-web-example-tls'
const volume: VolumeDef = { type: 'secret', name: defaultName, secret: { secretName: cert.secretName } }
const mount = { name: defaultName, readOnly: true, mountPath: path }

test('使用 Secret 名生成合法卷名，整个目录只读挂载，不提交证书、私钥或 subPath', () => {
  const row = { ...cert, name: 'different-certificate-name', dnsNames: ['test.example.com'] }
  assert.deepEqual(planTlsMount(row, ' /etc/tls ', 0, [main]), { volume, mount, index: 0 })
})

test('未就绪、缺少 Secret 名和失效的目标容器都无法挂载', () => {
  for (const row of [{ ...cert, ready: false }, { ...cert, secretName: '  ' }]) {
    assert.equal(usableCertificate(row), false)
    assert.equal(typeof planTlsMount(row, path, 0, [main]), 'string')
  }
  assert.equal(typeof planTlsMount(cert, path, 1, [main]), 'string')
})

test('容器独立检查路径，其他容器可以使用同一个完整 Secret 卷，且不修改表单', () => {
  const targets = [{ ...main, mounts: [mount] }, { label: 'sidecar' }]
  const before = structuredClone(targets)
  assert.equal(typeof planTlsMount(cert, path, 0, targets, [volume]), 'string')
  assert.deepEqual(planTlsMount(cert, path, 1, targets, [volume]), { index: 1, mount })
  assert.deepEqual(targets, before)
})

test('已有部分 items 映射或同名其他卷时安全创建新卷，保留原配置', () => {
  const mapped: VolumeDef = {
    ...volume, secret: { secretName: cert.secretName, items: [{ key: 'tls.crt', path: 'cert.pem' }] },
  }
  const all: VolumeDef[] = [mapped, { type: 'emptyDir', name: defaultName + '-2', emptyDir: {} }]
  const before = structuredClone(all)
  const target = { label: 'sidecar', mounts: [{ name: defaultName + '-4', mountPath: '/app' }] }
  const result = planTlsMount(cert, path, 0, [main, target], all, [defaultName + '-3'])
  assert.deepEqual(result, {
    index: 0, volume: { ...volume, name: defaultName + '-5' }, mount: { ...mount, name: defaultName + '-5' },
  })
  assert.deepEqual(all, before)
})

test('不会复用与 PVC 模板同名的卷，也不会复用重名不明确的已有卷', () => {
  const expected = { index: 0, volume: { ...volume, name: defaultName + '-2' }, mount: { ...mount, name: defaultName + '-2' } }
  assert.deepEqual(planTlsMount(cert, path, 0, [main], [volume], [defaultName]), expected)
  assert.deepEqual(planTlsMount(cert, path, 0, [main], [volume, volume]), expected)
})

test('很长的 Secret 名产生不超过 63 字符且可去重的 DNS 标签卷名', () => {
  const long = { ...cert, secretName: 'a'.repeat(58) + '.b'.repeat(20) }
  const result = planTlsMount(long, path, 0, [main], [], ['tls-' + 'a'.repeat(58)])
  assert.notEqual(typeof result, 'string')
  if (typeof result === 'string') return
  assert.equal(result.volume?.secret?.secretName, long.secretName)
  assert.match(result.mount.name, /^tls-a+-2$/)
  assert.ok(result.mount.name.length <= 63)
})

test('目录要求为合法绝对路径，不允许覆盖已有挂载、配置文件或自动生成的卷', () => {
  for (const p of ['', '/', 'etc/tls', '/etc/../tls', '/etc//tls', '/./tls', '/tls/', '/etc/tls:ro', '/' + 'a'.repeat(255)]) {
    assert.equal(typeof planTlsMount(cert, p, 0, [main]), 'string', p)
  }
  for (const p of ['/', '/etc', '/etc/', path, path + '/', path + '/tls.crt']) {
    const target = { ...main, reservedPaths: [p] }
    assert.match(String(planTlsMount(cert, path, 0, [target])), /冲突/)
  }
  assert.deepEqual(planTlsMount(cert, path, 0, [{ ...main, reservedPaths: ['/etc/tls-old'] }]), { volume, mount, index: 0 })
})

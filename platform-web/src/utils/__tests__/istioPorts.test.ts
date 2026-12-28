import test from 'node:test'
import assert from 'node:assert/strict'
import { validatePortRows, type PortRow } from '../istioPorts.ts'

const web: PortRow = {
  name: 'web', port: '80', targetPort: '8080', protocol: 'TCP',
  nodePort: '', listener: 'HTTP', tlsMode: '', tlsSecret: '',
}

test('仅 Service 可用命名端口，生成监听时目标必须是有效数字', () => {
  assert.equal(validatePortRows([{ ...web, targetPort: 'http', listener: '' }]), null)
  for (const targetPort of ['http', '0', '65536', '80.5']) {
    assert.match(validatePortRows([{ ...web, targetPort }]) ?? '', /targetPort/)
  }
  assert.equal(validatePortRows([{ ...web, targetPort: '' }]), null)
})

test('禁止占用 Harbor 保留名称和同一实际监听端口', () => {
  assert.match(validatePortRows([{ ...web, name: 'harbor-https' }]) ?? '', /Harbor/)
  assert.match(validatePortRows([web, { ...web, name: 'alt', port: '81', targetPort: '08080' }]) ?? '', /8080/)
})

test('监听与 Service 协议一致，TCP 和 UDP 可以同端口', () => {
  const udp = { ...web, name: 'other', protocol: 'UDP', listener: 'UDP' }
  assert.equal(validatePortRows([web, udp]), null)
  assert.match(validatePortRows([{ ...web, protocol: 'UDP' }]) ?? '', /TCP/)
  assert.match(validatePortRows([{ ...web, listener: 'UDP' }]) ?? '', /UDP/)
  assert.match(validatePortRows([{ ...web, protocol: 'SCTP' }]) ?? '', /TCP/)
})

test('启用应用端口池时保留静态监听并排除目标端口重叠', () => {
  const pool = { from: 20000, to: 20999 }
  assert.match(validatePortRows([{ ...web, listener: '' }], pool) ?? '', /端口池/)
  assert.match(validatePortRows([{ ...web, targetPort: '20000' }], pool) ?? '', /20000/)
  assert.equal(validatePortRows([web], pool), null)
})

test('保留 TLS 透传，HTTPS 必须终止并引用证书', () => {
  assert.equal(validatePortRows([{ ...web, listener: 'TLS' }]), null)
  assert.match(validatePortRows([{ ...web, listener: 'HTTPS' }]) ?? '', /Secret/)
  assert.match(validatePortRows([{ ...web, listener: 'HTTPS', tlsMode: 'Passthrough' }]) ?? '', /Terminate/)
  assert.equal(validatePortRows([{ ...web, listener: 'HTTPS', tlsSecret: 'cert' }]), null)
})

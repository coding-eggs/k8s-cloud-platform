import test from 'node:test'
import assert from 'node:assert/strict'
import { listenerSetStatus } from '../listenerSetStatus.ts'
import type { K8sCondition, K8sListenerSet } from '../../types'

const programmed = { type: 'Programmed', status: 'True' }
const resolved = { type: 'ResolvedRefs', status: 'True' }
const invalid = { type: 'ResolvedRefs', status: 'False', reason: 'InvalidCertificateRef', message: 'Missing TLS Secret' }
const rejected = { type: 'Accepted', status: 'False', reason: 'NotAllowedByListeners' }
const address = { type: 'Programmed', status: 'False', reason: 'AddressNotUsable' }
function sample(listener: K8sCondition[], parent: K8sCondition[] = [], protocol = 'HTTPS'): K8sListenerSet {
  return { name: 'ingress', conditions: parent, listeners: [{ name: 'web', protocol, port: 31002 }],
    listenerStatuses: [{ name: 'web', conditions: listener, attachedRoutes: 1 }] }
}

test('invalid TLS references override Programmed in summary and listener details, regardless of condition order', () => {
  for (const conditions of [[programmed, invalid], [invalid, programmed]]) {
    const result = listenerSetStatus(sample(conditions))
    for (const badge of [result.summary, result.listeners[0]!.badge]) {
      assert.equal(badge.type, 'danger')
      assert.equal(badge.text, '证书引用失败')
      assert.match(badge.tip, /InvalidCertificateRef Missing TLS Secret/)
    }
  }
})

test('missing or unknown HTTPS reference conditions do not imply success, including absent listener status', () => {
  const noStatuses = { ...sample([], [{ type: 'Accepted', status: 'True' }]), listenerStatuses: null }
  for (const row of [noStatuses, sample([programmed]), sample([programmed, { ...resolved, status: 'Unknown', reason: 'Pending' }])]) {
    const result = listenerSetStatus(row)
    assert.equal(result.summary.text, '证书待确认')
    assert.equal(result.listeners[0]!.badge.type, 'info')
    assert.match(result.summary.tip, /ResolvedRefs|Pending/)
  }
  assert.equal(listenerSetStatus(sample([resolved])).summary.type, 'info')
})

test('parent and child acceptance failures override listener programming', () => {
  for (const row of [sample([programmed, resolved], [rejected, address]), sample([programmed, resolved, rejected])]) {
    const result = listenerSetStatus(row)
    assert.equal(result.summary.text, '未接受')
    assert.match(result.summary.tip, /NotAllowedByListeners/)
    assert.equal(result.listeners[0]!.badge.type, 'danger')
  }
})

test('only the parent Gateway address warning leaves a healthy listener active', () => {
  for (const protocol of ['HTTP', 'TCP', 'HTTPS']) {
    const result = listenerSetStatus(sample(protocol === 'HTTPS' ? [programmed, resolved] : [programmed], [address], protocol))
    assert.equal(result.summary.type, 'success')
    assert.match(result.summary.tip, /AddressNotUsable/)
    assert.equal(result.listeners[0]!.badge.type, 'success')
  }
  assert.equal(listenerSetStatus(sample([resolved, address])).summary.type, 'danger')
  assert.equal(listenerSetStatus(sample([programmed, invalid], [address])).summary.type, 'danger')
})

test('partial success preserves per-listener TLS reasons and gives conflicts priority', () => {
  const row = sample([programmed, invalid])
  row.listeners!.push({ name: 'app', protocol: 'HTTP', port: 31001 })
  row.listenerStatuses!.unshift({ name: 'app', conditions: [programmed] })
  const result = listenerSetStatus(row)
  assert.equal(result.summary.text, '部分生效')
  assert.match(result.summary.tip, /1\/2.*\nweb.*InvalidCertificateRef/)
  assert.equal(result.listeners[0]!.attachedRoutes, 1)
  assert.equal(result.listeners[1]!.badge.type, 'success')
  row.listenerStatuses![1]!.conditions!.push({ type: 'Conflicted', status: 'True', reason: 'PortInUse' })
  assert.equal(listenerSetStatus(row).summary.text, '端口冲突')
})

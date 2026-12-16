import test from 'node:test'
import assert from 'node:assert/strict'
import { securityDraft, securityRequest, readOnlyReason, ruleDirections, ruleDraft } from '../calicoSecurity.ts'
import type { CalicoSecurityResource } from '../../types'

function resource(spec: CalicoSecurityResource['spec'] = {}): CalicoSecurityResource {
  return { name: 'edge', clusterId: 'demo', resourceVersion: '17', spec }
}

test('preDNAT emits explicit ingress, forwarded traffic and ordered allow/deny rules using native spec', () => {
  const draft = securityDraft()
  draft.name = 'nodeport-guard'
  draft.mode = 'preDNAT'
  draft.selector = 'has(edge)'
  const allow = ruleDraft({ action: 'Allow', protocol: 'TCP' })
  allow.source.nets = '192.0.2.4/32, 192.0.2.8/32'
  allow.destination.ports = '31000，31001:31003'
  const deny = ruleDraft({ action: 'Deny', protocol: 'TCP' })
  deny.destination.ports = allow.destination.ports
  draft.ingress = [allow, deny]
  const { spec } = securityRequest('globalNetworkPolicy', 'demo', draft)
  assert.deepEqual(spec.types, ['Ingress'])
  assert.equal(spec.applyOnForward, true)
  assert.equal(spec.preDNAT, true)
  assert.equal(spec.doNotTrack, false)
  assert.equal(spec.egress, undefined)
  assert.deepEqual(spec.ingress, [
    { action: 'Allow', protocol: 'TCP', source: { nets: ['192.0.2.4/32', '192.0.2.8/32'] }, destination: { ports: [31000, '31001:31003'] } },
    { action: 'Deny', protocol: 'TCP', destination: { ports: [31000, '31001:31003'] } },
  ])
  draft.types.push('Egress')
  assert.throws(() => securityRequest('globalNetworkPolicy', 'demo', draft), /preDNAT/)
})

test('selector, direction, action, ports and network validation prevent incomplete input widening rules', () => {
  const draft = securityDraft()
  draft.name = 'guard'
  const build = () => securityRequest('globalNetworkPolicy', 'demo', draft)
  assert.throws(build, /选择器/)
  draft.selector = 'all()'
  const rule = ruleDraft()
  draft.ingress.push(rule)
  assert.throws(build, /动作/)
  rule.action = 'Deny'
  rule.source.nets = '，'
  assert.throws(build, /CIDR/)
  rule.source.nets = '192.0.2.4/33'
  assert.throws(build, /CIDR/)
  rule.source.nets = '2001:db8::/64'
  rule.destination.ports = ','
  assert.throws(build, /端口/)
  rule.destination.ports = '100:10'
  assert.throws(build, /端口/)
  rule.destination.ports = 'web'
  rule.protocol = 'ICMP'
  assert.throws(build, /TCP/)
  rule.protocol = 'TCP'
  draft.types = ['Egress']
  assert.throws(build, /方向/)
  draft.types = ['Ingress']
  draft.mode = 'doNotTrack'
  assert.equal(build().spec.applyOnForward, true)
  assert.equal(build().spec.preDNAT, false)
  assert.deepEqual(ruleDirections({ egress: [] }), ['Egress'])
})

test('existing custom conditions, metadata and concurrency guard survive an edit', () => {
  const current = resource({
    selector: 'has(edge)', order: 0, tier: 'default',
    namespaceSelector: 'has(domain)', performanceHints: ['AssumeNeededOnEveryNode'],
    ingress: [{ action: 'Allow', protocol: 'TCP', source: { notNets: ['192.0.2.0/24'] },
      destination: { ports: [80], notSelector: 'has(internal)' }, ipVersion: 4 }],
  })
  current.labels = { role: 'edge' }
  current.annotations = { note: 'blue' }
  const draft = securityDraft(current)
  draft.ingress[0]!.destination.ports = 'https'
  const body = securityRequest('globalNetworkPolicy', 'demo', draft, current)
  assert.equal(body.resourceVersion, '17')
  assert.equal(body.spec.order, 0)
  assert.deepEqual(body.labels, current.labels)
  assert.deepEqual(body.annotations, current.annotations)
  assert.deepEqual(body.spec.performanceHints, current.spec.performanceHints)
  assert.deepEqual(body.spec.ingress?.[0]?.source, current.spec.ingress?.[0]?.source)
  assert.equal(body.spec.ingress?.[0]?.ipVersion, 4)
  assert.deepEqual(body.spec.ingress?.[0]?.destination, { notSelector: 'has(internal)', ports: ['https'] })
  assert.throws(() => securityRequest('globalNetworkPolicy', 'other', draft, current), /集群/)
  draft.tier = 'another'
  assert.throws(() => securityRequest('globalNetworkPolicy', 'demo', draft, current), /层级/)
})

test('automatic host endpoints and platform admission policies remain read-only on direct editor navigation', () => {
  for (const row of [
    { ...resource(), managed: true },
    { ...resource(), name: 'default.platform-gpu-admission-prod' },
    { ...resource(), labels: { 'projectcalico.org/created-by': 'calico-kube-controllers' } },
    { ...resource(), labels: { 'platform.coding/managed-by': 'gpu-admission' } },
    { ...resource(), resourceVersion: '' },
  ]) {
    assert.ok(readOnlyReason(row))
    assert.throws(() => securityRequest('hostEndpoint', 'demo', securityDraft(row), row))
  }
})

test('manual host endpoints require an interface or expected IPs and never preselect allow-all', () => {
  const draft = securityDraft()
  draft.name = 'edge-node'
  draft.node = 'node1'
  const build = () => securityRequest('hostEndpoint', 'demo', draft)
  assert.throws(build, /接口/)
  draft.ips = 'bad-ip'
  assert.throws(build, /IPv4/)
  draft.ips = '192.0.2.2,2001:db8::1'
  draft.ports.push({ name: 'https', port: 443, protocol: 'TCP' })
  assert.deepEqual(build().spec, {
    node: 'node1', expectedIPs: ['192.0.2.2', '2001:db8::1'], profiles: [],
    ports: [{ name: 'https', port: 443, protocol: 'TCP' }],
  })
  draft.iface = '*'
  draft.ips = ''
  draft.profiles = 'projectcalico-default-allow'
  assert.deepEqual(build().spec.profiles, ['projectcalico-default-allow'])
  assert.equal(build().spec.interfaceName, '*')
  draft.ports.push({ name: 'https', port: 8443, protocol: 'TCP' })
  assert.throws(build, /重复/)
})

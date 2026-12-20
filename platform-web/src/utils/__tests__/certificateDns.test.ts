import test from 'node:test'
import assert from 'node:assert/strict'
import type { CertificatePolicy } from '../../api/certificates.ts'
import type { K8sService } from '../../types.ts'
import type { WorkloadDetail } from '../../types/workload.ts'
import {
  servicesForApplication, servicesForWorkload, serviceDnsOptions, appendDnsNames, serviceCertificateNames,
} from '../certificateDns.ts'
import { validResourceName } from '../certificates.ts'

const appLabel = 'platform.coding/app'
const service: K8sService = {
  namespace: 'team', name: 'orders-http', type: 'ClusterIP', selector: { app: 'orders' },
  labels: { [appLabel]: 'app-42', 'platform.coding/app-node': 'api' },
}
const workload: WorkloadDetail = {
  namespace: 'team', name: 'orders', kind: 'deployment',
  labels: { app: 'metadata-only' }, selector: { app: 'orders' },
  podTemplate: { labels: { app: 'orders', role: 'api', extra: 'ok' }, spec: { containers: [] } },
}
const policy: CertificatePolicy = {
  clusterId: 'cluster', namespace: 'team', enabled: true, issuerKind: 'Issuer', issuerName: 'team-ca',
  dnsPatterns: ['*.team.svc'], allowWildcard: false, maxDurationDays: 90, ipAddresses: [],
}

test('三种快速填写入口均使用所选 Service 的名称，包含不同服务名的工作负载和灰度应用', () => {
  const gray = { ...service, name: 'orders-http-canary' }
  const fromApp = servicesForApplication([service, gray], 'team', 'app-42')
  const fromWorkload = servicesForWorkload([service], 'team', workload)
  const empty = { name: '', secretName: '' }
  for (const s of [fromApp[0]!, fromWorkload[0]!, service]) {
    assert.deepEqual(serviceCertificateNames(s.name, empty), { name: 'orders-http-tls', secretName: 'orders-http-tls' })
    assert.equal(serviceDnsOptions(s.name, 'team', 'cluster.local')[0]?.name, 'orders-http.team.svc')
  }
  assert.deepEqual(serviceCertificateNames(fromApp[1]!.name, empty),
    { name: 'orders-http-canary-tls', secretName: 'orders-http-canary-tls' })
})

test('快速填写只补齐空名称，追加其他服务时保留首个服务名和自定义值', () => {
  const custom = { name: 'team-cert', secretName: 'team-secret' }
  assert.deepEqual(serviceCertificateNames('orders', custom), custom)
  assert.deepEqual(serviceCertificateNames('orders', { name: 'team-cert', secretName: '' }),
    { name: 'team-cert', secretName: 'team-cert' })
  assert.deepEqual(serviceCertificateNames('orders', { name: '', secretName: 'team-secret' }),
    { name: 'orders-tls', secretName: 'team-secret' })
  const first = serviceCertificateNames('orders', { name: '', secretName: '' })
  assert.deepEqual(serviceCertificateNames('payments', first), first)
})

test('长 Service 名保留完整标识，生成的证书和 Secret 名每段最多 63 字符', () => {
  for (const length of [59, 60, 63]) {
    const base = 'a'.repeat(length)
    const names = serviceCertificateNames(base, { name: '', secretName: '' })
    assert.equal(names.name, base + (length === 59 ? '-tls' : '.tls'))
    assert.equal(names.secretName, names.name)
    assert.ok(validResourceName(names.name))
  }
})

test('从应用标签关联同空间的真实 Service，保留灰度，不猜测名称或引用 ExternalName', () => {
  const canary = {
    ...service, name: 'orders-http-canary',
    labels: { [appLabel]: 'app-42', 'platform.coding/app-node': 'api-canary' },
  }
  const results = servicesForApplication([
    service, canary, { ...service, namespace: 'other' },
    { ...service, name: 'alias', type: 'ExternalName', externalName: 'outside.example.com' },
    { ...service, name: 'app-42', labels: null },
    { ...service, name: 'orders-http-v2', labels: { [appLabel]: 'app-420' } },
  ], 'team', 'app-42')
  assert.deepEqual(results.map(s => s.name).sort(), ['orders-http', 'orders-http-canary'])
  assert.ok(results.every(s => s.namespace === 'team'))
})

test('工作负载按 Pod 模板标签匹配非空 Service selector，保留多服务和无头服务', () => {
  const results = servicesForWorkload([
    service,
    { ...service, name: 'peers', clusterIp: 'None', selector: { app: 'orders', role: 'api' } },
    { ...service, name: 'external', type: 'LoadBalancer', selector: { role: 'api' } },
    { ...service, name: 'other-ns', namespace: 'other' },
    { ...service, name: 'alias', type: 'ExternalName' },
    { ...service, name: 'empty', selector: {} },
    { ...service, name: 'manual', selector: null },
    { ...service, name: 'metadata', selector: { app: 'metadata-only' } },
    { ...service, name: 'partial', selector: { app: 'orders', role: 'worker' } },
  ], 'team', workload)
  assert.deepEqual(results.map(s => s.name).sort(), ['external', 'orders-http', 'peers'])
})

test('工作负载跨命名空间或缺少模板标签时，不依据同名或控制器 selector 猜测 Service', () => {
  const services = [{ ...service, name: workload.name }]
  for (const other of [{ ...workload, namespace: 'other' }, { ...workload, podTemplate: null },
    { ...workload, podTemplate: { labels: {}, spec: { containers: [] } } }]) {
    assert.deepEqual(servicesForWorkload(services, 'team', other), [])
  }
})

test('Service DNS 使用真实服务名、命名空间及指定的集群域，缺失或非法后缀不生成完整域名', () => {
  const local = 'orders-http.team.svc'
  const custom = serviceDnsOptions(service.name, service.namespace, 'corp.example')
  assert.ok(custom.some(d => d.name === local && d.allowed))
  assert.ok(custom.some(d => d.name === local + '.corp.example' && d.allowed))
  for (const suffix of ['', 'bad..domain', 'https://example.org', 'test.local:443', 'a'.repeat(64)]) {
    const rows = serviceDnsOptions(service.name, service.namespace, suffix)
    assert.ok(rows.some(d => d.name === local && d.allowed), suffix)
    assert.ok(rows.every(d => [service.name, 'orders-http.team', local].includes(d.name)), suffix)
  }
})

test('租户候选受精确域名和单层通配授权约束，缺少授权不放行', () => {
  const options = (grant: CertificatePolicy | null) =>
    serviceDnsOptions(service.name, service.namespace, 'corp.example', grant)
  const allowed = (grant: CertificatePolicy | null) => options(grant).filter(d => d.allowed).map(d => d.name).sort()
  assert.deepEqual(allowed(policy), ['orders-http.team.svc'])
  assert.deepEqual(allowed({ ...policy, dnsPatterns: ['orders-http.team.svc.corp.example'] }),
    ['orders-http.team.svc.corp.example'])
  assert.ok(options({ ...policy, dnsPatterns: ['*.svc.corp.example'] })
    .some(d => d.name === 'orders-http.team.svc.corp.example' && !d.allowed))
  assert.deepEqual(allowed(null), [])
  assert.deepEqual(allowed({ ...policy, enabled: false }), [])
})

test('向已有手填域名追加 Service DNS，统一小写并去重，重复选择不产生重复 SAN', () => {
  const manual = ' API.Example.com，a.internal\norders-http.team.svc,api.example.com '
  const names = ['ORDERS-http.team.svc', 'orders-http.team.svc.corp.example', 'orders-http.team.svc']
  const result = appendDnsNames(manual, names)
  const expected = ['api.example.com', 'a.internal', 'orders-http.team.svc', 'orders-http.team.svc.corp.example']
  assert.deepEqual(result.split('\n').sort(), expected.sort())
  assert.deepEqual(appendDnsNames(result, names).split('\n').sort(), expected)
})

import test from 'node:test'
import assert from 'node:assert/strict'
import type { CertificateIssue, CertificatePolicy } from '../../api/certificates.ts'
import { apiCodes } from '../../apiCodes.ts'
import { pageCodes } from '../../pageCodes.ts'
import { certificateAccess, certificateOf, platformCertificateSecret, issueError, policyError, splitNames, validResourceName } from '../certificates.ts'

function permissions(platformRoles: string[], codes: string[], tenantId = 't1') {
  return {
    isAdmin: platformRoles.includes('admin'), platformRoles,
    currentTenant: tenantId ? { tenantId } : null,
    has: (code: string) => codes.includes(code),
  }
}

test('平台视图保留代管能力，只有平台证书管理页可配置签发者和授权', () => {
  const codes = [pageCodes.clusterCertificate, apiCodes.clusterManage]
  const admin = permissions(['admin'], codes, '')
  assert.deepEqual(certificateAccess(admin, false), { mode: 'admin', canWrite: true })
  assert.deepEqual(certificateAccess(permissions(['admin'], codes, ''), true), { mode: 'cluster', canWrite: true })
  const tenantCodes = [pageCodes.certificate, apiCodes.certificateRead, apiCodes.certificateManage]
  assert.deepEqual(certificateAccess(permissions(['admin'], [...codes, ...tenantCodes], ''), false), { mode: 'admin', canWrite: true })
  for (const missing of codes) {
    const partial = permissions(['admin'], [...codes.filter(code => code !== missing), ...tenantCodes], '')
    assert.equal(certificateAccess(partial, false), null)
    assert.equal(certificateAccess(partial, true), null)
  }
  assert.equal(certificateAccess(permissions(['operator'], [...codes, ...tenantCodes], ''), false), null)
})

test('切入租户后只使用租户证书权限，即便还保留旧的平台角色也不能越过签发策略', () => {
  const codes = [pageCodes.clusterCertificate, apiCodes.clusterManage]
  assert.equal(certificateAccess(permissions(['admin'], codes), false), null)
  const read = [...codes, pageCodes.certificate, apiCodes.certificateRead]
  assert.deepEqual(certificateAccess(permissions(['admin'], read), false), { mode: 'tenant', canWrite: false })
  const write = permissions(['admin'], [...read, apiCodes.certificateManage])
  assert.deepEqual(certificateAccess(write, false), { mode: 'tenant', canWrite: true })
  assert.equal(certificateAccess(write, true), null)
})

test('普通租户须有租户上下文、页面和读取权限，写入另需管理权限', () => {
  const read = [pageCodes.certificate, apiCodes.certificateRead]
  const manage = [...read, apiCodes.certificateManage]
  assert.deepEqual(certificateAccess(permissions([], read), false), { mode: 'tenant', canWrite: false })
  assert.deepEqual(certificateAccess(permissions([], manage), false), { mode: 'tenant', canWrite: true })
  assert.equal(certificateAccess(permissions([], manage), true), null)
  assert.equal(certificateAccess(permissions([], manage, ''), false), null)
  for (const missing of read) {
    assert.equal(certificateAccess(permissions([], manage.filter(code => code !== missing)), false), null)
  }
})

const scope = { clusterId: 'c', namespace: 'team', issuerKind: 'ClusterIssuer', issuerName: 'internal' } as const
const policy: CertificatePolicy = {
  ...scope, enabled: true, maxDurationDays: 90, allowWildcard: false,
  dnsPatterns: ['*.example.com', 'service.team.svc'], ipAddresses: ['10.1.2.3', '2001:db8::1'],
}
const form: CertificateIssue = {
  ...scope, name: 'api', secretName: 'api-tls', dnsNames: ['api.example.com'], ipAddresses: [],
  durationDays: 90, renewBeforeDays: 30, rotateKey: true,
}

test('平台可申请 Service 证书，租户快速填写仍受签发策略约束', () => {
  const body = { ...form, name: 'orders-tls', secretName: 'orders-tls', dnsNames: ['orders.team.svc'] }
  assert.equal(issueError(body), '')
  assert.ok(issueError(body, policy))
  assert.ok(issueError(form, null))
  assert.ok(issueError(form, { ...policy, enabled: false }))
  for (const change of [{ namespace: 'other' }, { clusterId: 'other' }, { issuerName: 'other' }, { issuerKind: 'Issuer' as const }]) {
    assert.ok(issueError({ ...form, ...change }, policy))
  }
})

test('DNS 精确匹配或单层子域授权，通配符证书另需授权', () => {
  const problem = (dns: string, p = policy) => issueError({ ...form, dnsNames: [dns] }, p)
  assert.equal(problem('api.example.com'), '')
  assert.equal(problem('service.team.svc'), '')
  for (const dns of ['example.com', 'a.b.example.com', '*.example.com', '*.a.example.com', 'a.service.team.svc']) {
    assert.ok(problem(dns))
  }
  assert.equal(problem('*.example.com', { ...policy, allowWildcard: true }), '')
  assert.ok(problem('*.a.example.com', { ...policy, allowWildcard: true }))
  assert.deepEqual(splitNames(' Api.Example.COM，a.local\na.local, api.example.com '), ['api.example.com', 'a.local'])
})

test('IP 只允许完整地址，IPv6 压缩与展开表示匹配，不能跨地址族', () => {
  const problem = (ip: string) => issueError({ ...form, dnsNames: [], ipAddresses: [ip] }, policy)
  assert.equal(problem('10.1.2.3'), '')
  assert.equal(problem('2001:0db8:0:0:0:0:0:1'), '')
  for (const ip of ['10.1.2.4', '10.1.2.3/32', '010.1.2.3', '10.1.2.256', '::a01:203']) assert.ok(problem(ip))
  assert.ok(issueError({ ...form, dnsNames: ['10.1.2.3'] }))
  assert.ok(issueError({ ...form, ipAddresses: ['10.1.2.3'] }, { ...policy, ipAddresses: [] }))
})

test('证书名称、SAN 数量、有效期和续期间隔边界', () => {
  assert.equal(validResourceName('team.dev'), true)
  for (const name of ['', '_a', '-a', 'A', 'a.', 'a..b', 'a'.repeat(64), 'abc.'.repeat(63) + 'ab']) {
    assert.equal(validResourceName(name), false)
  }
  assert.equal(issueError(form, policy), '')
  assert.ok(issueError({ ...form, durationDays: 91 }, policy))
  assert.ok(issueError({ ...form, durationDays: 3651 }))
  assert.ok(issueError({ ...form, renewBeforeDays: 0 }))
  assert.ok(issueError({ ...form, renewBeforeDays: 90 }))
  assert.ok(issueError({ ...form, dnsNames: [] }))
  assert.ok(issueError({ ...form, dnsNames: Array.from({ length: 101 }, (_, i) => 'test' + i + '.svc') }))
  assert.equal(policyError(policy), '')
  assert.ok(policyError({ ...policy, dnsPatterns: [], ipAddresses: [] }))
  assert.ok(policyError({ ...policy, dnsPatterns: ['*.*.com'] }))
  assert.equal(policyError({ ...policy, enabled: false, issuerName: '' }), '')
})

test('仅限制平台托管的 Secret，外部证书只展示关联关系，保留手动 TLS 入口', () => {
  const secret = { name: 'example', namespace: 'team', type: 'kubernetes.io/tls' }
  assert.equal(platformCertificateSecret(secret), false)
  assert.equal(certificateOf(secret), '')
  assert.equal(platformCertificateSecret({ ...secret, labels: { 'platform.coding/managed-by': 'cert-manager' } }), true)
  const external = { ...secret, annotations: { 'cert-manager.io/certificate-name': 'example' } }
  assert.equal(certificateOf(external), 'example')
  assert.equal(platformCertificateSecret(external), false)
})

import test from 'node:test'
import assert from 'node:assert/strict'
import { admissionError, diagnoseAdmission, matchingHooks } from '../admissionDiagnosis.ts'

const failed = 'ReplicaFailure / FailedCreate: Internal error occurred: failed calling webhook "validate.demo.io": '
const url = 'Post "https://demo-svc.ops.svc:443/private?timeout=10s&token=sensitive": '

test('identifies service lookup failure without forwarding callback credentials or paths', () => {
  const issue = diagnoseAdmission(failed + url + 'service "demo-svc" not found')!
  assert.equal(issue.name, 'validate.demo.io')
  assert.equal(issue.service, 'ops/demo-svc')
  assert.match(issue.title, /Service 缺失/)
  assert.doesNotMatch(JSON.stringify(issue), /private|token|sensitive/)
})

test('handles API errors, escaped log fragments and webhook denial before nested reasons', () => {
  const message = 'admission webhook "team.quota.test" denied the request: exceeded quota: pods'
  assert.equal(diagnoseAdmission(message)?.title, 'Webhook 拒绝请求')
  assert.equal(diagnoseAdmission(JSON.stringify(message))?.name, 'team.quota.test')
  assert.equal(admissionError({ response: { data: { msg: message } } }), message)
  assert.equal(admissionError(new Error(message)), message)
  assert.equal(admissionError(null), '')
})

for (const [error, hint] of [
  ['no endpoints available for service "demo-svc"', '无可用端点'],
  ['tls: failed to verify certificate: x509: certificate has expired', '证书'],
  ['context deadline exceeded', '超时'],
  ['dial tcp: connection refused', '连接失败'],
  ['unexpected status code 500', '调用失败'],
]) {
  test('callback failure · ' + error, () => {
    assert.ok(diagnoseAdmission(failed + url + error)?.title.includes(hint))
  })
}

test('only match the observed webhook name and service, keep all ambiguous candidates', () => {
  const rows = [
    { name: 'validate.demo.io', target: 'ops/demo-svc:443' },
    { name: 'validate.demo.io', target: 'other/demo-svc:443' },
    { name: 'mutate.demo.io', target: 'ops/demo-svc:443' },
  ]
  assert.deepEqual(matchingHooks(diagnoseAdmission(failed + url)!, rows), [rows[0]])
  assert.deepEqual(matchingHooks(diagnoseAdmission(failed)!, rows), rows.slice(0, 2))
  assert.deepEqual(matchingHooks(diagnoseAdmission(failed + url)!, rows.slice(1)), [])
})

test('tracks policy and binding separately, including the resource', () => {
  const issue = diagnoseAdmission('deployments.apps "test" is forbidden: ValidatingAdmissionPolicy \'max.demo\' with binding \'movie\' denied request: limit 3')!
  assert.equal(issue.kind, 'policy')
  assert.equal(issue.name, 'max.demo')
  assert.equal(issue.binding, 'movie')
  assert.equal(issue.resource, 'deployments.apps')
})

test('GPU quota evidence uses one resource and never confuses a second resource with this claim', () => {
  const key = 'requests.deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-5090-d-32gb'
  const failure = 'ReplicaFailure FailedCreate: pods "demo" is forbidden: exceeded quota: platform-gpu-spec-quota, '
    + 'requested: pods=1,' + key + '=1, used: ' + key + '=2, limited: ' + key + '=2'
  assert.deepEqual(diagnoseAdmission(failure)?.gpu, {
    spec: 'NVIDIA GEFORCE RTX 5090 D · 32 GB', requested: '1', used: '2', hard: '2',
  })
  assert.equal(diagnoseAdmission(failure.replace('used: ' + key, 'used: pods'))?.gpu, undefined)
  assert.equal(diagnoseAdmission('exceeded quota: platform-gpu-spec-quota')?.gpu, undefined)
})

test('distinguishes exhausted quota from missing resource declarations', () => {
  const full = diagnoseAdmission('pods "web-1" is forbidden: exceeded quota: default, requested: limits.cpu=1')
  assert.equal(full?.name, 'default')
  assert.equal(full?.resource, 'pods')
  assert.match(full!.title, /不足/)
  const missing = diagnoseAdmission('failed quota: tenant.cpu: must specify limits.cpu for: web')
  assert.match(missing!.title, /声明/)
})

test('identifies LimitRange and enforced Pod Security, ignores warnings', () => {
  assert.equal(diagnoseAdmission('maximum cpu usage per Container is 1, but limit is 2')?.kind, 'limits')
  assert.equal(diagnoseAdmission('memory max limit to request ratio per Container is 3')?.kind, 'limits')
  assert.equal(diagnoseAdmission('violates PodSecurity "restricted:v1.35": privileged')?.name, 'restricted:v1.35')
  assert.equal(diagnoseAdmission('would violate PodSecurity "restricted:latest": privileged'), undefined)
})

test('generic RBAC, scheduling, image, timeout and CPU request errors are not admission evidence', () => {
  for (const value of [null, '', 'ReplicaFailure: FailedCreate', '0/3 nodes are available: Insufficient cpu',
    'context deadline exceeded', 'Failed to pull image: x509: certificate signed by unknown authority',
    'pods "web" is forbidden: User cannot create resource "pods"', 'service "web" not found',
    'admission webhook "foo" has been registered', 'requests: Invalid value: must be less than or equal to cpu limit']) {
    assert.equal(diagnoseAdmission(value), undefined)
  }
})

import test from 'node:test'
import assert from 'node:assert/strict'
import { cleanExposure, gatewayAddress, gatewayPathProblem, gatewayStatus, isGatewayExpose } from '../appGateway.ts'
import { diffServices, serviceProtocol } from '../../components/app-release/releaseUtil.ts'
import type { AppServiceDesired } from '../../types'

const https: AppServiceDesired = {
  imageRepo: 'app', imageTag: 'v1', port: 8080, expose: 'gateway-https',
}

test('gateway HTTPS needs only the exposure mode and the existing HTTP service port', () => {
  const desired = { ...https, gatewayPathPrefix: '/', nodePort: 31002 }
  cleanExposure(desired)
  assert.deepEqual(desired, https)
  assert.equal(gatewayPathProblem(desired), '')
  assert.equal(serviceProtocol({ ...desired, probeType: 'tcp' }), 'HTTP')
  assert.equal(serviceProtocol({ expose: 'gateway-tcp' }), 'TCP')
  assert.equal(serviceProtocol({ probeType: 'tcp' }), 'TCP')
  for (const mode of ['gateway-http', 'gateway-tcp', 'gateway-https']) assert.ok(isGatewayExpose(mode))
  assert.equal(isGatewayExpose('nodeport'), false)
})

test('changing exposure or removing service port clears gateway route settings', () => {
  for (const [expose, port] of [['none', 8080], ['nodeport', 8080], ['gateway-http', 8080],
    ['gateway-tcp', 8080], ['gateway-https', null]] as const) {
    const desired = { ...https, expose, port, gatewayPathPrefix: '/api', nodePort: 31001 }
    cleanExposure(desired)
    assert.equal(desired.expose, !port || expose === 'none' ? undefined : expose)
    assert.equal(desired.nodePort, expose === 'nodeport' ? 31001 : undefined)
    assert.equal(desired.gatewayPathPrefix, undefined)
    assert.equal(gatewayPathProblem(desired), '')
  }
})

test('application and canary snapshots never send a user-supplied TLS secret or hostname', () => {
  const desired = { ...https, gatewayTlsSecret: 'ignored', gatewayHostname: 'ignored.example.org' }
  cleanExposure(desired)
  assert.deepEqual(desired, https)
})

test('optional path segment prefixes follow the release contract', () => {
  const desired = { ...https, gatewayPathPrefix: ' /v1/_a.~-/ ' }
  assert.equal(gatewayPathProblem(desired), '')
  cleanExposure(desired)
  assert.equal(desired.gatewayPathPrefix, '/v1/_a.~-')
  for (const path of ['v1', '//root', '/v1//', '/a/.', '/..', '/a/../b', '/%2f', '/v1?debug', '/a#b', '/' + 'x'.repeat(512)]) {
    assert.ok(gatewayPathProblem({ ...https, gatewayPathPrefix: path }), path)
  }
  assert.equal(gatewayPathProblem({ ...https, gatewayPathPrefix: '/' + 'x'.repeat(511) }), '')
})

test('only the published platform hostname is used for HTTPS links, never a node IP', () => {
  const ingress = { protocol: 'HTTPS', port: 31002, programmed: true }
  assert.equal(gatewayAddress({ ...ingress, hostname: 'ackcp.cloud', pathPrefix: '/api' }, '192.0.2.3'), 'https://ackcp.cloud:31002/api')
  assert.equal(gatewayAddress({ ...ingress, hostname: 'gateway.example.org' }), 'https://gateway.example.org:31002/')
  assert.equal(gatewayAddress(ingress, '192.0.2.3'), '')
  assert.equal(gatewayAddress({ ...ingress, hostname: null }, '2001:db8::1'), '')
  assert.equal(gatewayAddress(ingress), '')
  assert.equal(gatewayAddress(null, '192.0.2.3'), '')
  assert.equal(gatewayAddress({ protocol: 'HTTP', port: 31002 }, '192.0.2.3'), 'http://192.0.2.3:31002')
  assert.equal(gatewayAddress({ protocol: 'TCP', port: 31002 }, '192.0.2.3'), '192.0.2.3:31002')
})

test('reserved ports are pending publication, not an error or an external address', () => {
  const pending = { protocol: 'HTTPS', hostname: 'ackcp.cloud', port: 31002, programmed: false, reason: 'PendingRelease' }
  assert.deepEqual(gatewayStatus(pending), { type: 'info', text: '已预留，待发布' })
  assert.equal(gatewayAddress(pending, '192.0.2.3'), '')
  assert.equal(gatewayStatus({ ...pending, reason: 'InvalidCertificateRef' }).type, 'danger')
  assert.equal(gatewayStatus({ ...pending, reason: 'Programmed', programmed: true }).type, 'success')
})

test('release comparison labels optional path changes', () => {
  const changed = { ...https, gatewayPathPrefix: '/v2' }
  const diff = diffServices({ services: { app: https } }, { services: { app: changed } })
  assert.deepEqual(diff[0]?.fields, ['网关路径前缀'])
})

import test from 'node:test'
import assert from 'node:assert/strict'
import { canImportIstioPem, ISTIO_HTTPS_DEFAULTS, istioHttpsRequest, takeIstioHttpsOnce } from '../istioHttps.ts'

const defaults = { ...ISTIO_HTTPS_DEFAULTS }
const current = { hostname: 'gateway.example.org', secretName: 'external-cert' }
const block = (type: string) => '-----BEGIN ' + type + '-----\nQUJD\n-----END ' + type + '-----'
const pair = { tlsCert: block('CERTIFICATE'), tlsKey: block('PRIVATE KEY') }

test('untouched Istio installs and unchanged upgrades omit HTTPS settings', () => {
  assert.equal(istioHttpsRequest('unchanged', defaults, null, {}, false), undefined)
  assert.equal(istioHttpsRequest('existing', current, current, {}, true), undefined)
  assert.deepEqual(istioHttpsRequest('existing', defaults, undefined, {}, false),
    { hostname: 'ackcp.cloud', secretName: 'ackcp-cloud-tls' })
})

test('existing Secret references only carry non-sensitive metadata, including after leaving the import mode', () => {
  const form = { hostname: ' Gateway.Example.org ', secretName: ' external-cert ', ...pair }
  assert.deepEqual(istioHttpsRequest('existing', form, defaults, pair, false), current)
  for (const hostname of ['https://web', '*.example.org', '192.0.2.1', 'web:31002', 'a..b', 'a/b', '']) {
    assert.equal(typeof istioHttpsRequest('existing', { ...current, hostname }, null, {}, true), 'string')
  }
  for (const secretName of ['istio-system/web', 'A', 'bad..name', '']) {
    assert.equal(typeof istioHttpsRequest('existing', { ...current, secretName }, null, {}, true), 'string')
  }
})

test('import always targets the dedicated Secret and can update an unchanged reference with a new certificate', () => {
  for (const type of ['RSA PRIVATE KEY', 'EC PRIVATE KEY', 'PRIVATE KEY']) {
    const pem = { tlsCert: pair.tlsCert + '\n' + pair.tlsCert, tlsKey: block(type) }
    assert.deepEqual(istioHttpsRequest('import', current, current, pem, true),
      { ...current, secretName: 'ackcp-cloud-tls', ...pem })
  }
  assert.deepEqual(istioHttpsRequest('import', defaults, defaults, pair, true), { ...defaults, ...pair })
})

test('unsafe context, unpaired, malformed, mixed or encrypted PEM is rejected without returning the input', () => {
  assert.equal(typeof istioHttpsRequest('import', defaults, null, pair, false), 'string')
  for (const pem of [{}, { tlsCert: pair.tlsCert }, { tlsKey: pair.tlsKey },
    { ...pair, tlsCert: pair.tlsCert + pair.tlsKey + pair.tlsCert },
    { ...pair, tlsKey: pair.tlsKey + pair.tlsKey }, { ...pair, tlsKey: block('ENCRYPTED PRIVATE KEY') }]) {
    const error = istioHttpsRequest('import', current, null, pem, true)
    assert.equal(typeof error, 'string')
    assert.doesNotMatch(String(error), /BEGIN|QUJD/)
  }
})

test('PEM transport requires a secure context and same origin HTTPS or a loopback HTTP address', () => {
  for (const url of ['https://admin.example.org:9443', 'http://localhost:5180', 'http://127.0.0.1', 'http://[::1]:8080']) {
    assert.equal(canImportIstioPem(true, url), true)
    assert.equal(canImportIstioPem(false, url), false)
  }
  for (const url of ['http://192.0.2.1:20000', 'http://localhost.example.org', 'file:///tmp/demo', 'invalid']) {
    assert.equal(canImportIstioPem(true, url), false)
  }
  for (const url of ['http://admin.example.org', '//other.example.org/api', 'https://admin.example.org:9443']) {
    assert.equal(canImportIstioPem(true, 'https://admin.example.org', url), false)
  }
})

test('component event does not serialize the PEM request and the parent can consume the result only once', () => {
  const event = { code: 'istio', takeIstioHttps: takeIstioHttpsOnce({ ...defaults, ...pair }) }
  assert.equal(JSON.stringify(event), '{"code":"istio"}')
  assert.deepEqual(event.takeIstioHttps(), { ...defaults, ...pair })
  assert.equal(event.takeIstioHttps(), undefined)
})

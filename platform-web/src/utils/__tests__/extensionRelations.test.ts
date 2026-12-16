import assert from 'node:assert/strict'
import test from 'node:test'
import { extensionComponents, relatedReasons, controllerHint, extensionIssue } from '../extensionRelations.ts'

const component = {
  code: 'sample', name: 'Sample', extensionGroups: ['demo.io', 'operator.demo.io'],
  releases: [{ namespace: 'operators', releaseName: 'sample' }],
}
const release = { releaseName: 'sample', releaseNamespace: 'operators' }
const crd = {
  name: 'things.demo.io', group: 'demo.io', servedVersions: ['v1'], scope: 'Namespaced',
  state: 'ESTABLISHED', conversionTarget: 'operators/sample:443', conversionStatus: 'READY_ENDPOINT',
}
const rule = { apiGroups: ['demo.io'], apiVersions: ['v1'], resources: ['things/status'], scope: '*' }
const hook = { type: 'Validating', rules: [rule], matchPolicy: 'Exact', status: 'READY_ENDPOINT' }

test('release claim requires both fields and one candidate', () => {
  const matched = extensionComponents({ ...crd, ...release }, [component])
  assert.equal(matched[0].owner, true)
  assert.equal(extensionComponents({ ...crd, ...release, releaseNamespace: 'other' }, [component])[0].owner, false)
  assert.equal(extensionComponents({ ...crd, releaseName: release.releaseName }, [component])[0].owner, false)
  assert.equal(extensionComponents({ ...crd, ...release }, [component, { ...component, code: 'other' }]).some(m => m.owner), false)
})

test('service release, rules and controller references are clues only', () => {
  const record = { ...hook, serviceSource: release, controllerGroup: 'operator.demo.io', controller: 'Operator/foo' }
  const links = extensionComponents(record, [component])
  assert.equal(links[0].owner, false)
  assert.equal(links[0].reasons.length, 3)
  assert.match(controllerHint(record), /Operator\/foo/)
  assert.deepEqual(extensionComponents({ ...hook, target: 'operators/sample:443', rules: [] }, [component]), [])
})

test('scope, plural and exact version constrain related resources', () => {
  assert.equal(relatedReasons(hook, crd).length, 1)
  for (const changes of [{ scope: 'Cluster' }, { apiVersions: ['v2'] }, { resources: ['other'] },
    { apiGroups: ['other.io'] }, { apiGroups: ['*'], resources: ['*'] }]) {
    assert.deepEqual(relatedReasons({ ...hook, rules: [{ ...rule, ...changes }] }, crd), [])
  }
  assert.equal(relatedReasons({ ...hook, rules: [{ ...rule, resources: ['*'] }] }, crd).length, 1)
})

test('never correlate redacted URL origins or label paused hooks healthy', () => {
  const url = 'https://example.org'
  assert.deepEqual(relatedReasons({ ...hook, rules: [], status: 'URL', target: url },
    { ...crd, conversionStatus: 'URL', conversionTarget: url }), [])
  assert.equal(relatedReasons({ ...hook, rules: [], target: crd.conversionTarget }, crd).length, 1)
  assert.equal(extensionIssue({ ...hook, paused: true }), true)
  assert.equal(extensionIssue({ ...crd, conversionStatus: 'MISSING_SERVICE' }), true)
})

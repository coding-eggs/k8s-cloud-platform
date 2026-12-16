import assert from 'node:assert/strict'
import test from 'node:test'
import { formSpec, validateSpec } from '../nativeAdmission.ts'

const form = {
  group: '', version: 'v1', resource: 'pods', operations: ['CREATE', 'UPDATE'],
  expression: ' true ', message: '', failurePolicy: 'Fail', policyName: 'labels.example.com',
  actions: ['Warn', 'Audit'], namespace: ' movie ',
}

test('policy uses the core API group and only namespaced requests', () => {
  const spec = formSpec(form, false)
  assert.deepEqual(spec.matchConstraints?.resourceRules, [{
    apiGroups: [''], apiVersions: ['v1'], resources: ['pods'], operations: ['CREATE', 'UPDATE'], scope: 'Namespaced',
  }])
  assert.deepEqual(spec.validations, [{ expression: 'true' }])
  assert.equal(spec.failurePolicy, 'Fail')
})

test('binding limits both namespace and resource scope', () => {
  const spec = formSpec(form, true)
  assert.equal(spec.policyName, form.policyName)
  assert.deepEqual(spec.validationActions, ['Warn', 'Audit'])
  assert.equal(spec.matchResources?.namespaceSelector?.matchLabels?.['kubernetes.io/metadata.name'], 'movie')
  assert.equal(spec.matchResources?.resourceRules?.[0]?.scope, 'Namespaced')
  assert.equal(validateSpec(spec, true), '')
})

test('reject invalid validation actions in advanced JSON', () => {
  const spec = formSpec(form, true)
  assert.match(validateSpec({ ...spec, validationActions: [] }, true), /至少/)
  assert.match(validateSpec({ ...spec, validationActions: ['Warn', 'Deny'] }, true), /不能同时/)
  assert.equal(validateSpec({ ...spec, validationActions: ['Deny', 'Audit'] }, true), '')
})

import assert from 'node:assert/strict'
import test from 'node:test'
import { extensionComponents, extensionOperators, operatorStatus, relatedReasons, controllerHint, extensionIssue } from '../extensionRelations.ts'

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

const operator = {
  code: 'demo', name: 'Demo', chartBacked: false, operatorInstalled: false, operatorReady: false,
  operatorResources: { ...release, requiredCrds: [crd.name], releaseState: 'MISSING' },
}

test('middleware exact release matches both CRDs and hooks, with missing release warnings', () => {
  for (const row of [crd, hook]) {
    const [match] = extensionOperators({ ...row, ...release }, [operator])
    assert.equal(match.owner, true)
    assert.match(match.warning, /卸载残留/)
    const [foreign] = extensionOperators({ ...row, ...release, releaseNamespace: 'other' }, [operator])
    assert.equal(foreign.owner, false)
    assert.equal(foreign.warning, '')
    const [duplicate] = extensionOperators({ ...row, ...release }, [operator, operator])
    assert.equal(duplicate.owner, false)
  }
})

test('unannotated required CRDs are possible external installs, sibling CRDs are only related', () => {
  const [match] = extensionOperators(crd, [operator])
  assert.equal(match.owner, false)
  assert.equal(match.required, true)
  assert.match(match.warning, /外部安装/)
  assert.equal(extensionOperators({ ...crd, managedBy: 'another' }, [operator])[0].warning, '')
  assert.equal(extensionOperators({ ...crd, name: 'others.demo.io' }, [operator])[0].warning, '')
  assert.equal(extensionOperators(crd, [{ ...operator, chartBacked: true }]).length, 0)
  assert.equal(extensionOperators(crd, [{ ...operator, operatorResources: undefined }]).length, 0)
})

test('callback ownership and rule group never assign Webhook ownership', () => {
  const [match] = extensionOperators({ ...hook, rules: [], serviceSource: release }, [operator])
  assert.equal(match.owner, false)
  assert.match(match.warning, /回调 Service/)
  const [ruleOnly] = extensionOperators(hook, [operator])
  assert.equal(ruleOnly.owner, false)
  assert.equal(ruleOnly.warning, '')
  assert.equal(extensionOperators({ ...hook, rules: [{ ...rule, apiGroups: ['*'] }] }, [operator]).length, 0)
})

test('已安装的 Operator 部分就绪显示降级可用', () => {
  const partial = { ...operator, operatorInstalled: true, operatorAvailable: true, operatorResources: undefined }
  assert.equal(operatorStatus(partial), '降级可用')
  assert.equal(operatorStatus({ ...partial, operatorReady: true }), '就绪')
})

test('unknown status and an unhealthy existing release are not evidence of removal', () => {
  for (const releaseState of ['UNKNOWN', 'PRESENT']) {
    const op = { ...operator, operatorInstalled: releaseState === 'PRESENT',
      operatorResources: { ...operator.operatorResources, releaseState } }
    assert.equal(operatorStatus(op), op.operatorInstalled ? '异常' : '发布状态未知')
    assert.equal(extensionOperators({ ...hook, ...release }, [op])[0].warning, '')
    assert.equal(extensionOperators(crd, [op])[0].warning, '')
  }
})

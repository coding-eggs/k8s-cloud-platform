import test from 'node:test'
import assert from 'node:assert/strict'
import { calicoForm, calicoRequest } from '../calicoInstall.ts'

const defaults = { calicoNetwork: true, defaultPodCidr: '10.243.0.0/16', defaultEncapsulation: 'IPIP' }
const network = { podCidr: defaults.defaultPodCidr, encapsulation: defaults.defaultEncapsulation }
const current = { enabled: true, editable: true, resourceVersion: '12345' }

test('only fresh Calico installations default to on and always include the network parameters', () => {
  assert.equal(calicoForm({}, 'INSTALL'), undefined)
  assert.equal(calicoRequest(undefined), undefined)
  const form = calicoForm(defaults, 'INSTALL')!
  assert.equal(form.enabled, true)
  assert.equal(form.readOnlyReason, '')
  assert.deepEqual(calicoRequest(form), { ...network, hostEndpointAutoCreate: true })
  form.enabled = false
  assert.deepEqual(calicoRequest(form), { ...network, hostEndpointAutoCreate: false })
})

test('edits and upgrades send only a changed switch and the version loaded with it', () => {
  for (const action of ['EDIT', 'UPGRADE'] as const) {
    for (const enabled of [true, false]) {
      const form = calicoForm({ ...defaults, calicoHostEndpoint: { ...current, enabled } }, action)!
      assert.equal(form.enabled, enabled)
      if (action === 'EDIT') assert.equal(form.network, undefined)
      assert.equal(calicoRequest(form), undefined)
      form.enabled = !enabled
      assert.deepEqual(calicoRequest(form), {
        hostEndpointAutoCreate: !enabled, hostEndpointResourceVersion: current.resourceVersion,
      })
      form.enabled = enabled
      assert.equal(calicoRequest(form), undefined)
    }
  }
})

test('a network change during upgrade stays independent of the HostEndpoint setting', () => {
  const form = calicoForm({ ...defaults, calicoHostEndpoint: current }, 'UPGRADE')!
  form.network!.encapsulation = 'VXLAN'
  assert.deepEqual(calicoRequest(form), { ...network, encapsulation: 'VXLAN' })
  form.enabled = false
  assert.deepEqual(calicoRequest(form), {
    ...network, encapsulation: 'VXLAN', hostEndpointAutoCreate: false, hostEndpointResourceVersion: current.resourceVersion,
  })
})

test('unknown, unversioned and read-only settings never overwrite the cluster', () => {
  for (const status of [undefined, { ...current, enabled: null }, { ...current, resourceVersion: ' ' },
    { ...current, enabled: false, editable: false, reason: '自定义模板' }]) {
    const form = calicoForm({ ...defaults, calicoHostEndpoint: status }, 'EDIT')!
    assert.equal(form.enabled, status?.enabled ?? null)
    assert.ok(form.readOnlyReason)
    form.enabled = !form.enabled
    assert.equal(calicoRequest(form), undefined)
  }
})

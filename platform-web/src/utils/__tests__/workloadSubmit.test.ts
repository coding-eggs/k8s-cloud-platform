import { test } from 'node:test'
import assert from 'node:assert/strict'
import { nextTick, reactive, watch } from 'vue'
import type { ContainerPort, WorkloadDetail } from '../../types/workload.ts'
import { workloadForSubmit } from '../workloadSubmit.ts'

const blank = (): ContainerPort => ({ containerPort: null, protocol: 'TCP', name: '' })

function draft(ports?: ContainerPort[] | null): WorkloadDetail {
  return reactive({
    kind: 'deployment', name: 'job', namespace: 'test', replicas: 1,
    podTemplate: { spec: { containers: [{ name: 'worker', image: 'local', ports }] } },
  })
}

test('empty port rows cannot return before asynchronous request serialization', async () => {
  const form = draft([blank()])
  const worker = form.podTemplate!.spec.containers[0]!
  const stop = watch(() => worker.ports, ports => {
    if (!ports?.length) worker.ports = [blank()]
  })
  const body = workloadForSubmit(form, false)
  await nextTick()
  stop()
  assert.equal(body.podTemplate!.spec.containers[0]!.ports, null)
  assert.deepEqual(worker.ports, [blank()])
})

test('an omitted port, a cleared port and an empty list all submit without a port declaration', () => {
  for (const ports of [undefined, null, [], [{ containerPort: undefined }]]) {
    const form = draft(ports)
    const body = workloadForSubmit(form, false)
    assert.ok(body.podTemplate!.spec.containers[0]!.ports == null)
    assert.deepEqual(form.podTemplate!.spec.containers[0]!.ports, ports)
  }
})

test('main and init containers keep only filled ports and the snapshot preserves GPU placement', () => {
  const http = { containerPort: 8080, name: 'http', protocol: 'TCP' }
  const dns = { containerPort: 53, name: 'dns', protocol: 'UDP' }
  const form = draft([blank(), { ...http }, {}])
  const template = form.podTemplate!
  template.labels = { 'platform.io/gpu-spec': 'rtx-4090-24gb' }
  template.spec.nodeSelector = { pool: 'compute' }
  template.spec.containers[0]!.resources = { limits: { 'deviceclass.resource.kubernetes.io/rtx-4090-24gb': 1 } }
  template.spec.initContainers = [{ name: 'prepare', ports: [dns, blank()] }, { name: 'prefetch', ports: [blank()] }]
  const snapshot = workloadForSubmit(form, false).podTemplate!
  assert.equal(template.spec.containers[0]!.ports!.length, 3)
  assert.equal(template.spec.initContainers[0]!.ports!.length, 2)
  template.spec.containers[0]!.ports![1]!.containerPort = 9090
  template.spec.nodeSelector.pool = 'changed'
  assert.deepEqual(snapshot.spec.containers[0]!.ports, [http])
  assert.deepEqual(snapshot.spec.initContainers?.map(c => c.ports), [[dns], null])
  assert.deepEqual(snapshot.labels, { 'platform.io/gpu-spec': 'rtx-4090-24gb' })
  assert.deepEqual(snapshot.spec.nodeSelector, { pool: 'compute' })
  assert.deepEqual(snapshot.spec.containers[0]!.resources?.limits, { 'deviceclass.resource.kubernetes.io/rtx-4090-24gb': 1 })
})

test('command and args keep argument boundaries, punctuation and multiline scripts for main and init containers', () => {
  const form = draft()
  const spec = form.podTemplate!.spec
  const script = "cat <<'EOF'\n  printf(\"a,b，c\");\n\nEOF\n"
  spec.containers[0]!.command = ['/bin/bash', '-ec']
  spec.containers[0]!.args = [script, '', ' a,b ']
  spec.initContainers = [{ name: 'init', command: ['sh', '-c', script], args: ['a,b'] }]
  const body = workloadForSubmit(form, false).podTemplate!.spec
  assert.deepEqual(body.containers[0]!.command, ['/bin/bash', '-ec'])
  assert.deepEqual(body.containers[0]!.args, [script, '', ' a,b '])
  assert.deepEqual(body.initContainers, spec.initContainers)
})

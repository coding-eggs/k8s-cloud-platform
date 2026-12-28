import { test } from 'node:test'
import assert from 'node:assert/strict'
import { nextTick, reactive, watch } from 'vue'
import type { ContainerPort, WorkloadDetail } from '../../types/workload.ts'
import { projectedModeProblem, workloadForEdit, workloadForSubmit } from '../workloadSubmit.ts'

const blank = (): ContainerPort => ({ containerPort: null, protocol: 'TCP', name: '' })

function draft(ports?: ContainerPort[] | null): WorkloadDetail {
  return reactive({
    kind: 'deployment', name: 'job', namespace: 'test', replicas: 1,
    podTemplate: { spec: { containers: [{ name: 'worker', image: 'local', ports }] } },
  })
}

test('编辑回填再提交时仅保留信任根显式空选择器，未设置的选择器不扩大匹配范围', () => {
  const form = draft()
  form.podTemplate!.spec.volumes = [{
    name: 'bundle', type: 'projected', projected: {
      defaultMode: 0,
      sources: [
        { clusterTrustBundle: { signerName: 'test.example/ca', path: 'all', labelSelector: {} } },
        { clusterTrustBundle: { signerName: 'test.example/ca', path: 'also-all',
          labelSelector: { matchLabels: {}, matchExpressions: [] } } },
        { clusterTrustBundle: { signerName: 'test.example/ca', path: 'none', labelSelector: null } },
        { clusterTrustBundle: { name: 'named', path: 'by-name' } },
        { clusterTrustBundle: { signerName: 'test.example/ca', path: 'some',
          labelSelector: { matchLabels: { env: 'prod' } } } },
        { configMap: { name: 'cfg', optional: false, items: [] }, secret: {} },
      ],
    },
  }]
  // 与回填组件走同一个入口，验证最后发出的请求，不单测递归清理的内部实现。
  const body = workloadForSubmit(workloadForEdit(form), false)
  assert.deepEqual(body.podTemplate!.spec.volumes?.[0]?.projected, {
    defaultMode: 0,
    sources: [
      { clusterTrustBundle: { signerName: 'test.example/ca', path: 'all', labelSelector: {} } },
      { clusterTrustBundle: { signerName: 'test.example/ca', path: 'also-all', labelSelector: {} } },
      { clusterTrustBundle: { signerName: 'test.example/ca', path: 'none', labelSelector: null } },
      { clusterTrustBundle: { name: 'named', path: 'by-name' } },
      { clusterTrustBundle: { signerName: 'test.example/ca', path: 'some', labelSelector: { matchLabels: { env: 'prod' } } } },
      { configMap: { name: 'cfg', optional: false, items: null }, secret: null },
    ],
  })
  assert.deepEqual(form.podTemplate!.spec.volumes[0]?.projected?.sources?.[1]?.clusterTrustBundle?.labelSelector,
    { matchLabels: {}, matchExpressions: [] })
})

test('回填保留单独选中的空 Downward API 来源，其他来源旁的空占位仍会清理', () => {
  const form = draft()
  form.podTemplate!.spec.volumes = [{
    name: 'bundle', type: 'projected', projected: {
      sources: [
        { downwardAPI: {} },
        { secret: { name: 'files' }, downwardAPI: {} },
        { downwardAPI: { items: [] }, secret: null },
      ],
    },
  }]
  const body = workloadForSubmit(workloadForEdit(form), false)
  assert.deepEqual(body.podTemplate!.spec.volumes?.[0]?.projected?.sources, [
    { downwardAPI: {} },
    { secret: { name: 'files' }, downwardAPI: null },
    { downwardAPI: {}, secret: null },
  ])
})

test('投影卷默认权限和三类文件权限都按十进制整数检查，不能取整或夹到 0777', () => {
  for (const mode of [-1, 1.5, 512, 644, 4294967296, '420']) {
    const item = { key: 'cfg', path: 'cfg', mode }
    for (const projected of [
      { defaultMode: mode, sources: [{ configMap: { name: 'cfg' } }] },
      { sources: [{ configMap: { name: 'cfg', items: [item] } }] },
      { sources: [{ secret: { name: 'files', items: [item] } }] },
      { sources: [{ downwardAPI: { items: [{ ...item, fieldRef: { fieldPath: 'metadata.name' } }] } }] },
    ]) {
      assert.match(projectedModeProblem(projected), /511/)
      assert.equal(item.mode, mode)
    }
  }
  for (const mode of [null, undefined, 0, 420, 511]) {
    assert.equal(projectedModeProblem({ defaultMode: mode, sources: [{ secret: { items: [{ key: 'a', path: 'a', mode }] } }] }), '')
  }
})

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

import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test, type TestContext } from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import * as codes from '../../apiCodes.ts'
import * as ipUtil from '../../utils/ipUtil.ts'

// 执行真实的 Vue setup 和地址目录，在网络和路由边界提供可控制的响应顺序。
function compile(path: string) {
  const text = readFileSync(new URL(path, import.meta.url), 'utf8')
  const source = path.endsWith('.vue') ? compileScript(parse(text).descriptor, { id: 'node' }).content : text
  return ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
}

const detail = compile('../NodeDetailView.vue')
const list = compile('../NodeView.vue')
const addresses = compile('../../composables/useNodeAddresses.ts')

function mount(t: TestContext, script: string, nodeApi: Record<string, unknown>, allowed = true) {
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const query = vue.reactive({ clusterId: 'a', name: 'worker' })
  const messages: string[] = []
  const requested: string[] = []
  const imports: Record<string, unknown> = {
    vue: { ...vue, onMounted() {}, onBeforeUnmount() {} },
    'vue-router': { useRoute: () => ({ query }), useRouter: () => ({}) },
    'element-plus': { ElMessage: { success: (text: string) => messages.push(text), warning() {} } },
    '@/api': { nodeApi }, '@/apiCodes': codes, '@/utils/ipUtil': ipUtil,
    '@/api/metrics': { nodeMetrics: { current: async (cluster: string, instances: string[]) => {
      assert.equal(cluster, 'a')
      requested.push(...instances)
      return {}
    } } },
    '@/composables/useClusterListSelection': { useClusterListSelection: () => ({ clusterId: vue.ref('a') }) },
    '@/composables/useQueryFilter': { useQueryFilter: () => vue.ref('') },
    '@/stores/permission': { usePermission: () => ({ has: (code: string) => allowed && code === codes.apiCodes.clusterCapabilityView }) },
  }
  const exports: Record<string, any> = {}
  const view = scope.run(() => {
    runInNewContext(script, { exports, require: (id: string) => imports[id] ?? {} })
    return exports.default?.setup({}, { expose() {} }) ?? exports
  })
  return { view, query, messages, requested }
}

function snapshot(name: string, cluster: string, count = 2) {
  return {
    name, clusterId: cluster, labels: { team: count === 2 ? 'old' : 'new' },
    taints: [{ key: 'drain', effect: 'NoExecute' }], podCount: count, internalIp: 'fd00::1',
    gpu: { mode: 'WHOLE', telemetry: 'SAMPLED', devices: [{ uuid: 'device' }] },
    resourceSlices: { items: [{ name: 'slice' }] },
  }
}

test('保存成功后重新读取详情与统计，不使用缺少 GPU 和 Pod 观测数据的编辑响应', async (t) => {
  let count = 2
  const calls: string[] = []
  const { view, messages } = mount(t, detail, {
    get: async (name: string, cluster: string) => {
      calls.push(cluster + '/' + name)
      return snapshot(name, cluster, count)
    },
    podStat: async () => ({ podCount: count }),
    updateLabelsTaints: async (name: string, cluster: string, body: object) => {
      calls.push('save ' + cluster + '/' + name)
      assert.deepEqual(JSON.parse(JSON.stringify(body)), {
        labels: { team: 'new' }, taints: [{ key: 'drain', value: '', effect: 'NoExecute' }],
      })
      count = 3
      return { name, ...body }
    },
  })
  await view.refresh()
  view.labelRows.value = [{ key: 'team', value: 'new' }]
  await view.saveLabelsTaints()
  assert.deepEqual(calls, ['a/worker', 'save a/worker', 'a/worker'])
  assert.equal(view.node.value.gpu.telemetry, 'SAMPLED')
  assert.equal(view.node.value.resourceSlices.items[0].name, 'slice')
  assert.equal(view.node.value.podCount, 3)
  assert.equal(view.podStat.value.podCount, 3)
  assert.equal(view.labelRows.value[0].value, 'new')
  assert.equal(view.savingLabels.value, false)
  assert.equal(messages.length, 1)
})

test('保存失败保留表单和完整详情，不触发额外查询', async (t) => {
  let reads = 0
  const { view, messages } = mount(t, detail, {
    get: async () => { reads++; return snapshot('worker', 'a') },
    podStat: async () => ({}),
    updateLabelsTaints: async () => { throw new Error('rejected') },
  })
  await view.refresh()
  view.labelRows.value = [{ key: 'team', value: 'draft' }]
  await view.saveLabelsTaints()
  assert.equal(reads, 1)
  assert.equal(view.labelRows.value[0].value, 'draft')
  assert.equal(view.node.value.gpu.mode, 'WHOLE')
  assert.equal(view.savingLabels.value, false)
  assert.equal(messages.length, 0)
})

test('写入成功但详情重读失败时进入加载失败状态，不再提交或用局部响应冒充完整详情', async (t) => {
  let writes = 0
  const { view } = mount(t, detail, {
    get: async () => {
      if (writes) throw new Error('unavailable')
      return snapshot('worker', 'a')
    },
    podStat: async () => ({}),
    updateLabelsTaints: async () => { writes++; return { name: 'worker' } },
  })
  await view.refresh()
  await view.saveLabelsTaints()
  assert.equal(view.loadError.value, true)
  assert.equal(view.savingLabels.value, false)
  assert.equal(writes, 1)
})

for (const change of ['集群', '节点']) {
  test('保存期间切换' + change + '，旧响应不得覆盖或重新加载新目标', async (t) => {
    const edit = Promise.withResolvers<object>()
    const reads: string[] = []
    const { view, query } = mount(t, detail, {
      get: async (name: string, cluster: string) => {
        reads.push(cluster + '/' + name)
        return snapshot(name, cluster)
      },
      podStat: async () => ({}),
      updateLabelsTaints: () => edit.promise,
    })
    await view.refresh()
    const pending = view.saveLabelsTaints()
    if (change === '集群') view.clusterId.value = 'b'
    else query.name = 'another'
    await setImmediate()
    edit.resolve({ name: 'worker', clusterId: 'a', labels: { team: 'stale' } })
    await pending
    const next = change === '集群' ? 'b/worker' : 'a/another'
    assert.deepEqual(reads, ['a/worker', next])
    assert.equal(view.node.value.clusterId + '/' + view.node.value.name, next)
    assert.equal(view.labelRows.value[0].value, 'old')
  })
}

test('详情和列表的指标查询、列表结果匹配使用相同的 IPv6 实例名，IPv4 保持原样', async (t) => {
  const nodes = [snapshot('worker', 'a'), { internalIp: '10.0.0.1' }, { name: 'empty' }]
  const { view, requested } = mount(t, list, { inventory: async () => ({ nodes, specs: [] }) })
  await view.load()
  assert.deepEqual(requested, ['[fd00::1]:9100', '10.0.0.1:9100'])
  assert.equal(view.instanceOf(nodes[0]), requested[0])
  assert.equal(view.instanceOf(nodes[2]), null)
  const page = mount(t, detail, { get: async () => nodes[0], podStat: async () => ({}) })
  await page.view.refresh()
  assert.equal(page.view.instance.value, '[fd00::1]:9100')
})

test('NodePort 保持 Ready 与外网优先，IPv6 只加一层方括号', async (t) => {
  const { view } = mount(t, addresses, {
    addresses: async () => [
      { internalIp: '10.0.0.1', ready: false },
      { internalIp: '10.0.0.2', externalIp: '2001:db8::2', ready: true },
    ],
  })
  const directory = view.useNodeAddresses()
  await directory.load('a')
  assert.equal(directory.defaultHost, '[2001:db8::2]')
  assert.equal(new URL('http://' + directory.defaultHost + ':32000').port, '32000')
  assert.equal(view.nodeHost({ internalIp: '[fd00::1]' }), '[fd00::1]')
  assert.equal(view.nodeHost({ internalIp: '10.0.0.1' }), '10.0.0.1')
  assert.equal(view.nodeHost({}), null)
})

test('无集群只读权限时不请求节点地址，不提供直连入口', async (t) => {
  let requests = 0
  const { view } = mount(t, addresses, { addresses: async () => { requests++; return [] } }, false)
  const directory = view.useNodeAddresses()
  await directory.load('a')
  assert.equal(requests, 0)
  assert.equal(directory.canUse, false)
  assert.equal(directory.defaultHost, null)
})

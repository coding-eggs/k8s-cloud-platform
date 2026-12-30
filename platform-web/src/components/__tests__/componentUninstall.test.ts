import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test, type TestContext } from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import * as componentOperation from '../../utils/componentOperation.ts'

// 通过集群详情页真正的 apply 事件进入卸载流程，替换弹窗和 HTTP 边界。
const source = readFileSync(new URL('../../views/ClusterDetailView.vue', import.meta.url), 'utf8')
const script = compileScript(parse(source).descriptor, { id: 'cluster-detail-uninstall' }).content
const code = ts.transpileModule(script, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText

const conditional = [
  ['cert-manager', 'cert-manager', 'platform-cert-manager', 'cert-manager', 'v1.21.2'],
  ['tekton', 'tekton-operator', 'platform-tekton-operator', 'tekton-operator', '0.81.2'],
  ['csi-driver-nfs', 'kube-system', 'platform-csi-driver-nfs', 'csi-driver-nfs', '4.13.6'],
  ['otel-operator', 'opentelemetry-operator-system', 'platform-otel-operator', 'otel-operator', '0.126.0'],
  ['prometheus-operator', 'monitor', 'platform-kps', 'prometheus-operator', '92.10.1'],
] as const

function detail(t: TestContext, scenario: string, component = 'longhorn') {
  const metrics = component === 'metrics-server'
  const target = conditional.find(([code]) => code === component)
  const releaseName = target?.[2] ?? 'platform-' + component
  const calls: string[] = []
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const route = vue.reactive({ query: { clusterId: 'c1' } })
  const permission = vue.reactive({ isAdmin: true, currentTenant: undefined, has: () => true })
  const preview = {
    clusterId: 'c1', clusterName: '<b>业务集群</b>', componentCode: component,
    impact: target ? '移除受管发布' : metrics ? '移除 metrics.k8s.io' : '移除驱动',
    retained: target ? '保留 CRD' : metrics ? '保留 HPA' : '保留磁盘',
    releases: [{ namespace: target?.[1] ?? (metrics ? 'kube-system' : 'longhorn-system'), releaseName,
      chartCode: target?.[3] ?? component, chartVersion: target?.[4] ?? (metrics ? '3.14.0' : '1') }],
    confirmRelease: releaseName, revision: 'c'.repeat(64),
    blockReason: scenario === 'blocked' ? '存在业务卷' : null,
  }
  let beforeUnmount = () => {}
  let html = ''
  const prompt = async (message: vue.VNode, title: string, options: Record<string, any>) => {
    calls.push('prompt')
    assert.ok(title.includes(component))
    html = await renderToString(vue.createSSRApp({ render: () => message }))
    assert.equal(options.inputValidator(' ' + releaseName), false)
    assert.equal(options.inputValidator(releaseName), true)
    if (scenario === 'cancel') throw 'cancel'
    if (scenario === 'switched') route.query.clusterId = 'c2'
    if (scenario === 'revoked') permission.isAdmin = false
    if (scenario === 'unmounted') beforeUnmount()
    return { value: releaseName }
  }
  const api = {
    async componentUninstallPreflight(cluster: string, componentCode: string) {
      calls.push(`inspect ${cluster} ${componentCode}`)
      if (scenario === 'stale') route.query.clusterId = 'c2'
      return preview
    },
    async get() { calls.push('cluster'); return null },
  }
  const submitted: unknown[][] = []
  const operations = {
    latest: vue.ref({}),
    async apply(...args: unknown[]) { calls.push('submit'); submitted.push(args); return 2 },
    async wait(id: number) {
      calls.push(`wait ${id}`)
      return { status: scenario === 'partial' ? 'PARTIAL' : 'SUCCESS', action: 'UNINSTALL' }
    },
  }
  const components = {
    canManage: vue.ref(true),
    statusOf: () => ({ supportedActions: ['UNINSTALL'] }),
    async refresh() { calls.push('refresh'); return [] },
  }
  const message = Object.assign(() => { calls.push('notice') }, { warning: () => { calls.push('blocked') } })
  const inventory = { refreshIfUsed() { calls.push('inventory') } }
  const imports: Record<string, unknown> = {
    vue: { ...vue, onMounted() {}, onBeforeUnmount(fn: () => void) { beforeUnmount = fn } },
    'vue-router': { useRouter: () => ({}), useRoute: () => route },
    'element-plus': { ElMessage: message, ElMessageBox: { prompt } },
    '@/stores/permission': { usePermission: () => permission },
    '@/stores/context': { useResourceContext: () => ({}) },
    '@/api': { clusterApi: api },
    '@/composables/useClusterComponents': { useClusterComponents: () => components },
    '@/composables/useClusterExtensions': { useClusterExtensions: () => ({ hooks: inventory, crds: inventory }) },
    '@/composables/useComponentOperations': { useComponentOperations: () => operations },
    '@/utils/componentOperation': componentOperation,
  }
  const exports: Record<string, any> = {}
  runInNewContext(code, { exports, require: (id: string) => imports[id] ?? {} })
  const view = scope.run(() => exports.default.setup({}, { expose() {} }))
  const submit = () => view.onApply({ code: component, action: 'UNINSTALL', imageSource: 'OFFICIAL',
    editableValues: { release: 'foreign' } })
  return { calls, submitted, submit, view, html: () => html }
}

test('metrics-server 使用真实确认流程，提交固定发布名和预检版本后刷新能力', async t => {
  const page = detail(t, 'success', 'metrics-server')
  await page.submit()
  assert.match(page.html(), /kube-system\/platform-metrics-server.*移除 metrics\.k8s\.io.*保留 HPA/s)
  assert.deepEqual(page.submitted, [['metrics-server', 'UNINSTALL', undefined,
    { confirmRelease: 'platform-metrics-server', uninstallRevision: 'c'.repeat(64) }]])
  assert.deepEqual(page.calls, ['inspect c1 metrics-server', 'prompt', 'submit', 'wait 2', 'notice',
    'inventory', 'inventory', 'refresh', 'cluster'])
})

// Tekton 和 Prometheus 的发布名不能由组件编码拼接。确认与提交都应直接采用预检结果。
for (const [component, namespace, releaseName] of conditional) {
  test(`${component} 展示预检的实际发布，重复点击仅提交一次且不提交安装表单`, async t => {
    const page = detail(t, 'success', component)
    await Promise.all([page.submit(), page.submit()])
    assert.ok(page.html().includes(`${namespace}/${releaseName}`))
    assert.match(page.html(), /移除受管发布.*保留 CRD/s)
    assert.deepEqual(page.submitted, [[component, 'UNINSTALL', undefined,
      { confirmRelease: releaseName, uninstallRevision: 'c'.repeat(64) }]])
    assert.deepEqual(page.calls, [`inspect c1 ${component}`, 'prompt', 'submit', 'wait 2', 'notice',
      'inventory', 'inventory', 'refresh', 'cluster'])
  })
}

for (const scenario of ['success', 'partial']) {
  test(`卸载 ${scenario} 只提交一次已确认版本并刷新集群能力`, async t => {
    const page = detail(t, scenario)
    await Promise.all([page.submit(), page.submit()])
    assert.match(page.html(), /&lt;b&gt;业务集群&lt;\/b&gt;.*c1.*longhorn-system\/platform-longhorn.*移除驱动.*保留磁盘/s)
    assert.deepEqual(page.submitted, [['longhorn', 'UNINSTALL', undefined,
      { confirmRelease: 'platform-longhorn', uninstallRevision: 'c'.repeat(64) }]])
    assert.deepEqual(page.calls, ['inspect c1 longhorn', 'prompt', 'submit', 'wait 2', 'notice',
      'inventory', 'inventory', 'refresh', 'cluster'])
    assert.equal(page.view.applying.value, null)
  })
}

for (const scenario of ['blocked', 'cancel', 'stale', 'switched', 'revoked', 'unmounted']) {
  test(`卸载 ${scenario} 不提交且释放按钮`, async t => {
    const page = detail(t, scenario)
    await page.submit()
    assert.equal(page.calls.includes('prompt'), !['blocked', 'stale'].includes(scenario))
    assert.deepEqual(page.submitted, [])
    assert.equal(page.view.checkingUninstall.value, null)
    assert.equal(page.view.applying.value, null)
    if (scenario === 'blocked') assert.equal(page.view.uninstallIssue.value.message, '存在业务卷')
  })
}

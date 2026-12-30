import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test, type TestContext } from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import { pageCodes } from '../../pageCodes.ts'
import * as health from '../../utils/componentHealth.ts'
import * as gpu from '../../utils/gpuOperator.ts'
import * as calico from '../../utils/calicoInstall.ts'
import * as hbone from '../../utils/hboneWindows.ts'
import * as https from '../../utils/istioHttps.ts'

// 执行组件真实的打开和提交逻辑，拦截发给父页面的安装事件。
const panel = readFileSync(new URL('../cluster/ClusterComponentsPanel.vue', import.meta.url), 'utf8')
function compilePanel(inlineTemplate: boolean) {
  const script = compileScript(parse(panel).descriptor, { id: 'component-install', inlineTemplate }).content
  return ts.transpileModule(script, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
}
const formCode = compilePanel(false)
const panelCode = compilePanel(true)

function loadPanel(code: string, isAdmin = true) {
  const imports: Record<string, unknown> = {
    vue, 'vue-router': { useRouter: () => ({}) },
    '@/stores/permission': { usePermission: () => ({ isAdmin, has: () => false }) },
    '@/pageCodes': { pageCodes },
    '@/utils/componentHealth': health,
    '@/utils/gpuOperator': gpu, '@/utils/calicoInstall': calico,
    '@/utils/hboneWindows': hbone, '@/utils/istioHttps': https,
    'element-plus': { ElMessage: { error: assert.fail, warning: assert.fail } },
  }
  const exports: Record<string, any> = {}
  runInNewContext(code, { exports, require: (id: string) => imports[id] ?? {} })
  return exports.default
}

function open(t: TestContext, status: Record<string, unknown>, action: 'INSTALL' | 'EDIT' | 'UPGRADE') {
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const row = { installedChartVersion: '1', availableVersions: ['2'],
    supportedActions: ['INSTALL', 'UPGRADE', 'EDIT'], ...status }
  const props = {
    clusterId: 'c1', canRefresh: true, operations: {}, loading: false,
    statuses: [row, { code: 'cert-manager', state: 'INSTALLED_HEALTHY' }],
  }
  let submitted: Record<string, any> | undefined
  function emit(event: string, request: Record<string, unknown>) {
    if (event === 'apply') submitted = JSON.parse(JSON.stringify(request))
  }
  const view = scope.run(() => loadPanel(formCode).setup(props, { expose() {}, emit }))
  view.openApply(row, action)
  return {
    dialog: view.applyDialog.value,
    submit() {
      view.confirmApply()
      assert.ok(submitted)
      return submitted
    },
  }
}

// 卸载和复用不经过表单。渲染真实操作列，仅用轻量组件替换 Element Plus 的表格和弹窗。
async function actionColumn(status: Record<string, unknown>, isAdmin = true, canRefresh = true,
  overrides: Record<string, unknown> = {}) {
  const row = { state: 'INSTALLED_HEALTHY', features: [], availableVersions: ['2'], ...status }
  const app = vue.createSSRApp(loadPanel(panelCode, isAdmin), {
    clusterId: 'c1', statuses: [row], operations: {}, loading: false, canRefresh, ...overrides,
  })
  app.directive('loading', {})
  const passthrough: vue.FunctionalComponent = (_, { slots }) => vue.h('span', slots.default?.())
  const column: vue.FunctionalComponent<{ label: string }> = (props, { slots }) =>
    props.label === '操作' ? vue.h('section', slots.default?.({ row })) : null
  const stubs: Record<string, vue.Component> = {
    'el-table': passthrough, 'el-table-column': column, 'el-button': passthrough, 'el-tooltip': passthrough,
  }
  for (const name of new Set(panel.match(/(?<=<)el-[a-z-]+/g))) {
    app.component(name, stubs[name] ?? (() => null))
  }
  const html = await renderToString(app)
  const section = html.match(/<section>(.*?)<\/section>/s)
  assert.ok(section)
  return section[1] ?? ''
}

test('metrics-server 卸载要求平台操作记录和管理员身份，成功卸载后隐藏入口', async () => {
  const row = { code: 'metrics-server', supportedActions: ['INSTALL', 'UPGRADE', 'EDIT', 'UNINSTALL'] }
  const history = { operations: { 'metrics-server': { action: 'INSTALL', status: 'SUCCESS' } } }
  assert.match(await actionColumn(row, true, true, history), />卸载</)
  assert.doesNotMatch(await actionColumn(row), />卸载</)
  assert.doesNotMatch(await actionColumn(row, false, true, history), />卸载</)
  assert.doesNotMatch(await actionColumn(row, true, false, history), />卸载</)
  assert.doesNotMatch(await actionColumn({ ...row, supportedActions: ['INSTALL'] }, true, true, history), />卸载</)
  assert.doesNotMatch(await actionColumn(row, true, true, {
    operations: { 'metrics-server': { action: 'UNINSTALL', status: 'SUCCESS' } },
  }), />卸载</)
})

// 复用真实操作列，验证画像未声明卸载、外部安装或缺少平台权限时不展示入口。
for (const code of ['cert-manager', 'tekton', 'csi-driver-nfs', 'otel-operator', 'prometheus-operator']) {
  test(`${code} 根据当前画像的操作范围、权限和平台记录显示卸载入口`, async () => {
    const row = { code, supportedActions: ['INSTALL', 'UPGRADE', 'EDIT', 'UNINSTALL'] }
    const history = { operations: { [code]: { action: 'INSTALL', status: 'SUCCESS' } } }
    assert.match(await actionColumn(row, true, true, history), />卸载</)
    assert.doesNotMatch(await actionColumn(row), />卸载</)
    assert.doesNotMatch(await actionColumn(row, false, true, history), />卸载</)
    assert.doesNotMatch(await actionColumn(row, true, false, history), />卸载</)
    assert.doesNotMatch(await actionColumn({ ...row, supportedActions: ['INSTALL', 'UPGRADE', 'EDIT'] },
      true, true, history), />卸载</)
    assert.doesNotMatch(await actionColumn(row, true, true, {
      operations: { [code]: { action: 'UNINSTALL', status: 'SUCCESS' } },
    }), />卸载</)
  })
}

test('Longhorn 卸载同时要求配方声明、管理员权限、管理权限和已记录的计划', async () => {
  const row = { code: 'longhorn', longhorn: { nodes: ['node1'] }, supportedActions: ['UPGRADE', 'UNINSTALL'] }
  assert.match(await actionColumn(row), /卸载/)
  assert.doesNotMatch(await actionColumn({ ...row, supportedActions: ['UPGRADE'] }), /卸载/)
  assert.doesNotMatch(await actionColumn({ ...row, longhorn: null }), /卸载/)
  assert.doesNotMatch(await actionColumn(row, false), /卸载/)
  assert.doesNotMatch(await actionColumn(row, true, false), /卸载/)
})

test('在途、外部复用或操作记录不可读时隐藏卸载，预检阻断原因留在对应组件', async () => {
  const row = { code: 'longhorn', longhorn: { nodes: ['node1'] }, supportedActions: ['UNINSTALL'] }
  for (const op of [
    { status: 'PENDING', action: 'INSTALL' }, { status: 'RUNNING', action: 'UNINSTALL' },
    { status: 'SUCCESS', action: 'REUSE' }, { status: 'SUCCESS', action: 'UNINSTALL' },
  ]) {
    const html = await actionColumn(row, true, true, { operations: { longhorn: op } })
    assert.doesNotMatch(html, />卸载</)
  }
  assert.doesNotMatch(await actionColumn(row, true, true, { operationsFailed: true }), />卸载</)
  assert.doesNotMatch(await actionColumn({ ...row, state: 'UNKNOWN' }), />卸载</)
  const issue = { uninstallIssue: { code: 'longhorn', message: '仍有卷占用' } }
  assert.match(await actionColumn(row, true, true, issue), /仍有卷占用/)
  assert.doesNotMatch(await actionColumn(row, true, true, {
    uninstallIssue: { code: 'other', message: '其他组件阻断' },
  }), /其他组件阻断/)
})

test('已记录磁盘计划但安装验收失败时可以先预检残留发布', async () => {
  const row = { code: 'longhorn', longhorn: { nodes: ['n'] }, state: 'NOT_INSTALLED', supportedActions: ['UNINSTALL'] }
  const history = { operations: { longhorn: { status: 'FAILED', action: 'UNINSTALL' } } }
  assert.match(await actionColumn(row, true, true, history), /卸载/)
  assert.doesNotMatch(await actionColumn({ ...row, longhorn: null }, true, true, history), /卸载/)
})

test('GPU 复用同时要求配方声明和可复用的实时探测结果', async () => {
  const probe = {
    controllers: [], draAvailable: true, unknownScopes: [], reportedGpuNodes: 1, discoveredGpuNodes: 1,
    pluginState: 'EXTERNAL', releaseOwnership: 'ABSENT', operatorOwnership: 'ABSENT', nfdOwnership: 'EXTERNAL',
  }
  const row = { code: 'gpu-operator', gpuPreflight: probe, supportedActions: ['INSTALL', 'UPGRADE', 'REUSE'] }
  assert.match(await actionColumn(row), /沿用现有 GPU 组件/)
  assert.doesNotMatch(await actionColumn({ ...row, supportedActions: ['INSTALL', 'UPGRADE'] }), /沿用现有 GPU 组件/)
  const conflict = { ...row, gpuPreflight: { ...probe, allocationConflict: true } }
  assert.doesNotMatch(await actionColumn(conflict), /沿用现有 GPU 组件/)
})

test('无配方能力时即使有版本也不能打开安装、编辑或升级表单', (t) => {
  for (const supportedActions of [undefined, []]) {
    for (const action of ['INSTALL', 'UPGRADE', 'EDIT'] as const) {
      assert.equal(open(t, { code: 'metrics-server', supportedActions }, action).dialog.visible, false)
    }
  }
})

test('编辑按实际提交的升级动作判断能力，兼容的 EDIT 不能单独开放编辑按钮', (t) => {
  const installOnly = { code: 'metrics-server', supportedActions: ['INSTALL', 'EDIT'] }
  assert.equal(open(t, installOnly, 'INSTALL').submit().action, 'INSTALL')
  assert.equal(open(t, installOnly, 'EDIT').dialog.visible, false)
  assert.equal(open(t, installOnly, 'UPGRADE').dialog.visible, false)
  const upgradeOnly = { code: 'metrics-server', supportedActions: ['UPGRADE'] }
  assert.equal(open(t, upgradeOnly, 'INSTALL').dialog.visible, false)
  const edit = open(t, upgradeOnly, 'EDIT').submit()
  assert.equal(edit.action, 'UPGRADE')
  assert.equal(edit.targetVersion, undefined)
  assert.equal(open(t, upgradeOnly, 'UPGRADE').submit().targetVersion, '2')
})

const otel = {
  code: 'otel-operator', otelInstrumentation: true, tempoInstall: true,
  otelInstallCurrent: {
    logsEnabled: true, samplingPercentage: 33, tempoTlsMode: 'tls', gatewayReplicas: 3,
    tempoStorage: { source: 'EXTERNAL', bucketName: 'traces', endpoint: 's3:9000',
      credentialSecret: { namespace: 'monitor', name: 'trace-access' }, insecureSkipVerify: false },
    es: { endpoint: 'https://es.internal', credentialSecret: { namespace: 'monitor', name: 'log-access' } },
  },
}

for (const action of ['INSTALL', 'UPGRADE', 'EDIT'] as const) {
  test(action + ' 只调整采集副本时保留外部存储、采样率、传输方式与日志配置', (t) => {
    const { dialog, submit } = open(t, otel, action)
    dialog.otel.gatewayReplicas = 2
    const payload = submit().otel
    assert.equal(payload.gatewayReplicas, 2)
    assert.equal(payload.samplingPercentage, 33)
    assert.equal(payload.logsEnabled, true)
    assert.equal(payload.tempoTlsMode, 'tls')
    assert.equal(payload.tempoStorage.source, 'EXTERNAL')
    assert.equal(payload.tempoStorage.bucketName, 'traces')
    assert.equal(payload.tempoStorage.insecureSkipVerify, false)
    assert.equal(payload.tempoStorage.credentialSecret.name, 'trace-access')
    assert.equal(payload.es.credentialSecret.name, 'log-access')
  })
}

test('平台桶表单仅提交当前逻辑桶名，保留租户，清除过期的第二个输入', (t) => {
  const { dialog, submit } = open(t, { ...otel, otelInstallCurrent: {
    tempoStorage: { source: 'PLATFORM', bucketName: 'tempo', tenantId: 'tenant-a' },
  } }, 'EDIT')
  dialog.otel.tempoStorage.bucketName = 'new-traces'
  const storage = submit().otel.tempoStorage
  assert.equal(storage.bucketName, 'new-traces')
  assert.equal(storage.tenantId, 'tenant-a')
  assert.equal('bucket' in storage, false)
})

test('首次安装使用平台存储默认值，升级未改动不会提交整组表单', (t) => {
  const first = open(t, { ...otel, otelInstallCurrent: undefined }, 'INSTALL').submit().otel
  assert.equal(first.tempoStorage.source, 'PLATFORM')
  assert.equal(first.tempoStorage.bucketName, 'tempo')
  assert.equal('bucket' in first.tempoStorage, false)
  assert.equal(open(t, otel, 'UPGRADE').submit().otel, undefined)
})

test('升级沿用仍可用的告警网关和远程写入目标，保留 Thanos Secret', (t) => {
  const { dialog, submit } = open(t, {
    code: 'prometheus-operator', platformAlerting: true, alertGatewayUrls: ['a', 'b'],
    alertWebhookUrl: 'b', thanosRemoteWrite: true, thanosReceiveUrl: 'https://old/receive',
    defaultThanosReceiveUrl: 'https://default/receive', thanosInstall: true,
    thanosInstallCurrent: { secretName: 'existing', endpoint: 's3:9000', bucket: 'traces' },
  }, 'UPGRADE')
  assert.equal(dialog.webhookUrl, 'b')
  assert.equal(dialog.thanosUrl, 'https://old/receive')
  dialog.thanos.bucket = 'new'
  const request = submit()
  assert.equal(request.alertWebhookUrl, undefined)
  assert.equal(request.thanosReceiveUrl, undefined)
  assert.equal(request.thanosInstall.secretName, 'existing')
})

const harbor = {
  code: 'harbor', harborRegistry: true,
  harborCurrent: { host: 'repo.test', https: true, httpProxy: 'http://a:80', httpsProxy: 'http://b:80',
    noProxy: '.svc', databaseMode: 'internal', redisMode: 'internal' },
}

test('重试 Harbor 恢复 HTTPS 开关和域名，证书与私钥只允许重新填写', (t) => {
  const { dialog } = open(t, harbor, 'INSTALL')
  assert.equal(dialog.harbor.https, true)
  assert.equal(dialog.harbor.host, 'repo.test')
  assert.equal(dialog.harbor.tlsCert, '')
  assert.equal(dialog.harbor.tlsKey, '')
})

test('Harbor 只改端口时独立保留两个代理，显式清空时同时清除', (t) => {
  const edit = open(t, harbor, 'EDIT')
  edit.dialog.harbor.nodePort = 30004
  assert.equal(edit.submit().harbor.httpsProxy, 'http://b:80')
  const clear = open(t, harbor, 'EDIT')
  clear.dialog.harbor.httpProxy = ''
  const payload = clear.submit().harbor
  assert.equal(payload.httpProxy, '')
  assert.equal(payload.httpsProxy, '')
})

test('重试和升级沿用 Tekton 与 SeaweedFS 的用户选项', (t) => {
  const tekton = open(t, { code: 'tekton', tektonProfile: true, tektonProfileCurrent: 'basic' }, 'UPGRADE')
  assert.equal(tekton.dialog.tektonProfile, 'basic')
  const weed = open(t, { code: 'seaweedfs', seaweedStorage: true,
    seaweedCurrent: { storageClass: 'local', volumeReplicas: 3, adminEnabled: true } }, 'INSTALL')
  assert.equal(weed.dialog.seaweed.storageClass, 'local')
  assert.equal(weed.dialog.seaweed.volumeReplicas, 3)
  assert.equal(weed.dialog.seaweed.adminEnabled, true)
})

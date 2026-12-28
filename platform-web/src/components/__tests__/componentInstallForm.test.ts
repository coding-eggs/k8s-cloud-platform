import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test, type TestContext } from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import * as gpu from '../../utils/gpuOperator.ts'
import * as calico from '../../utils/calicoInstall.ts'
import * as hbone from '../../utils/hboneWindows.ts'
import * as https from '../../utils/istioHttps.ts'

// 执行组件真实的打开和提交逻辑，拦截发给父页面的安装事件。
const panel = readFileSync(new URL('../cluster/ClusterComponentsPanel.vue', import.meta.url), 'utf8')
const script = compileScript(parse(panel).descriptor, { id: 'component-install' }).content
const code = ts.transpileModule(script, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText

function open(t: TestContext, status: Record<string, unknown>, action: 'INSTALL' | 'EDIT' | 'UPGRADE') {
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const row = { installedChartVersion: '1', availableVersions: ['2'], ...status }
  const props = {
    clusterId: 'c1', canRefresh: true, operations: {}, loading: false,
    statuses: [row, { code: 'cert-manager', state: 'INSTALLED_HEALTHY' }],
  }
  const imports: Record<string, unknown> = {
    vue, 'vue-router': { useRouter: () => ({}) },
    '@/stores/permission': { usePermission: () => ({ isAdmin: true }) },
    '@/utils/gpuOperator': gpu, '@/utils/calicoInstall': calico,
    '@/utils/hboneWindows': hbone, '@/utils/istioHttps': https,
    'element-plus': { ElMessage: { error: assert.fail, warning: assert.fail } },
  }
  const exports: Record<string, any> = {}
  let submitted: Record<string, any> | undefined
  function emit(event: string, request: Record<string, unknown>) {
    if (event === 'apply') submitted = JSON.parse(JSON.stringify(request))
  }
  runInNewContext(code, { exports, require: (id: string) => imports[id] ?? {} })
  const view = scope.run(() => exports.default.setup(props, { expose() {}, emit }))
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

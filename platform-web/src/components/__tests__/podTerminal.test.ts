import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import { setImmediate } from 'node:timers/promises'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import * as codes from '../../apiCodes.ts'
import * as pages from '../../pageCodes.ts'

const { podExec, platformPodExec } = codes.apiCodes

// 直接运行真实的组件 setup 和权限 store，只替换浏览器、终端和网络边界。
function compile(path: string) {
  const text = readFileSync(new URL(path, import.meta.url), 'utf8')
  const source = path.endsWith('.vue') ? compileScript(parse(text).descriptor, { id: 'terminal' }).content : text
  return ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
}
const store = compile('../../stores/permission.ts')
const component = compile('../PodTerminal.vue')

async function mount(cluster = false) {
  const sockets: Array<{
    onopen(): void
    onerror?(event: object): void
    onclose(event: { code: number }): void
    onmessage(event: { data: string }): void
  }> = []
  const me = { permissions: [cluster ? platformPodExec : podExec] as string[], platformRoles: cluster ? ['admin'] : [] }
  const userApi = { me: async () => me }
  let start!: () => void
  let dispose!: () => void
  const imports: Record<string, unknown> = {
    vue: { ...vue, onMounted: (fn: () => void) => { start = fn }, onBeforeUnmount: (fn: () => void) => { dispose = fn } },
    '@/api': { userApi }, '@/apiCodes': codes, '@/pageCodes': pages,
    '@/auth/oauth': {
      getAccessToken: () => 'test', getCurrentTenant: () => cluster ? null : { tenantId: 't' },
      onTokenChanged() {}, async renewIfDue() {},
    },
    '@xterm/xterm': { Terminal: class { open() {} loadAddon() {} onData() {} focus() {} write() {} dispose() {} } },
    '@xterm/addon-fit': { FitAddon: class { fit() {} } },
    '@xterm/xterm/css/xterm.css': {}, '@/utils/terminalInput': {}, '@/utils/terminalHeartbeat': {},
  }
  function load(script: string) {
    const exports: Record<string, any> = {}
    runInNewContext(script, {
      exports, require: (id: string) => imports[id], URLSearchParams,
      location: { protocol: 'http:', host: 'localhost' },
      window: { addEventListener() {}, removeEventListener() {} },
      setInterval: () => 1, clearInterval() {},
      WebSocket: class {
        constructor() { sockets.push(this) }
        onopen() {} onclose() {} onmessage() {} close() {} send() {}
      },
    })
    return exports
  }
  const permission = load(store)
  imports['@/stores/permission'] = permission
  const perm = permission.usePermission()
  await perm.load()
  const view = load(component).default.setup(
    { scope: cluster ? 'cluster' : 'namespace', tenantId: cluster ? undefined : 't', clusterId: 'c', namespace: 'ns', name: 'pod' },
    { expose() {} },
  )
  view.containerEl.value = {}
  start()
  await setImmediate()
  assert.equal(sockets.length, 1)
  return { view, perm, me, userApi, sockets, dispose }
}

test('租户终端撤权后同步隐藏入口，重连不发握手，恢复权限后可手动重连', async () => {
  const { view, perm, me, sockets } = await mount()
  sockets[0].onopen()
  me.permissions = []
  sockets[0].onclose({ code: 1008 })
  await setImmediate()
  assert.equal(perm.has(podExec), false)
  assert.equal(perm.canExecPod('t'), false)
  assert.match(view.errorMsg.value, /终端权限/)
  await view.reconnect()
  assert.equal(sockets.length, 1)
  me.permissions = [podExec]
  await view.reconnect()
  assert.equal(perm.has(podExec), true)
  assert.equal(perm.canExecPod('t'), true)
  assert.equal(perm.canExecPod('other'), false)
  assert.equal(sockets.length, 2)
})

test('集群终端握手失败后复核管理员角色，单独保留权限码不能重连', async () => {
  const { view, me, sockets } = await mount(true)
  me.platformRoles = []
  sockets[0].onerror?.({})
  sockets[0].onclose({ code: 1006 })
  await setImmediate()
  assert.match(view.errorMsg.value, /终端权限/)
  await view.reconnect()
  assert.equal(sockets.length, 1)
})

test('权限查询故障不误报撤权，不清空已加载的页面权限，也不以缓存放行重连', async () => {
  const { view, perm, userApi, sockets } = await mount()
  userApi.me = async () => { throw new Error('offline') }
  sockets[0].onclose({ code: 1008 })
  await setImmediate()
  assert.match(view.errorMsg.value, /无法确认|网络/)
  assert.equal(perm.has(podExec), true)
  await view.reconnect()
  assert.equal(sockets.length, 1)
})

test('正常退出保持退出码，重连期间关闭弹窗不再建立连接', async () => {
  const { view, dispose, sockets } = await mount()
  sockets[0].onmessage({ data: '{"type":"exit","code":0}' })
  sockets[0].onclose({ code: 1000 })
  assert.equal(view.exitCode.value, 0)
  const pending = view.reconnect()
  dispose()
  await pending
  assert.equal(sockets.length, 1)
})

test('操作菜单复核权限，重叠查询合并，重新授权不自动重开会话', async () => {
  const { view, perm, me, userApi, sockets } = await mount()
  sockets[0].onopen()
  let calls = 0
  userApi.me = async () => { calls++; return me }
  me.permissions = []
  perm.refreshOnOpen(false)
  assert.equal(calls, 0)
  perm.refreshOnOpen(true)
  perm.refreshOnOpen(true)
  await setImmediate()
  assert.equal(calls, 1)
  assert.equal(perm.canExecPod('t'), false)
  assert.equal(view.status.value, 'closed')
  me.permissions = [podExec]
  perm.refreshOnOpen(true)
  await setImmediate()
  assert.equal(perm.canExecPod('t'), true)
  assert.equal(sockets.length, 1)
})

test('仍有权限时，策略断开和网络握手失败都不误报撤权', async () => {
  const { view, sockets } = await mount()
  sockets[0].onopen()
  sockets[0].onclose({ code: 1008 })
  await setImmediate()
  assert.match(view.errorMsg.value, /会话授权/)
  await view.reconnect()
  sockets[1].onerror?.({})
  sockets[1].onclose({ code: 1006 })
  await setImmediate()
  assert.match(view.errorMsg.value, /网络/)
  assert.doesNotMatch(view.errorMsg.value, /没有.*权限/)
})

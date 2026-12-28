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
import * as terminalInput from '../../utils/terminalInput.ts'
import * as terminalHeartbeat from '../../utils/terminalHeartbeat.ts'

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
    sent: Array<Record<string, unknown>>
    closed: boolean
    onopen(): void
    onerror?(event: object): void
    onclose(event: { code: number }): void
    onmessage(event: { data: string }): void
  }> = []
  const me = { permissions: [cluster ? platformPodExec : podExec] as string[], platformRoles: cluster ? ['admin'] : [] }
  const userApi = { me: async () => me }
  let start!: () => void
  let dispose!: () => void
  let input!: (data: string) => void
  let fit!: () => void
  let tick!: () => void
  let now = 1
  const terminal = { cols: 90, rows: 25, options: { disableStdin: false } }
  const imports: Record<string, unknown> = {
    vue: { ...vue, onMounted: (fn: () => void) => { start = fn }, onBeforeUnmount: (fn: () => void) => { dispose = fn } },
    '@/api': { userApi }, '@/apiCodes': codes, '@/pageCodes': pages,
    '@/auth/oauth': {
      getAccessToken: () => 'test', getCurrentTenant: () => cluster ? null : { tenantId: 't' },
      onTokenChanged() {}, async renewIfDue() {},
    },
    '@xterm/xterm': { Terminal: class {
      constructor(options: { disableStdin?: boolean }) { Object.assign(terminal.options, options) }
      get options() { return terminal.options }
      get cols() { return terminal.cols }
      get rows() { return terminal.rows }
      onData(fn: (data: string) => void) { input = fn }
      open() {} loadAddon() {} focus() {} write() {} dispose() {}
    } },
    '@xterm/addon-fit': { FitAddon: class { fit() {} } },
    '@xterm/xterm/css/xterm.css': {}, '@/utils/terminalInput': terminalInput, '@/utils/terminalHeartbeat': terminalHeartbeat,
  }
  function load(script: string) {
    const exports: Record<string, any> = {}
    runInNewContext(script, {
      exports, require: (id: string) => imports[id], URLSearchParams,
      location: { protocol: 'http:', host: 'localhost' },
      window: {
        addEventListener(name: string, listener: () => void) { if (name === 'resize') fit = listener },
        removeEventListener() {},
      },
      Date: { now: () => now },
      setInterval: (listener: () => void) => { tick = listener; return 1 }, clearInterval() {},
      WebSocket: class {
        static OPEN = 1
        readyState = 1
        closed = false
        sent: Array<Record<string, unknown>> = []
        constructor() { sockets.push(this) }
        onopen() {} onclose() {} onmessage() {}
        close() { this.closed = true; this.readyState = 3 }
        send(frame: string) { this.sent.push(JSON.parse(frame)) }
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
  return { view, perm, me, userApi, sockets, dispose, terminal, input, fit, advance(ms: number) { now += ms; tick() } }
}

test('浏览器握手和 pong 不代表容器就绪，ready 后同步最新尺寸并开放输入', async () => {
  const { view, sockets, input, terminal, fit } = await mount()
  const socket = sockets[0]
  socket.onopen()
  socket.onmessage({ data: '{"type":"pong"}' })
  socket.onmessage({ data: '{"type":"output","data":"welcome"}' })
  assert.equal(view.status.value, 'connecting')
  assert.equal(terminal.options.disableStdin, true)
  terminal.cols = 109
  terminal.rows = 33
  fit()
  input('early')
  assert.deepEqual(socket.sent, [])
  socket.onmessage({ data: '{"type":"ready"}' })
  socket.onmessage({ data: '{"type":"ready"}' })
  assert.equal(view.status.value, 'open')
  assert.equal(terminal.options.disableStdin, false)
  input('中文😀')
  assert.deepEqual(socket.sent, [{ type: 'resize', cols: 109, rows: 33 }, { type: 'input', data: '中文😀' }])
})

test('退出后关闭连接，旧会话的迟到 ready 不能重新开放输入', async () => {
  const { view, sockets, input, terminal } = await mount()
  const first = sockets[0]
  first.onopen()
  first.onmessage({ data: '{"type":"ready"}' })
  first.onmessage({ data: '{"type":"exit","code":7}' })
  first.onmessage({ data: '{"type":"ready"}' })
  assert.equal(first.closed, true)
  assert.equal(terminal.options.disableStdin, true)
  first.onclose({ code: 1000 })
  assert.equal(view.exitCode.value, 7)
  await view.reconnect()
  sockets[1].onopen()
  first.onmessage({ data: '{"type":"ready"}' })
  input('stale')
  assert.equal(view.status.value, 'connecting')
  assert.deepEqual(sockets[1].sent, [])
  sockets[1].onmessage({ data: '{"type":"ready"}' })
  assert.equal(view.status.value, 'open')
})

test('上游未就绪时持续收到中继心跳也会超时并允许重新连接', async () => {
  const { view, sockets, advance } = await mount()
  sockets[0].onopen()
  advance(30_000)
  sockets[0].onmessage({ data: '{"type":"pong"}' })
  advance(31_000)
  assert.equal(view.status.value, 'closed')
  assert.equal(sockets[0].closed, true)
  assert.match(view.errorMsg.value, /超时/)
  await view.reconnect()
  assert.equal(sockets.length, 2)
})

test('握手后收到执行失败的错误帧时保留原提示并停止输入', async () => {
  const { view, sockets, terminal } = await mount(true)
  sockets[0].onopen()
  sockets[0].onmessage({ data: '{"type":"error","message":"终端连接建立失败"}' })
  sockets[0].onclose({ code: 1011 })
  assert.equal(view.errorMsg.value, '终端连接建立失败')
  assert.equal(view.status.value, 'closed')
  assert.equal(terminal.options.disableStdin, true)
  assert.equal(sockets[0].closed, true)
})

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

<script setup lang="ts">
/**
 * Pod exec 完整终端（xterm.js）。
 * WS 协议（与 k8s-server PodExecWebSocketHandler 对齐，经 platform-api 中继）：
 *   C→S: {"type":"input","data"} / {"type":"resize","cols","rows"} / {"type":"ping"}
 *   S→C: {"type":"ready"} / {"type":"output","data"} / {"type":"exit","code"} / {"type":"error","message"} / {"type":"pong"}
 * 浏览器握手只表示已连上 API。执行面发出 ready 后才开放输入，并同步当前窗口尺寸。
 *
 * 心跳（utils/terminalHeartbeat）：每 10s 检查一次，距上次 ping 满 25s 发 ping（api 中继直接回 pong、
 * 不转发给 k8s-server），让 nginx / 网关 / LB 这几跳都看到流量（常见 LB 空闲上限 60s）。
 * 连续 60s 收不到任何帧（输出或 pong）→ 主动断开并提示（最晚 70s 内发现）。
 * 断开后可「重新连接」：token 快过期先续期，再新建连接 = 新的 shell 会话，旧会话状态不保留。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Terminal } from '@xterm/xterm'
import { FitAddon } from '@xterm/addon-fit'
import '@xterm/xterm/css/xterm.css'
import { getAccessToken, renewIfDue } from '@/auth/oauth'
import { usePermission } from '@/stores/permission'
import { chunkTerminalInput } from '@/utils/terminalInput'
import { HEARTBEAT_CHECK_MS, heartbeatAction } from '@/utils/terminalHeartbeat'

const props = defineProps<{
  /** scope=cluster（节点详情等集群域）：走 admin client，无需 tenantId */
  scope?: 'namespace' | 'cluster'
  tenantId?: string
  clusterId: string
  namespace: string
  name: string
  container?: string
}>()

const containerEl = ref<HTMLElement | null>(null)
const status = ref<'connecting' | 'open' | 'closed'>('connecting')
const exitCode = ref<number | null>(null)
const errorMsg = ref('')
const perm = usePermission()
const allowed = computed(() => props.scope === 'cluster'
  ? perm.canExecClusterPod
  : perm.canExecPod(props.tenantId))
const denied = '当前账号没有此 Pod 的终端权限。请联系管理员授权后再重连。'

let term: Terminal | null = null
let fit: FitAddon | null = null
let ws: WebSocket | null = null
let pingTimer: ReturnType<typeof setInterval> | null = null
let lastFrameAt = 0
let lastPingAt = 0

function focusTerm(): void {
  term?.focus()
}

function buildUrl(): string {
  const proto = location.protocol === 'https:' ? 'wss' : 'ws'
  const q = new URLSearchParams({
    access_token: getAccessToken() ?? '',
    clusterId: props.clusterId,
    namespace: props.namespace,
    name: props.name,
  })
  const endpoint = props.scope === 'cluster' ? '/ws/cluster/pod/exec' : '/ws/pod/exec'
  if (props.scope !== 'cluster' && props.tenantId) {
    q.set('tenantId', props.tenantId)
  }
  if (props.container) q.set('container', props.container)
  return `${proto}://${location.host}/api${endpoint}?${q.toString()}`
}

function send(obj: Record<string, unknown>): void {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj))
  }
}

function doFit(): void {
  try {
    fit?.fit()
    if (status.value === 'open' && term && term.cols > 0 && term.rows > 0) {
      send({ type: 'resize', cols: term.cols, rows: term.rows })
    }
  } catch {
    /* 容器未就绪时忽略 */
  }
}

function stopHeartbeat(): void {
  if (pingTimer !== null) {
    clearInterval(pingTimer)
    pingTimer = null
  }
}

/** 每 10s 一个 tick：静默超限判断线，否则到点发 ping */
function startHeartbeat(): void {
  stopHeartbeat()
  lastFrameAt = Date.now()
  lastPingAt = lastFrameAt
  pingTimer = setInterval(() => {
    const now = Date.now()
    const action = heartbeatAction(now, lastFrameAt, lastPingAt)
    if (action === 'dead') {
      errorMsg.value = status.value === 'connecting' ? '等待容器终端就绪超时，请重试' : '心跳超时'
      markClosed(`\r\n\x1b[90m[${errorMsg.value}]\x1b[0m\r\n`)
      ws?.close()
    } else if (action === 'ping') {
      lastPingAt = now
      send({ type: 'ping' })
    }
  }, HEARTBEAT_CHECK_MS)
}

/** 置为 closed 并在终端写一行提示（只写一次） */
function markClosed(line: string): void {
  stopHeartbeat()
  if (status.value !== 'closed') {
    status.value = 'closed'
    if (term) term.options.disableStdin = true
    term?.write(line)
  }
}

// WebSocket 握手失败时浏览器拿不到 HTTP 状态。只有权限查询成功才能判定撤权。
async function accessError(): Promise<string> {
  try {
    await renewIfDue()
  } catch {
    return '无法确认登录状态，请检查网络后重试。'
  }
  const loaded = await perm.load()
  if (!getAccessToken()) return '登录已失效，请重新登录。'
  if (!loaded) return '无法确认终端权限，请检查网络后重试。'
  return allowed.value ? '' : denied
}

// 弹窗保留断开原因。其他入口刷新权限时也要断开已失去授权的会话。
watch(() => perm.ready && !allowed.value, (blocked) => {
  if (!blocked || !ws || status.value === 'closed') return
  errorMsg.value = denied
  markClosed('\r\n[终端权限已变更]\r\n')
  ws.close()
})

async function connect(): Promise<void> {
  stopHeartbeat()
  status.value = 'connecting'
  exitCode.value = null
  errorMsg.value = ''
  const reason = await accessError()
  if (!term) return // 等待权限查询时已关闭弹窗或切换容器
  if (reason) {
    errorMsg.value = reason
    status.value = 'closed'
    return
  }
  const socket = new WebSocket(buildUrl())
  ws = socket
  // 旧连接的迟到事件不能改动新连接的状态
  const current = () => ws === socket
  socket.onopen = () => {
    if (!current() || status.value !== 'connecting') return
    // 等待上游期间维持中继心跳，pong 不能延长等待 ready 的期限。
    startHeartbeat()
  }
  socket.onmessage = (ev) => {
    if (!current() || !term || status.value === 'closed') return
    if (status.value === 'open') lastFrameAt = Date.now()
    try {
      const msg = JSON.parse(String(ev.data)) as { type: string; data?: string; code?: number; message?: string }
      switch (msg.type) {
        case 'ready':
          if (status.value !== 'connecting') return
          lastFrameAt = Date.now()
          status.value = 'open'
          // 等待期间窗口可能已变化，先同步最新尺寸再接收键盘和粘贴输入。
          doFit()
          term.options.disableStdin = false
          focusTerm()
          break
        case 'output':
          term.write(msg.data ?? '')
          break
        case 'exit':
          exitCode.value = msg.code ?? null
          markClosed(`\r\n\x1b[90m[进程已退出，code=${msg.code ?? '?'}]\x1b[0m\r\n`)
          socket.close()
          break
        case 'error':
          errorMsg.value = msg.message ?? '未知错误'
          markClosed(`\r\n\x1b[31m[错误] ${errorMsg.value}\x1b[0m\r\n`)
          socket.close()
          break
      }
    } catch {
      /* 非 JSON 帧忽略 */
    }
  }
  // 握手错误也会触发 close，统一在这里复核，避免 error 和 close 重复请求。
  socket.onclose = async (event) => {
    if (!current() || status.value === 'closed') return
    const handshakeFailed = status.value === 'connecting'
    markClosed('\r\n\x1b[90m[连接已断开]\x1b[0m\r\n')
    if (event.code !== 1008 && !handshakeFailed) return
    errorMsg.value = '正在确认终端权限…'
    const reason = await accessError()
    if (!current()) return
    errorMsg.value = reason || (event.code === 1008
      ? '会话授权已失效，请确认集群和命名空间仍可访问后重连。'
      : '连接失败，请检查网络和命名空间访问权限。')
  }
}

async function reconnect(): Promise<void> {
  if (status.value !== 'closed') return
  const previous = ws
  ws = null
  previous?.close()
  term?.write('\r\n\x1b[90m[正在打开新的会话…]\x1b[0m\r\n')
  await connect()
}

onMounted(() => {
  if (!containerEl.value) return
  term = new Terminal({
    disableStdin: true,
    cursorBlink: true,
    fontSize: 13,
    fontFamily: "Consolas, 'JetBrains Mono', monospace",
    theme: {
      background: '#0d1117',
      foreground: '#e6edf3',
    },
  })
  fit = new FitAddon()
  term.loadAddon(fit)
  term.open(containerEl.value)
  doFit()

  // 大段粘贴切块发：整段一帧会超 api（Tomcat）WS 文本缓冲 8192 字符 → 1009 断开
  term.onData((data) => {
    if (status.value !== 'open') return
    chunkTerminalInput(data).forEach((part) => send({ type: 'input', data: part }))
  })
  window.addEventListener('resize', doFit)

  void connect()
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', doFit)
  stopHeartbeat()
  const socket = ws
  ws = null
  try {
    socket?.close()
  } catch {
    /* ignore */
  }
  term?.dispose()
  term = null
})
</script>

<template>
  <div class="terminal-wrap">
    <div class="terminal-status">
      <span v-if="status === 'connecting'" class="muted">连接中…</span>
      <span v-else-if="status === 'open'" class="ok">已连接</span>
      <template v-else>
        <span class="bad">
          已断开<template v-if="exitCode !== null">（exit {{ exitCode }}）</template><template v-if="errorMsg">：{{ errorMsg }}</template>
        </span>
        <el-button size="small" link type="primary" @click="reconnect">{{ allowed ? '重新连接' : '重新检查并连接' }}</el-button>
        <span v-if="!errorMsg" class="muted">将打开新的会话</span>
      </template>
    </div>
    <div ref="containerEl" class="terminal-box" @click="focusTerm" />
  </div>
</template>

<style scoped>
.terminal-wrap {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.terminal-status {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}
.terminal-status .ok {
  color: var(--el-color-success);
}
.terminal-status .bad {
  color: var(--el-color-danger);
}
.muted {
  color: var(--text-3);
}
.terminal-box {
  height: 480px;
  padding: 6px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: #0d1117;
  overflow: hidden;
}
</style>

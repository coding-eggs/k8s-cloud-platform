/** Service 端口表单：一行一个端口（同时描述 Gateway listener） */
export interface PortRow {
  name: string
  port: string
  targetPort: string
  protocol: string
  nodePort: string
  /** Gateway listener 协议：HTTP / HTTPS / TLS / TCP / UDP；空 = 仅 Service，不监听 */
  listener: string
  /** HTTPS/TLS 的 TLS 模式：Terminate / Passthrough */
  tlsMode: string
  /** Terminate 的证书 Secret；Passthrough 不需要 */
  tlsSecret: string
}

export const LISTENER_PROTOCOLS = ['HTTP', 'HTTPS', 'TLS', 'TCP', 'UDP']

/** 检查 Service 端口和实际监听端口。NodePort 范围由各集群决定。 */
export function validatePortRows(
  rows: PortRow[],
  pool?: { from: number | null; to: number | null },
): string | null {

  if (!rows.length) return '至少保留一个端口'
  const names = new Set<string>()
  const keys = new Set<string>()
  const nodePorts = new Set<string>()
  const listeners = new Set<string>()
  const from = pool?.from
  const to = pool?.to
  const activePool = from != null && to != null
  for (const r of rows) {
    const name = r.name.trim()
    const port = r.port.trim()
    if (!name) return '端口名称不能为空'
    if (names.has(name)) return `端口名称重复：${name}`
    names.add(name)
    if (!/^\d+$/.test(port)) return `「${name}」的端口需要是数字`
    if (Number(port) < 1 || Number(port) > 65535) return `「${name}」的端口需要在 1-65535 之间`
    const key = `${Number(port)}/${r.protocol}`
    if (keys.has(key)) return `端口重复：${key}`
    keys.add(key)
    const target = r.targetPort.trim()
    if (target && !/^\d+$/.test(target) && !/^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/.test(target)) {
      return `「${name}」的 targetPort 需要是数字或端口名`
    }
    const node = r.nodePort.trim()
    if (node) {
      if (!/^\d+$/.test(node)) return `「${name}」的 nodePort 需要是数字`
      if (nodePorts.has(node)) return `nodePort 重复：${node}`
      nodePorts.add(node)
    }
    const listener = r.listener.trim()
    if (!listener) continue
    if (name === 'harbor-https') return 'harbor-https 是 Harbor 的保留监听名称'
    if (!LISTENER_PROTOCOLS.includes(listener)) {
      return `「${name}」的监听协议不支持：${listener}`
    }
    const transport = listener === 'UDP' ? 'UDP' : 'TCP'
    if (r.protocol !== transport) return `「${name}」的 ${listener} 监听要求 Service 使用 ${transport}`
    // 表单没有 hostname，只有不同传输协议能共享同一目标端口。
    const effective = Number(target || port)
    if ((target && !/^\d+$/.test(target)) || effective < 1 || effective > 65535) {
      return `「${name}」启用监听时 targetPort 需要是 1-65535 的数字`
    }
    if (activePool && effective >= from && effective <= to) {
      return `「${name}」的监听端口 ${effective} 与应用端口池重叠`
    }
    const endpoint = `${effective}/${transport}`
    if (listeners.has(endpoint)) return `监听端口重复：${endpoint}`
    listeners.add(endpoint)
    if (listener === 'HTTPS' || listener === 'TLS') {
      const mode = r.tlsMode.trim() || (listener === 'HTTPS' ? 'Terminate' : 'Passthrough')
      if (mode !== 'Terminate' && mode !== 'Passthrough') {
        return `「${name}」的 TLS 模式不支持：${mode}`
      }
      if (listener === 'HTTPS' && mode === 'Passthrough') {
        return `「${name}」的 HTTPS 只能 Terminate`
      }
      if (mode === 'Terminate' && !r.tlsSecret.trim()) {
        return `「${name}」选 Terminate 时必须填证书 Secret`
      }
    }
  }
  if (listeners.size > 64) return 'Gateway 最多允许 64 条监听'
  if (activePool && !listeners.size) return '应用端口池依赖 external-gateway，请至少保留一条监听'
  return null
}

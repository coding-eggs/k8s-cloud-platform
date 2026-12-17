export interface GpuEntry { host?: string | null; port?: number | null }
export interface GpuHook extends GpuEntry {
  namespace?: string
  configuration?: string
  name?: string
  uid?: string
  state: string
}
export interface GpuInspection { hooks: GpuHook[]; error?: string }
export interface GpuSync { verified: string[]; failed: string[] }

const statuses: Record<string, string> = {
  FAILED: '查询失败', MISSING: '规则缺失', INVALID: '规则异常', ORPHAN: '登记缺失',
  DIRECT: '直连模式', NONE: '未启用', LOADING: '查询中',
}
export function admissionStatus(entry: GpuEntry | null, hook: GpuHook): string {
  if (hook.state !== 'MANAGED') return statuses[hook.state] ?? '待确认'
  if (!entry?.host || !entry.port) return '端口待确认'
  if (entry.host !== hook.host) return '域名错误'
  return entry.port === hook.port ? '端口正常' : '端口错误'
}

export async function mapClusters<T>(items: T[], read: (item: T) => Promise<void>) {
  let cursor = 0
  async function worker() {
    while (cursor < items.length) await read(items[cursor++]!)
  }
  await Promise.all(Array.from({ length: Math.min(items.length, 4) }, worker))
}

import type { AppServiceDesired, AppServiceIngress } from '../types'

export function isGatewayExpose(value: unknown): boolean {
  return value === 'gateway-http' || value === 'gateway-https' || value === 'gateway-tcp'
}

/** 期望配置中只保留当前暴露方式使用的字段。网关端口由平台分配。 */
export function cleanExposure(d: AppServiceDesired): void {
  if (!d.port || (d.expose !== 'nodeport' && !isGatewayExpose(d.expose))) delete d.expose
  if (d.expose !== 'nodeport') delete d.nodePort
  // 网关域名和证书由平台管理，连同灰度快照都只允许透传路径前缀。
  delete d.gatewayTlsSecret
  delete d.gatewayHostname
  const prefix = d.gatewayPathPrefix?.trim()
  if (d.expose !== 'gateway-https' || !prefix || prefix === '/') delete d.gatewayPathPrefix
  else d.gatewayPathPrefix = prefix.endsWith('/') && !prefix.includes('//') ? prefix.slice(0, -1) : prefix
}

export function gatewayPathProblem(d: AppServiceDesired): string {
  if (!d.port || d.expose !== 'gateway-https') return ''
  const prefix = d.gatewayPathPrefix?.trim()
  if (prefix && (prefix.length > 512 || !/^\/[a-zA-Z0-9._~/-]*$/.test(prefix)
    || prefix.includes('//') || prefix.split('/').some(s => s === '.' || s === '..'))) {
    return '路径须以 / 开头，最长 512 个字符，仅支持字母、数字和 . _ ~ - /，不允许 //、. 或 .. 路径段'
  }
  return ''
}

export function gatewayStatus(ing?: AppServiceIngress | null): { text: string; type: 'success' | 'danger' | 'info' } {
  if (ing?.reason === 'PendingRelease') return { text: '已预留，待发布', type: 'info' }
  if (!ing || ing.programmed == null) return { text: '状态未知', type: 'info' }
  if (ing.conflicted) return { text: '端口冲突', type: 'danger' }
  return ing.programmed ? { text: '已生效', type: 'success' } : { text: '未生效', type: 'danger' }
}

/** 只读网关入口返回的线上数据，避免把待发布的域名或路径写入当前访问地址。 */
export function gatewayAddress(ing: AppServiceIngress | null | undefined, nodeHost?: string | null): string {
  if (!ing?.port || ing.reason === 'PendingRelease') return ''
  const https = ing.protocol === 'HTTPS'
  const host = https ? ing.hostname : nodeHost
  if (!host) return ''
  const endpoint = (host.includes(':') && !host.startsWith('[') ? '[' + host + ']' : host) + ':' + ing.port
  if (https) return 'https://' + endpoint + (ing.pathPrefix || '/')
  return ing.protocol === 'HTTP' ? 'http://' + endpoint : endpoint
}

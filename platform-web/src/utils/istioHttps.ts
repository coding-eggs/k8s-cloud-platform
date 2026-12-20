import type { K8sIstioHttps, K8sIstioHttpsInstall } from '../types'

export const ISTIO_HTTPS_DEFAULTS: Readonly<K8sIstioHttps> = {
  hostname: 'ackcp.cloud',
  secretName: 'ackcp-cloud-tls',
}

export type IstioHttpsMode = 'unchanged' | 'existing' | 'import'
export type PemField = 'tlsCert' | 'tlsKey'

/** 两次检查，展示上传控件前检查页面，提交时再确认实际组件 API 与当前安全页面同源。 */
export function canImportIstioPem(secureContext: boolean, page: string, api = '/api/cluster/components/apply'): boolean {
  if (!secureContext) return false
  try {
    const origin = new URL(page)
    const target = new URL(api, origin)
    if (target.origin !== origin.origin) return false
    return target.protocol === 'https:' || (target.protocol === 'http:' &&
      ['localhost', '127.0.0.1', '[::1]'].includes(target.hostname))
  } catch {
    return false
  }
}

function dnsName(value: string): boolean {
  return value.length <= 253 && value.split('.').every(s => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(s))
}

/** 只构造顶层 istioHttps。回填和引用模式均显式挑选非敏感字段。 */
export function istioHttpsRequest(
  mode: IstioHttpsMode, fields: K8sIstioHttps, current: K8sIstioHttps | null | undefined,
  pem: Partial<Record<PemField, string>>, secure: boolean,
): K8sIstioHttpsInstall | string | undefined {
  if (mode === 'unchanged') return
  const hostname = fields.hostname.trim().toLowerCase()
  const secretName = mode === 'import' ? ISTIO_HTTPS_DEFAULTS.secretName : fields.secretName?.trim() || ''
  if (!dnsName(hostname) || /^\d+(?:\.\d+){3}$/.test(hostname)) {
    return '应用网关 HTTPS 需要具体域名，不含 IP、协议、端口、路径或通配符'
  }
  if (!dnsName(secretName)) return '请填写 istio-system 中的 TLS Secret 名称，不带命名空间前缀'
  if (mode === 'existing') {
    if (current?.hostname === hostname && current.secretName === secretName) return
    return { hostname, secretName }
  }
  if (!secure) return '请使用 HTTPS 打开管理端后导入证书和私钥'
  const tlsCert = pem.tlsCert?.trim()
  const tlsKey = pem.tlsKey?.trim()
  if (!tlsCert || !tlsKey) return '请同时提供 PEM 格式的证书链和私钥'
  if (!/^(?:-----BEGIN CERTIFICATE-----[a-zA-Z0-9+/=\s]+-----END CERTIFICATE-----\s*)+$/.test(tlsCert)) {
    return '证书链需要 PEM 格式，请检查文件内容'
  }
  if (!/^-----BEGIN ((?:RSA |EC )?PRIVATE KEY)-----[a-zA-Z0-9+/=\s]+-----END \1-----$/.test(tlsKey)) {
    return '请提供未加密的 PEM 私钥'
  }
  return { hostname, secretName, tlsCert, tlsKey }
}

/** 不把 PEM 放入 Vue 事件数据。父页面同步取走一次后，闭包中不再持有本次请求。 */
export function takeIstioHttpsOnce(request: K8sIstioHttpsInstall) {
  let pending: K8sIstioHttpsInstall | undefined = request
  return () => {
    const value = pending
    pending = undefined
    return value
  }
}

import type { CertificateIssue, CertificatePolicy } from '../api/certificates'
import type { usePermission } from '../stores/permission'
import type { K8sSecret } from '../types'
import { apiCodes } from '../apiCodes.ts'
import { pageCodes } from '../pageCodes.ts'
import { ipToBigInt, isIp } from './ipUtil.ts'

export type CertificateMode = 'cluster' | 'admin' | 'tenant'
type CertificatePermissions = Pick<ReturnType<typeof usePermission>, 'isAdmin' | 'platformRoles' | 'currentTenant' | 'has'>

// 租户视图决定查询范围。平台管理员切换到该视图后仍走平台接口，只有集群页可配置签发者和策略。
export function certificateAccess(perm: CertificatePermissions, clusterPage: boolean): {
  mode: CertificateMode; canWrite: boolean
} | null {
  if (perm.isAdmin && perm.has(pageCodes.clusterCertificate) && perm.has(apiCodes.clusterManage)) {
    return { mode: clusterPage ? 'cluster' : 'admin', canWrite: true }
  }
  if (clusterPage || perm.platformRoles.length || !perm.currentTenant
    || !perm.has(pageCodes.certificate) || !perm.has(apiCodes.certificateRead)) return null
  return { mode: 'tenant', canWrite: perm.has(apiCodes.certificateManage) }
}

export function platformCertificateSecret(secret: K8sSecret): boolean {
  return secret.labels?.['platform.coding/managed-by'] === 'cert-manager'
}

export function certificateOf(secret: K8sSecret): string {
  return secret.annotations?.['cert-manager.io/certificate-name'] ?? ''
}

export function splitNames(input: string): string[] {
  return [...new Set(input.trim().toLowerCase().split(/[\s,，]+/).filter(Boolean))]
}

export function validResourceName(name: string): boolean {
  return name.length <= 253 && name.split('.').every(label =>
    label.length <= 63 && /^[a-z0-9](?:[-a-z0-9]*[a-z0-9])?$/.test(label))
}

function namesError(names: string[], ips: string[]): string {
  if (!names.length && !ips.length) return '请至少填写一个 DNS 名称或 IP 地址'
  if (names.length > 100 || ips.length > 100) return 'DNS 名称和 IP 地址各最多 100 个'
  for (const value of names) {
    const host = value.replace(/^\*\./, '')
    if (value.length > 253 || !validResourceName(host) || /^[\d.]+$/.test(host)) {
      return `DNS 名称「${value}」无效，请填写小写域名，IP 地址请单独填写`
    }
  }
  for (const ip of ips) {
    if (!isIp(ip) || (!ip.includes(':') && ip.split('.').some(p => p.length > 1 && p[0] === '0'))) return `「${ip}」需要是完整的 IPv4 或 IPv6 地址`
  }
  return ''
}

function validDays(days: number): boolean {
  return Number.isInteger(days) && days >= 2 && days <= 3650
}

export function policyError(policy: CertificatePolicy): string {
  if (!policy.enabled) return ''
  if (!policy.issuerName) return '请选择已就绪的签发者'
  if (!validDays(policy.maxDurationDays)) return '最长有效期需为 2 到 3650 天的整数'
  return namesError(policy.dnsPatterns, policy.ipAddresses)
}

/** *.example.com 授权一个子域层级，签发通配符本身另需明确许可。 */
export function matchesPattern(name: string, pattern: string, allowWildcard: boolean): boolean {
  if (name.startsWith('*.')) return allowWildcard && name === pattern
  if (!pattern.startsWith('*.')) return name === pattern
  const dot = name.indexOf('.')
  return dot > 0 && name.slice(dot) === pattern.slice(1)
}

// undefined 为平台申请，null 为租户尚未获授权。
export function issueError(body: CertificateIssue, policy?: CertificatePolicy | null): string {
  if (!validResourceName(body.name) || !validResourceName(body.secretName)) {
    return '证书和 Secret 名称需为小写 DNS 子域名，每段最多 63 个字符，总长不超过 253'
  }
  if (!body.issuerName) return '请选择已就绪的签发者'
  if (!validDays(body.durationDays)) return '有效期需为 2 到 3650 天的整数'
  if (!Number.isInteger(body.renewBeforeDays) || body.renewBeforeDays < 1 || body.renewBeforeDays >= body.durationDays) {
    return '提前续期天数需为正整数，且小于有效期'
  }
  const problem = namesError(body.dnsNames, body.ipAddresses)
  if (problem || policy === undefined) return problem
  if (!policy?.enabled || policy.clusterId !== body.clusterId || policy.namespace !== body.namespace
    || policy.issuerKind !== body.issuerKind || policy.issuerName !== body.issuerName) {
    return '该命名空间未授权此签发者'
  }
  if (body.durationDays > policy.maxDurationDays) return `已授权的最长有效期为 ${policy.maxDurationDays} 天`
  for (const dns of body.dnsNames) {
    if (!policy.dnsPatterns.some(p => matchesPattern(dns, p, policy.allowWildcard))) return `「${dns}」不在 DNS 授权范围内`
  }
  for (const ip of body.ipAddresses) {
    const allowed = policy.ipAddresses.some(value => value.includes(':') === ip.includes(':') && ipToBigInt(value) === ipToBigInt(ip))
    if (!allowed) return `「${ip}」不在 IP 授权范围内`
  }
  return ''
}

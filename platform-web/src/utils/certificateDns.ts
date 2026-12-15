import type { CertificateIssue, CertificatePolicy } from '../api/certificates'
import type { K8sService } from '../types'
import { appIdOf } from '../components/app-release/appOwner.ts'
import { matchesPattern, splitNames, validResourceName } from './certificates.ts'

export type CertificateNames = Pick<CertificateIssue, 'name' | 'secretName'>
export type DnsSource = 'app' | 'workload' | 'service'
export type DnsWorkload = { namespace: string; podTemplate?: { labels?: Record<string, string> | null } | null }

export function namespaceServices(services: K8sService[], namespace: string): K8sService[] {
  return services.filter(s => s.namespace === namespace && s.type !== 'ExternalName' && !!s.name)
    .sort((a, b) => a.name.localeCompare(b.name))
}

// 只取已发布对象的真实名称，包括灰度 Service。未发布服务没有可确认的集群域名。
export function servicesForApplication(services: K8sService[], namespace: string, appId: string): K8sService[] {
  if (!appId) return []
  return namespaceServices(services, namespace).filter(s => appIdOf(s.labels) === appId)
}

export function servicesForWorkload(services: K8sService[], namespace: string, workload: DnsWorkload): K8sService[] {
  const labels = workload.podTemplate?.labels
  if (workload.namespace !== namespace || !labels) return []
  // 必须按 Pod 标签匹配，不能按控制器名称、控制器标签或仅含 NodePort/LB 的 exposedServices 猜测。
  return namespaceServices(services, namespace).filter(s => {
    const selector = Object.entries(s.selector ?? {})
    return selector.length > 0 && selector.every(([key, value]) => Object.hasOwn(labels, key) && labels[key] === value)
  })
}

// 一张证书可包含多个 Service，后续选择只补空字段。长名称用独立的 DNS 段，避免截断后重名。
export function serviceCertificateNames(service: string, current: CertificateNames): CertificateNames {
  const name = current.name || service + (service.length <= 59 ? '-tls' : '.tls')
  return { name, secretName: current.secretName || name }
}

export function normalizeClusterDomain(raw: string): string {
  const domain = raw.trim().toLowerCase().replace(/\.$/, '')
  return validResourceName(domain) && !/^[\d.]+$/.test(domain) ? domain : ''
}

export function serviceDnsOptions(serviceName: string, namespace: string, clusterDomain: string,
                                  policy?: CertificatePolicy | null) {
  if (!validResourceName(serviceName) || !validResourceName(namespace)) return []
  const domain = normalizeClusterDomain(clusterDomain)
  const base = serviceName + '.' + namespace
  const svc = base + '.svc'
  const names = [svc, ...(domain ? [svc + '.' + domain] : []), base, serviceName]
  return names.filter(n => validResourceName(n) && !/^[\d.]+$/.test(n)).map(name => ({
    name,
    allowed: policy === undefined || (!!policy?.enabled && policy.namespace === namespace
      && policy.dnsPatterns.some(pattern => matchesPattern(name, pattern, policy.allowWildcard))),
  }))
}

export function appendDnsNames(input: string, additions: string[]): string {
  return splitNames([input, ...additions].join('\n')).join('\n')
}

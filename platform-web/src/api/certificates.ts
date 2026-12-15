import http from './http'

export interface CertificateQuery {
  clusterId: string
  namespace: string
}

export type IssuerKind = 'Issuer' | 'ClusterIssuer'
export interface CertificateIssuer {
  kind: IssuerKind
  name: string
  type: string
  ready: boolean
  message: string
}

export interface IssuerSetup extends CertificateQuery {
  kind: IssuerKind
  name: string
  type: 'CA' | 'SelfSigned' | 'Bootstrap'
  secretName: string
  caBinding?: string | null
}

export interface CertificatePolicy extends CertificateQuery {
  enabled: boolean
  issuerKind: IssuerKind
  issuerName: string
  dnsPatterns: string[]
  ipAddresses: string[]
  allowWildcard: boolean
  maxDurationDays: number
}

export interface CertificateIssue extends CertificateQuery {
  name: string
  secretName: string
  issuerKind: IssuerKind
  issuerName: string
  dnsNames: string[]
  ipAddresses: string[]
  durationDays: number
  renewBeforeDays: number
  rotateKey: boolean
  resourceVersion?: string
}

export interface CertificateStatus extends Omit<CertificateIssue, keyof CertificateQuery> {
  resourceVersion: string
  ready: boolean
  message: string
  notAfter?: string
  renewalTime?: string
  hasCa: boolean
  editable: boolean
}

export interface CertificateView {
  issuers: CertificateIssuer[]
  certificates: CertificateStatus[]
  policy: CertificatePolicy | null
  clusterResourceNamespace: string | null
  clusterCa?: { tenantName: string | null; binding: string | null; blockedReason: string | null } | null
  localCaBlockedReason?: string | null
}

export type MountableCertificate = Pick<CertificateStatus,
  'name' | 'secretName' | 'issuerKind' | 'issuerName' | 'dnsNames' | 'ipAddresses' | 'ready' | 'message' | 'notAfter' | 'renewalTime' | 'hasCa'>

export function listMountableCertificates(body: CertificateQuery & { tenantId: string }) {
  return http.post<never, MountableCertificate[]>('/certificates/mount-options', body)
}

export interface CertificateUsage {
  secretName: string
  kind: string
  name: string
  application?: string | null
  service?: string | null
  container: string
  mountPath: string
  subPath: boolean
}

interface CertificateAction extends CertificateQuery {
  name: string
  resourceVersion: string
}

function certificates(path: string) {
  return {
    list: (body: CertificateQuery) => http.post<never, CertificateView>(path, body),
    usages: (body: CertificateQuery & { name: string }) => http.post<never, CertificateUsage[]>(path + '/usages', body),
    issue: (body: CertificateIssue) => http.post<never, CertificateStatus>(path + '/issue', body),
    update: (body: CertificateIssue) => http.post<never, CertificateStatus>(path + '/update', body),
    renew: (body: CertificateAction) => http.post<never, CertificateStatus>(path + '/renew', body),
    delete: (body: CertificateAction) => http.post<never, void>(path + '/delete', body),
  }
}

export const tenantCertificateApi = certificates('/certificates')
export const clusterCertificateApi = {
  ...certificates('/cluster/certificates'),
  createIssuer: (body: IssuerSetup) => http.post<never, CertificateIssuer>('/cluster/certificates/issuer', body),
  setPolicy: (body: CertificatePolicy) => http.post<never, void>('/cluster/certificates/policy', body),
}

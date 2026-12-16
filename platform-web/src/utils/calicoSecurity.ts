import type {
  CalicoMatch, CalicoPolicyRule, CalicoSecurityKind, CalicoSecurityResource, CalicoSecuritySpec,
} from '@/types'
import { cidrToRange, isIp } from './ipUtil.ts'

export const calicoPages = {
  globalNetworkPolicy: { path: '/ops/globalnetworkpolicies', name: '全局网络策略', kind: 'GlobalNetworkPolicy' },
  hostEndpoint: { path: '/ops/hostendpoints', name: '主机端点', kind: 'HostEndpoint' },
}
export const endpointWarning = '手动创建的主机端点若没有匹配的放行策略或配置文件，Calico 默认拒绝大部分进出该主机的流量，可能导致节点失联。'
export const policyWarning = '策略会立即影响所选端点。提交前请核对选择器、规则顺序和端口范围。'
export const transportProtocols = ['TCP', 'UDP', 'SCTP']
export const protocols = [...transportProtocols, 'ICMP', 'ICMPv6', 'UDPLite']

export function readOnlyReason(row: CalicoSecurityResource): string {
  if (row.readOnlyReason) return row.readOnlyReason
  if (row.labels?.['projectcalico.org/created-by'] === 'calico-kube-controllers') return 'Calico 自动创建的主机端点'
  if (row.labels?.['platform.coding/managed-by'] === 'gpu-admission'
      || /^(default\.)?platform-gpu-admission-/.test(row.name)) return 'GPU 准入自动维护'
  if (row.managed) return '控制器管理的资源'
  if (!row.resourceVersion) return '缺少资源版本，请刷新后重试'
  return ''
}

export function policyMode(spec: CalicoSecuritySpec) {
  return spec.preDNAT ? 'preDNAT' : spec.doNotTrack ? 'doNotTrack' : '普通'
}
export function ruleDirections(spec: CalicoSecuritySpec): ('Ingress' | 'Egress')[] {
  if (spec.types?.length) return [...spec.types]
  if (spec.egress) return spec.ingress ? ['Ingress', 'Egress'] : ['Egress']
  return ['Ingress']
}

export function matchSummary(match?: CalicoMatch) {
  if (!match) return '不限'
  const { nets, ports, selector, ...extra } = match
  return [selector, nets?.join(', '), ports?.length && '端口 ' + ports.join(', '),
    Object.keys(extra).length && JSON.stringify(extra)].filter(Boolean).join(' · ') || '不限'
}

function matchDraft(match: CalicoMatch = {}) {
  const { nets, selector, ports, ...extra } = match
  return { nets: nets?.join(', ') ?? '', selector: selector ?? '', ports: ports?.join(', ') ?? '', extra }
}

export function ruleDraft(rule: CalicoPolicyRule = { action: '', protocol: 'TCP' }) {
  const { action, protocol, source, destination, ...extra } = rule
  return { action, protocol: protocol ?? '', source: matchDraft(source), destination: matchDraft(destination), extra }
}
export type RuleDraft = ReturnType<typeof ruleDraft>

function tokens(value: string) {
  return value.split(/[,\s，]+/).filter(Boolean)
}

function portValue(value: string, context: string): string | number {
  if (/^\d+(?::\d+)?$/.test(value)) {
    const [first = 0, last = first] = value.split(':').map(Number)
    if (first >= 1 && first <= last && last <= 65535) return value.includes(':') ? value : first
  } else if (/^(?=.*[a-z])[a-z0-9]+(-[a-z0-9]+)*$/.test(value) && value.length <= 15) return value
  throw new Error(context + '端口无效，请使用 1–65535、端口范围（如 8000:8080）或命名端口')
}

function toMatch(match: RuleDraft['source'], context: string): CalicoMatch | undefined {
  const out: CalicoMatch = { ...match.extra }
  if (match.selector.trim()) out.selector = match.selector.trim()
  const nets = tokens(match.nets)
  if (match.nets.trim() && !nets.length) throw new Error(context + '网络请填写合法 CIDR')
  if (nets.some(n => !n.includes('/') || !cidrToRange(n))) throw new Error(context + '网络请填写合法 CIDR')
  if (nets.some(n => n.includes(':')) && nets.some(n => !n.includes(':'))) {
    throw new Error(context + '网络的 IPv4 和 IPv6 请分开写在不同规则中')
  }
  if (nets.length) out.nets = nets
  const ports = tokens(match.ports)
  if (match.ports.trim() && !ports.length) throw new Error(context + '端口无效')
  if (ports.length) out.ports = ports.map(p => portValue(p, context))
  return Object.keys(out).length ? out : undefined
}

/** 表单只更新可见字段，原有高级匹配条件原样保留，防止编辑规则时意外扩大匹配范围。 */
function toRule(rule: RuleDraft, context: string): CalicoPolicyRule {
  if (!rule.action) throw new Error(context + '请选择动作')
  const out: CalicoPolicyRule = { ...rule.extra, action: rule.action }
  if (rule.protocol !== '') out.protocol = rule.protocol
  const source = toMatch(rule.source, context + '来源')
  const destination = toMatch(rule.destination, context + '目标')
  if ((source?.ports || destination?.ports) && ![...transportProtocols, 6, 17, 132].includes(rule.protocol)) {
    throw new Error(context + '指定端口时需选择 TCP、UDP 或 SCTP')
  }
  if (source) out.source = source
  if (destination) out.destination = destination
  return out
}

export function securityDraft(item?: CalicoSecurityResource) {
  const spec = item?.spec ?? {}
  return {
    name: item?.name ?? '', labels: { ...item?.labels }, annotations: { ...item?.annotations },
    tier: spec.tier || 'default', selector: spec.selector || (item ? 'all()' : ''), order: spec.order,
    namespaceSelector: spec.namespaceSelector ?? '', serviceAccountSelector: spec.serviceAccountSelector ?? '',
    types: ruleDirections(spec), mode: policyMode(spec), forward: !!spec.applyOnForward,
    ingress: spec.ingress?.map(ruleDraft) ?? [], egress: spec.egress?.map(ruleDraft) ?? [],
    node: spec.node ?? '', iface: spec.interfaceName ?? '', ips: spec.expectedIPs?.join(', ') ?? '',
    profiles: spec.profiles?.join(', ') ?? '', ports: (spec.ports ?? []).map(p => ({ ...p })),
  }
}
export type SecurityDraft = ReturnType<typeof securityDraft>

function endpointSpec(draft: SecurityDraft, current: CalicoSecuritySpec): CalicoSecuritySpec {
  const { node, iface, ips, profiles, ports } = draft
  const spec = { ...current, node: node.trim() }
  const addresses = tokens(ips)
  if (!spec.node) throw new Error('请选择或填写节点')
  if (!iface.trim() && !addresses.length) throw new Error('请指定接口名称或预期 IP')
  if (addresses.some(ip => !isIp(ip))) throw new Error('预期 IP 仅接受 IPv4 或 IPv6 地址')
  if (iface.trim()) spec.interfaceName = iface.trim()
  else delete spec.interfaceName
  spec.expectedIPs = addresses
  spec.profiles = tokens(profiles)
  const names = new Set<string>()
  spec.ports = ports.map(p => {
    const name = p.name.trim()
    if (!name || names.has(name)) throw new Error('命名端口名称不能为空或重复')
    if (!Number.isInteger(p.port) || p.port < 1 || p.port > 65535) throw new Error('命名端口须为 1–65535 的整数')
    names.add(name)
    return { ...p, name }
  })
  return spec
}

function policySpec(draft: SecurityDraft, current: CalicoSecuritySpec): CalicoSecuritySpec {
  const { tier, mode, order, selector, types, ingress, egress } = draft
  if (!tier.trim()) throw new Error('请填写所属层级')
  if (!selector.trim()) throw new Error('请填写选择器，如需选择全部端点请显式填写 all()')
  if (!types.length) throw new Error('请至少选择一个流量方向')
  if (mode === 'preDNAT' && types.includes('Egress')) throw new Error('preDNAT 仅支持入站规则')
  if ((!types.includes('Egress') && egress.length) || (!types.includes('Ingress') && ingress.length)) {
    throw new Error('请先移除对应方向的规则，或重新勾选该方向')
  }
  const spec: CalicoSecuritySpec = {
    ...current, tier: tier.trim(), selector: selector.trim(), types: [...types],
    preDNAT: mode === 'preDNAT', doNotTrack: mode === 'doNotTrack', applyOnForward: mode !== '普通' || draft.forward,
  }
  if (draft.namespaceSelector.trim()) spec.namespaceSelector = draft.namespaceSelector.trim()
  else delete spec.namespaceSelector
  if (draft.serviceAccountSelector.trim()) spec.serviceAccountSelector = draft.serviceAccountSelector.trim()
  else delete spec.serviceAccountSelector
  if (order != null && Number.isFinite(order)) spec.order = order
  else delete spec.order
  if (ingress.length) spec.ingress = ingress.map((r, i) => toRule(r, '入站规则 ' + (i + 1) + ' '))
  else delete spec.ingress
  if (egress.length) spec.egress = egress.map((r, i) => toRule(r, '出站规则 ' + (i + 1) + ' '))
  else delete spec.egress
  return spec
}

export function securityRequest(kind: CalicoSecurityKind, clusterId: string, draft: SecurityDraft,
                                current?: CalicoSecurityResource): CalicoSecurityResource {
  if (!clusterId || (current && current.clusterId !== clusterId)) throw new Error('集群已变化，请重新打开表单')
  if (current && readOnlyReason(current)) throw new Error(readOnlyReason(current))
  const name = current?.name ?? draft.name.trim()
  if (!name || name.length > 253 || !/^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$/.test(name)) {
    throw new Error('名称需以小写字母或数字开头和结尾，可用连字符和英文句点')
  }
  if (/(^|\.)platform-gpu-admission-/.test(name)
      || 'platform.coding/managed-by' in draft.labels || 'projectcalico.org/created-by' in draft.labels) {
    throw new Error('请勿使用控制器保留名称或标签')
  }
  if (kind === 'globalNetworkPolicy' && !current && draft.tier.trim() === 'default' && name.startsWith('default.')) {
    throw new Error('默认层级无需手动添加 default. 前缀')
  }
  if (current && kind === 'globalNetworkPolicy' && (current.spec.tier || 'default') !== draft.tier.trim()) {
    throw new Error('不能修改现有策略所属层级')
  }
  const spec = kind === 'globalNetworkPolicy'
    ? policySpec(draft, current?.spec ?? {}) : endpointSpec(draft, current?.spec ?? {})
  return { name, clusterId, labels: { ...draft.labels }, annotations: { ...draft.annotations }, spec,
    resourceVersion: current?.resourceVersion }
}

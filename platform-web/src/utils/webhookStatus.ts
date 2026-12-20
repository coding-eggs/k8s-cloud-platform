import type { AdmissionWebhook } from '@/types'

export const webhookTypeLabels = {
  Validating: '校验型 Webhook',
  Mutating: '变更型 Webhook',
} as const satisfies Record<AdmissionWebhook['type'], string>

export const webhookStatuses = {
  MISSING_SERVICE: ['Service 缺失', '检查组件是否已卸载，或 Webhook 引用的命名空间、Service 名称是否正确。'],
  MISSING_PORT: ['端口不匹配', 'Service 未开放回调所需的 TCP 端口，请核对 Service 的 port。'],
  NO_ENDPOINT: ['无就绪端点', '对应端口没有就绪的 EndpointSlice 后端，请检查 Service 选择器和 Pod 就绪状态。'],
  UNKNOWN: ['查询受阻', '未能读取 Service 或 EndpointSlice，请检查集群连接和读取权限。'],
  URL: ['URL 未探测', '只展示回调地址的协议、主机和端口。请结合组件自身的回调测试确认可用性。'],
  EXTERNAL_NAME: ['外部域名', 'ExternalName 由外部 DNS 解析，无法通过 EndpointSlice 判断。'],
  READY_ENDPOINT: ['有就绪端点', '发现对应端口的就绪端点。TLS 和实际回调结果仍需结合组件日志确认。'],
} as const
export function webhookCategory(row: Pick<AdmissionWebhook, 'status'>) {
  if (row.status === 'READY_ENDPOINT') return 'ready'
  if (['URL', 'EXTERNAL_NAME', 'UNKNOWN'].includes(row.status)) return 'unknown'
  return 'issue'
}

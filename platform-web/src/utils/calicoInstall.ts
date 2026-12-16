import type { K8sCalicoInstall, K8sComponentStatus } from '@/types'

type CalicoStatus = Pick<K8sComponentStatus, 'calicoNetwork' | 'calicoHostEndpoint' | 'defaultPodCidr' | 'defaultEncapsulation'>

export const DISABLE_HOST_ENDPOINT_WARNING = '关闭后，Calico 可能移除自动创建的 HostEndpoint，依赖这些端点的主机策略可能失效。'

export function calicoForm(row: CalicoStatus, action: 'INSTALL' | 'EDIT' | 'UPGRADE') {
  if (!row.calicoNetwork) return
  const network = action === 'EDIT' ? undefined : {
    podCidr: row.defaultPodCidr ?? '',
    encapsulation: row.defaultEncapsulation || 'IPIP',
  }
  const current = row.calicoHostEndpoint
  const installing = action === 'INSTALL'
  const enabled = installing && !current ? true : current?.enabled ?? null
  const resourceVersion = current?.resourceVersion?.trim()
  let readOnlyReason = ''
  if (installing && current) {
    readOnlyReason = current.reason || '集群已有控制器配置，安装时会保留当前设置。'
  } else if (!installing) {
    if (enabled === null || !resourceVersion) {
      readOnlyReason = current?.reason || '无法确认当前配置，请重新探测集群后再修改。'
    } else if (!current?.editable) {
      readOnlyReason = current?.reason || '当前 HostEndpoint 配置只读。'
    }
  }
  return { installing, network, initialNetwork: { ...network }, enabled, initialEnabled: enabled, resourceVersion, readOnlyReason }
}

export function calicoRequest(form: ReturnType<typeof calicoForm>): K8sCalicoInstall | undefined {
  if (!form) return
  const { installing, network, initialNetwork, enabled, initialEnabled, readOnlyReason, resourceVersion } = form
  const request: K8sCalicoInstall = {}
  if (network && (installing || network.podCidr !== initialNetwork.podCidr
      || network.encapsulation !== initialNetwork.encapsulation)) {
    Object.assign(request, network)
  }
  // 只切换 HostEndpoint 时不能把表单预填的 CIDR / 封装方式带回集群。
  if (!readOnlyReason && enabled !== null && (installing || enabled !== initialEnabled)) {
    request.hostEndpointAutoCreate = enabled
    if (resourceVersion) request.hostEndpointResourceVersion = resourceVersion
  }
  return Object.keys(request).length ? request : undefined
}

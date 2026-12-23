import { computed, type Ref } from 'vue'
import type { K8sClusterCapability } from '@/types'
import type { createClusterComponentState } from './clusterComponentState'

type ComponentState = Pick<ReturnType<typeof createClusterComponentState>, 'warning' | 'unavailableReason'>

/** 仅 reason 决定操作是否可用。notice 用于页面展示，优先给出阻断原因。 */
export function useCalicoCapability(cap: Ref<K8sClusterCapability>, loading: Ref<boolean>, comp: ComponentState) {
  // API 可能在卸载后残留。资源写入和 IPAM 都要求对应组件就绪。
  const calicoV3 = computed(() => cap.value['projectcalico.org']?.includes('v3'))
  const calicoV1 = computed(() => cap.value['crd.projectcalico.org']?.includes('v1'))
  function apiIssue(missing: string): string {
    if (loading.value) return '正在检查集群 API 能力…'
    if (!Object.keys(cap.value).length) return '暂时无法获取集群 API 能力，请重新探测'
    return missing ? '未探测到 ' + missing + '，请检查 Calico 安装状态并刷新集群能力' : ''
  }
  const calicoReason = computed(() => comp.unavailableReason('network')
    || apiIssue(calicoV3.value ? '' : 'projectcalico.org/v3'))
  // 旗标已包含 IPAMBlock 的 API 要求。另核对当前能力快照，覆盖旧版响应和组件缓存未刷新的时间窗口。
  const ipamReason = computed(() => comp.unavailableReason('ipam')
    || apiIssue(!calicoV3.value ? 'projectcalico.org/v3' : !calicoV1.value ? 'crd.projectcalico.org/v1' : ''))
  const policyReason = computed(() => comp.unavailableReason('network')
    || apiIssue(calicoV3.value || calicoV1.value ? '' : 'projectcalico.org/v3 或 crd.projectcalico.org/v1'))
  const hasCalico = computed(() => !calicoReason.value)
  const hasCalicoCrd = computed(() => !ipamReason.value)

  // 地址池和保留 IP 页面共用一处网络与 IPAM 提示，同一条降级原因只展示一次。
  const networkWarning = computed(() => comp.warning('network'))
  const calicoNotice = computed(() => calicoReason.value || networkWarning.value)
  const policyNotice = computed(() => policyReason.value || networkWarning.value)
  const ipamNotice = computed(() => {
    if (calicoReason.value) return calicoReason.value
    if (ipamReason.value) return 'IPAM 查询不可用，' + ipamReason.value
    const warnings = [networkWarning.value, comp.warning('ipam')].filter(Boolean)
    return [...new Set(warnings)].join(' ')
  })

  return { hasCalico, hasCalicoCrd, calicoReason, ipamReason, policyReason, calicoNotice, policyNotice, ipamNotice }
}

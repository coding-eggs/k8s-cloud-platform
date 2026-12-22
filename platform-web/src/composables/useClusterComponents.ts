import type { Ref } from 'vue'
import { clusterApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { createClusterComponentState } from './clusterComponentState'

/**
 * 从集群组件状态读取当前身份可用的功能和限制原因。
 *
 * <h2>两个投影，两个用途</h2>
 * <ul>
 *   <li>{@code flags}（{@code /cluster/component-flags}）—— 功能 code → 能不能用 + 原因。
 *       租户可读（{@code tenant:cluster:capability:view}），<b>不含版本与命名空间</b>。
 *       本 composable 挂载即加载它。</li>
 *   <li>{@code statuses}（{@code /cluster/components}）—— 全量（状态 / 版本 / 健康 / 命名空间）。
 *       仅平台管理员。**按需加载**（{@link loadStatuses}）：只有集群详情页的组件 tab 与概览摘要需要，
 *       别的门控页不该为它多打一次集群。</li>
 * </ul>
 *
 * <h2>权限位短路</h2>
 * 两个码都没有时不发注定被拒的请求，旗标保持空，禁止新开启依赖组件的功能
 * （同 {@code useClusterCapability}）。`/cluster/components` 还要额外要求 {@code platform:cluster:manage}。
 *
 * <p>返回普通对象（非 reactive）：嵌套 ref 不会被模板自动解包，消费方须显式写 {@code .value}
 * —— 漏掉会令门禁静默恒真/恒假（同 {@code useClusterCapability} 的坑）。
 */
export function useClusterComponents(clusterId: Ref<string | null | undefined>) {
  const perm = usePermission()
  return createClusterComponentState(
    clusterId, clusterApi,
    () => perm.hasAny([apiCodes.clusterManage, apiCodes.clusterCapabilityView]),
    () => perm.has(apiCodes.clusterManage),
  )
}

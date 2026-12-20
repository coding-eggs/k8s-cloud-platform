import { computed } from 'vue'
import type { RouteLocationNormalizedLoaded } from 'vue-router'

/** 未指定落点时整页重载，保留当前页面与筛选。 */
export function tenantSwitchPath(from: string, to: string, routeName: RouteLocationNormalizedLoaded['name']) {
  if (!from || !to) return '/overview'
  if (routeName === 'application-detail' || routeName === 'application-service') return '/applications'
  return undefined
}

/**
 * 从切换凭据到整页跳转有一段间隔。让旧页面的轮询和在途响应立即失去原应用 ID。
 * 比较登录租户，平台代管时资源上下文的租户可随应用切换。
 */
export function useTenantApplicationId(
  route: Pick<RouteLocationNormalizedLoaded, 'params'>,
  tenantId: () => string | undefined,
) {
  const original = tenantId()
  return computed(() => tenantId() === original ? String(route.params.id ?? '') : '')
}

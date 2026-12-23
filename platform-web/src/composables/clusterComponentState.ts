import { computed, ref, watch, type Ref } from 'vue'
import type { clusterApi } from '@/api'
import type { K8sComponentFlag, K8sComponentStatus } from '@/types'

/** 组件状态按集群及权限隔离。测试可分别控制探测响应的时序。 */
export function createClusterComponentState(
  clusterId: Ref<string | null | undefined>,
  api: Pick<typeof clusterApi, 'componentFlags' | 'components' | 'refreshComponents'>,
  canRead: () => boolean,
  canManage: () => boolean,
) {
  const flags = ref<Record<string, K8sComponentFlag>>({})
  const statuses = ref<K8sComponentStatus[]>([])
  const loading = ref(false)
  const statusesLoading = ref(false)
  /**
   * 这个 composable 实例是否被要求过全量状态。
   * 「重新探测」据此决定要不要回读 statuses：需要它的视图（集群详情）首屏失败后必须能自愈，
   * 而不需要它的页面（HPA / 网格门控）不该因为刷新多打一次全量探测。
   */
  let statusesRequested = false

  /** 旗标是否已拿到（false = 未探测 —— 与"全部不可用"是两件事） */
  const probed = computed(() => Object.keys(flags.value).length > 0)
  // 仅比较集群 ID 无法防止 A → B → A 时第一次请求覆盖最后一次的结果。
  let flagRequest = 0
  let statusRequest = 0
  let refreshRequest = 0

  async function load(): Promise<void> {
    const request = ++flagRequest
    const id = clusterId.value
    flags.value = {}
    loading.value = !!id && canRead()
    if (!id || !loading.value) return
    try {
      const next = await api.componentFlags(id)
      if (request !== flagRequest) return
      flags.value = next ?? {}
    } catch {
      // 保持未探测，unavailableReason 提供重试提示。
    } finally {
      if (request === flagRequest) loading.value = false
    }
  }

  /** 全量状态（组件 tab / 概览摘要用）。不做自动加载 —— 见类注释。 */
  async function loadStatuses(): Promise<void> {
    const request = ++statusRequest
    statusesRequested = true
    const id = clusterId.value
    if (!id || !canManage()) { statuses.value = []; return }
    statusesLoading.value = true
    try {
      const next = await api.components(id)
      if (request !== statusRequest) return
      statuses.value = next ?? []
    } catch {
      if (request !== statusRequest) return
      statuses.value = [] // 拦截器已提示；面板据此显示「探测不到」
    } finally {
      if (request === statusRequest) statusesLoading.value = false
    }
  }

  /** 重新探测：后端探完覆写缓存，然后回读两个投影 */
  const refreshing = ref(false)
  async function refresh(discover?: () => Promise<unknown>): Promise<string[] | undefined> {
    const id = clusterId.value
    if (!id || !canManage() || refreshing.value) return
    const request = ++refreshRequest
    ++flagRequest
    ++statusRequest
    statusesLoading.value = false
    flags.value = {}
    loading.value = false
    refreshing.value = true
    try {
      // 先让旧旗标失效，再刷新 API 快照。任一步失败都不能重新开放旧功能。
      if (discover) await discover()
      if (request !== refreshRequest) return
      const saved = await api.refreshComponents(id)
      if (request !== refreshRequest) return
      await Promise.all([load(), statusesRequested ? loadStatuses() : Promise.resolve()])
      if (request === refreshRequest) return saved ?? []
    } catch (e) {
      if (request === refreshRequest) statuses.value = []
      throw e
    } finally {
      if (request === refreshRequest) refreshing.value = false
    }
  }

  function available(code: string): boolean {
    return !loading.value && !refreshing.value && flags.value[code]?.available === true
  }
  function reasonOf(code: string): string { return flags.value[code]?.reason ?? '' }
  /** 降级提示仅供展示，不能用作禁用或中断提交的条件。 */
  function warning(code: string): string {
    return available(code) ? flags.value[code]?.warning?.trim() || '' : ''
  }
  function notice(code: string): string { return unavailableReason(code) || warning(code) }
  function missingOf(code: string): string[] { return flags.value[code]?.missing ?? [] }
  /**
   * 功能不可用时给用户看的原因（可用时为空串）。2026-11-07 口径：**未探测 = 不可用**，
   * 依赖组件的功能只有旗标明确 available 才允许开启（后端 ComponentFeatureGuard 同一判据），
   * 所以「没权限读 / 还在读 / 读失败」也要各给一句原因，而不是静默放行。
   */
  function unavailableReason(code: string): string {
    if (available(code)) return ''
    if (!clusterId.value) return '未选择集群'
    if (!canRead()) return '当前身份无权读取集群组件状态，请联系管理员'
    if (loading.value || refreshing.value) return '正在检查集群组件状态…'
    return reasonOf(code) || '暂时无法获取集群组件状态，请重新探测'
  }
  function statusOf(code: string): K8sComponentStatus | undefined {
    return statuses.value.find((s) => s.code === code)
  }

  watch([clusterId, canRead, canManage], () => {
    ++statusRequest
    ++refreshRequest
    refreshing.value = false
    statusesLoading.value = false
    statuses.value = [] // 换集群 → 全量投影作废（等下一次 loadStatuses）
    void load()
  }, { immediate: true, flush: 'sync' })

  return {
    flags, statuses, loading, statusesLoading, probed,
    available, reasonOf, missingOf, statusOf, unavailableReason, warning, notice,
    /** 是否有权读旗标（ANY-of） */
    canRead: computed(canRead),
    /** 全量投影与「重新探测」需要 platform:cluster:manage */
    canManage: computed(canManage),
    load, loadStatuses, refresh, refreshing,
  }
}

import { ref, watch, type Ref } from 'vue'
import { pipelineApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type { PipelineCacheStatus } from '@/types'
import { pipelineGate } from './pipelineGate'

/**
 * 「这个集群能不能跑 CI」—— Tekton 与可动态供应的 StorageClass 缺一不可（spec §9）。
 *
 * <p>入参 clusterId ref；切换集群自动重读。**三态**：
 * <ul>
 *   <li>{@code true} / {@code false} —— 探测到了，页面据此提示并把动作按下去；</li>
 *   <li>{@code null} = 尚不能确认。只有明确可用才允许执行，编辑、查询和取消不受影响。</li>
 * </ul>
 *
 * <p>⚠️ <b>为什么不复用 /cluster/capability/get</b>：那份快照里**没有 Tekton**，
 * 而且它读的是 DB 里的 capability 列（纯 discovery）。本文要问的第二件事 ——
 * 「有没有可动态供应的 StorageClass」—— 是个**活探测**（每次真问集群），
 * 所以它有自己的端点与自己的码。
 *
 * <p><b>权限位短路</b>：`/pipeline/capability` 的码是 `tenant:pipeline:read`，
 * 没有就不发请求（省一次注定被拒的往返，也不会一进页面就弹 403）。
 *
 * <p>返回的是一组普通 ref —— 在 `<script setup>` 顶层解构后，模板里可直接写
 * `v-if="available !== true"`（顶层绑定会被解包）。
 */
export function usePipelineCapability(
  clusterId: Ref<string | null | undefined>,
  /** 给了才回**构建缓存**那一段（它是命名空间级的资源状态；不给就只答「能不能跑 CI」） */
  namespace?: Ref<string | null | undefined>,
  tenantId?: Ref<string | null | undefined>,
) {
  const perm = usePermission()
  const available = ref<boolean | null>(null)
  const reason = ref<string | null>(null)
  const warning = ref('')
  const cache = ref<PipelineCacheStatus | null>(null)
  const loading = ref(false)
  let generation = 0

  async function load(): Promise<void> {
    const current = ++generation
    const id = clusterId.value
    available.value = null
    warning.value = ''
    cache.value = null
    if (!id || !perm.has(apiCodes.pipelineRead)) {
      loading.value = false
      reason.value = !id ? '请先选择集群和命名空间' : '当前身份无权读取流水线运行条件'
      return
    }
    loading.value = true
    reason.value = '正在检查 Tekton 和工作区存储…'
    try {
      const c = await pipelineApi.capability(id, tenantId?.value ?? undefined, namespace?.value ?? undefined)
      if (current !== generation) return
      available.value = c?.available ?? null
      const gate = pipelineGate(c)
      reason.value = gate.issue || null
      warning.value = gate.warning
      cache.value = c?.cache ?? null
    } catch {
      if (current === generation) reason.value = '无法获取流水线运行条件，请重新探测'
    } finally {
      if (current === generation) loading.value = false
    }
  }

  /**
   * 清掉这个命名空间的构建缓存（删那块长期卷）。
   *
   * <p>确认框与提示留在调用方：这里只做「清完重新探测」——
   * 状态就在同一个 composable 里，清完不重读等于页面自己骗自己。
   */
  async function clearCache(): Promise<void> {
    const id = clusterId.value
    const ns = namespace?.value
    if (!id || !ns) return
    await pipelineApi.clearCache(id, ns, tenantId?.value ?? undefined)
    await load()
  }

  const nsRef = namespace ?? ref<string | null>(null)
  const tenantRef = tenantId ?? ref<string | null>(null)
  watch([clusterId, nsRef, tenantRef, () => perm.has(apiCodes.pipelineRead)], () => { void load() }, { immediate: true, flush: 'sync' })

  return { available, reason, warning, cache, loading, load, clearCache }
}

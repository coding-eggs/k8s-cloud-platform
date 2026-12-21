import { reactive } from 'vue'
import type { pipelineApi } from '@/api'
import type { PipelineRetryWorkspaces } from '@/types'

type WorkspaceApi = Pick<typeof pipelineApi, 'retryWorkspaces' | 'clearRetryWorkspaces'>

/** 每个命名空间独立持有查询结果，同一命名空间的多条流水线共用一份。 */
export function createRetryWorkspaces(api: WorkspaceApi, clusterId: string, namespace: string, tenantId?: string) {
  const state = reactive({
    data: null as PipelineRetryWorkspaces | null,
    loading: false,
    clearing: false,
  })

  async function refresh() {
    if (state.loading) return
    state.loading = true
    try {
      state.data = await api.retryWorkspaces(clusterId, namespace, tenantId)
    } catch {
      state.data = null
    } finally {
      state.loading = false
    }
  }

  async function clear() {
    if (state.clearing || state.loading || !state.data?.count) return false
    state.clearing = true
    try {
      await api.clearRetryWorkspaces(clusterId, namespace, tenantId)
      return true
    } finally {
      // 批量删除可能部分成功，即使请求报错也要重新查。
      await refresh()
      state.clearing = false
    }
  }

  return { namespace, state, refresh, clear }
}

export type RetryWorkspaces = ReturnType<typeof createRetryWorkspaces>

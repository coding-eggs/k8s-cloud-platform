import { ref, shallowRef, watch } from 'vue'
import { clusterApi, middlewareApi } from '@/api'
import type { AdmissionWebhook, ClusterCrd, MiddlewareCatalogItem } from '@/types'
import { webhookCategory } from '@/utils/webhookStatus'

// 集群详情页面内复用清单。打开关联视图才加载缺少的清单，切集群丢弃旧请求。
function inventory<T>(clusterId: () => string, fetch: (id: string) => Promise<T[]>) {
  const items = shallowRef<T[]>([])
  const loading = ref(false)
  const failed = ref(false)
  let loaded = false
  let sequence = 0
  watch(clusterId, () => {
    sequence++
    items.value = []
    loaded = loading.value = failed.value = false
  }, { flush: 'sync' })
  async function load(force = false) {
    if (!clusterId() || (!force && (loaded || loading.value))) return
    const seq = ++sequence
    loading.value = true
    failed.value = false
    try {
      const result = await fetch(clusterId())
      if (!Array.isArray(result)) throw new Error('未返回资源清单')
      if (seq === sequence) {
        items.value = result
        loaded = true
      }
    } catch {
      if (seq === sequence) {
        items.value = []
        loaded = false
        failed.value = true
      }
    } finally {
      if (seq === sequence) loading.value = false
    }
  }
  function refreshIfUsed() {
    if (loaded || loading.value || failed.value) void load(true)
  }
  return { items, loading, failed, load, refreshIfUsed }
}

export function useClusterExtensions(clusterId: () => string) {
  const hooks = inventory<AdmissionWebhook>(clusterId, async id => {
    const rows = await clusterApi.admissionWebhooks(id)
    return rows.sort((a, b) => Number(webhookCategory(b) === 'issue') - Number(webhookCategory(a) === 'issue')
      || a.configuration.localeCompare(b.configuration) || a.name.localeCompare(b.name))
  })
  const crds = inventory<ClusterCrd>(clusterId, id => clusterApi.crds(id))
  const operators = inventory<MiddlewareCatalogItem>(clusterId, async id => {
    const rows = await middlewareApi.catalog(id)
    return rows.filter(row => !row.chartBacked)
  })
  return { hooks, crds, operators }
}

export type ClusterExtensions = ReturnType<typeof useClusterExtensions>

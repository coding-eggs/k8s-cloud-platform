import { ref, watch, type Ref } from 'vue'
import { clusterApi } from '@/api'
import { ComponentInputError, pollComponentOperation } from '@/utils/componentOperation'
import type {
  K8sCalicoInstall, K8sComponentAction, K8sComponentOperation, K8sHarborInstall, K8sOtelInstall, K8sSeaweedInstall,
  K8sThanosInstall, K8sIstioHttpsInstall,
} from '@/types'

/**
 * 组件安装/升级操作（S3.6）。
 *
 * <p>「最近一次操作」按组件 code 索引；轮询用 operationId。
 *
 * <p>返回普通对象（非 reactive）：消费方显式写 `.value`（同其它 composable 的约定）。
 */
export function useComponentOperations(clusterId: Ref<string | null | undefined>) {
  const latest = ref<Record<string, K8sComponentOperation>>({})
  const loading = ref(false)
  const failed = ref(false)
  let loadId = 0

  async function load(): Promise<void> {
    const current = ++loadId
    const id = clusterId.value
    if (!id) { latest.value = {}; loading.value = false; failed.value = false; return }
    loading.value = true
    try {
      const rows = await clusterApi.componentOperations(id)
      if (clusterId.value !== id || current !== loadId) return
      failed.value = false
      latest.value = Object.fromEntries((rows ?? []).map((r) => [r.componentCode, r]))
    } catch {
      if (clusterId.value === id && current === loadId) {
        failed.value = true
        latest.value = {}
      }
    } finally {
      if (current === loadId) loading.value = false
    }
  }

  async function apply(
    componentCode: string,
    action: K8sComponentAction,
    targetVersion?: string,
    editableValues?: Record<string, unknown>,
    alertWebhookUrl?: string,
    thanosReceiveUrl?: string,
    thanosInstall?: K8sThanosInstall,
    calicoInstall?: K8sCalicoInstall,
    tektonProfile?: string,
    otel?: K8sOtelInstall,
    seaweed?: K8sSeaweedInstall,
    harbor?: K8sHarborInstall,
    imageSource?: 'PLATFORM' | 'OFFICIAL',
    istioHttps?: K8sIstioHttpsInstall,
  ): Promise<number> {
    const id = clusterId.value
    if (!id) throw new ComponentInputError('缺少集群上下文')
    const operationId = await clusterApi.componentApply({
      clusterId: id, componentCode, action, targetVersion, editableValues,
      alertWebhookUrl, thanosReceiveUrl, thanosInstall, calicoInstall, tektonProfile, otel, seaweed,
      harbor, imageSource,
      ...(componentCode === 'istio' && istioHttps ? { istioHttps } : {}),
    })
    await load()
    return operationId
  }

  async function wait(operationId: number): Promise<K8sComponentOperation | null> {
    const op = await pollComponentOperation(async () => {
      const current = await clusterApi.componentOperation({ operationId })
      if (current && current.clusterId === clusterId.value && latest.value[current.componentCode]?.id === current.id) {
        latest.value = { ...latest.value, [current.componentCode]: current }
      }
      return current
    })
    await load()
    return op
  }

  watch(clusterId, () => {
    latest.value = {}
    failed.value = false
    void load()
  }, { immediate: true })
  return { latest, loading, failed, load, apply, wait }
}

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { clusterApi, namespaceApi } from '@/api'
import type { K8sClusterOption } from '@/types'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { useResourceContext } from '@/stores/context'
import { certificateAccess } from '@/utils/certificates'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import CertificateWorkspace from '@/components/cluster/CertificateWorkspace.vue'

const props = defineProps<{ platform: boolean }>()
const perm = usePermission()
const route = useRoute()
const { state, ready, load } = useResourceContext()
const access = computed(() => certificateAccess(perm, props.platform))
const canRead = computed(() => !!access.value)
const clusters = ref<K8sClusterOption[]>([])
const cluster = ref('')
const namespaces = ref<string[]>([])
const ns = ref('')
const loadingClusters = ref(false)
const loadingNamespaces = ref(false)
const query = computed(() => {
  if (!canRead.value) return null
  if (props.platform) return cluster.value && ns.value ? { clusterId: cluster.value, namespace: ns.value } : null
  if (perm.currentTenant && perm.currentTenant.tenantId !== state.tenantId) return null
  return ready.value && state.clusterId && state.namespace ? { clusterId: state.clusterId, namespace: state.namespace } : null
})

// 平台空间不一定分配给租户，使用集群实际命名空间。无分配列表权限时可直接输入名称。
watch([() => props.platform, canRead, () => route.query.clusterId], async ([platform, allowed, id], _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  cluster.value = ''
  clusters.value = []
  loadingClusters.value = false
  if (!allowed) return
  if (!platform) { await load(); return }
  loadingClusters.value = true
  try {
    const list = perm.has(apiCodes.allocationList) ? await clusterApi.options() : await clusterApi.list()
    if (!current) return
    clusters.value = list.filter(c => c.enabled === 1)
    cluster.value = clusters.value.find(c => c.clusterId === id)?.clusterId
      ?? (!id && clusters.value.length === 1 ? clusters.value[0]!.clusterId : '')
  } catch { /* 请求错误由拦截器提示 */ }
  finally { if (current) loadingClusters.value = false }
}, { immediate: true })

watch(cluster, async (id, _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  ns.value = ''
  namespaces.value = []
  loadingNamespaces.value = false
  if (!id || !perm.has(apiCodes.allocationList)) return
  loadingNamespaces.value = true
  try {
    const list = await namespaceApi.list(id)
    if (current) namespaces.value = list.map(n => n.name).sort()
  } catch { /* 仍可手动输入 */ }
  finally { if (current) loadingNamespaces.value = false }
}, { flush: 'sync' })

const workspace = ref<InstanceType<typeof CertificateWorkspace>>()
</script>

<template>
  <div>
    <PageHeader :title="platform ? '证书管理' : '证书'"
                :description="platform ? '管理命名空间内的证书、签发者和租户授权' : '通过 cert-manager 申请 TLS 证书，签发后可引用对应的 Secret'">
      <template v-if="platform && canRead">
        <el-select v-model="cluster" filterable placeholder="选择集群" :loading="loadingClusters" style="width: 200px">
          <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" />
        </el-select>
        <el-select v-model="ns" :disabled="!cluster" filterable allow-create default-first-option clearable
                   placeholder="选择或输入命名空间" :loading="loadingNamespaces" style="width: 224px">
          <el-option v-for="item in namespaces" :key="item" :value="item" />
        </el-select>
      </template>
      <el-button :disabled="!query || workspace?.busy" :loading="workspace?.loading" @click="workspace?.refresh()">刷新</el-button>
    </PageHeader>
    <EmptyState v-if="!access" title="当前账号无权查看证书" />
    <EmptyState v-else-if="!query" :title="platform ? '请选择集群和命名空间' : '请在顶栏选择租户、集群和命名空间'" />
    <CertificateWorkspace v-else ref="workspace"
      :key="[access.mode, platform ? '' : state.tenantId, query.clusterId, query.namespace, access.canWrite].join('/')"
      :mode="access.mode" :query="query" :can-write="access.canWrite"
      :can-inspect="perm.has(apiCodes.workloadList) && perm.has(apiCodes.podList)" />
  </div>
</template>

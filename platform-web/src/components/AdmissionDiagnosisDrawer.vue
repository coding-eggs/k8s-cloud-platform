<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { clusterApi, middlewareApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { usePermission } from '@/stores/permission'
import { matchingHooks, type AdmissionIssue, type AdmissionScope } from '@/utils/admissionDiagnosis'
import { extensionComponents, extensionOperators } from '@/utils/extensionRelations'
import { webhookStatuses, webhookTypeLabels } from '@/utils/webhookStatus'
import type { AdmissionWebhook, K8sComponentStatus, MiddlewareCatalogItem } from '@/types'

const props = defineProps<{ issue: AdmissionIssue; scope?: AdmissionScope | null; context?: string }>()
const emit = defineEmits<{ close: [] }>()
const perm = usePermission()
const clusterId = props.scope?.clusterId
const namespace = props.scope?.namespace
const canInspect = computed(() => !!clusterId && !perm.currentTenant && perm.has(pageCodes.cluster) && perm.has(apiCodes.clusterManage))
const canSeeNamespace = computed(() => !!clusterId && !!namespace && !perm.currentTenant
  && perm.has(pageCodes.namespace.detail) && perm.has(apiCodes.allocationList))
const namespaceTab = { quota: 'quota', limits: 'limitrange', security: 'overview' }
const namespaceLink = computed(() => {
  const kind = props.issue.kind
  if (!canSeeNamespace.value || kind === 'webhook' || kind === 'policy') return
  return { name: 'namespace-detail', query: { clusterId, name: namespace, tab: namespaceTab[kind] } }
})
const hooks = ref<AdmissionWebhook[]>([])
const components = ref<K8sComponentStatus[]>([])
const operators = ref<MiddlewareCatalogItem[]>([])
const loading = ref(false)
const failed = ref(false)
const incomplete = ref(false)
const live = computed(() => hooks.value.map(hook => {
  const component = extensionComponents(hook, components.value).find(link => link.owner)
  const operator = extensionOperators(hook, operators.value).find(link => link.owner)
  const owner = component?.component.name
    || (operator && operator.operator.name + ' Operator')
  return { hook, owner, warning: operator?.warning, query: {
    clusterId, extension: hook.type, configuration: hook.configuration, uid: hook.uid, resource: hook.name,
  } }
}))

// 只在用户展开时读取当前清单。当前配置可能与报错时不同。
async function loadHooks() {
  if (!clusterId || !canInspect.value || props.issue.kind !== 'webhook' || loading.value) return
  loading.value = true
  failed.value = incomplete.value = false
  hooks.value = []
  operators.value = []
  components.value = []
  try {
    hooks.value = matchingHooks(props.issue, await clusterApi.admissionWebhooks(clusterId))
    if (!hooks.value.length || !canInspect.value) return
    const [addons, catalog] = await Promise.allSettled([
      clusterApi.components(clusterId),
      perm.isAdmin && perm.has(pageCodes.app) && perm.has(apiCodes.middlewareRead)
        ? middlewareApi.catalog(clusterId) : Promise.resolve([]),
    ])
    if (addons.status === 'fulfilled') components.value = addons.value ?? []
    if (catalog.status === 'fulfilled') operators.value = catalog.value ?? []
    incomplete.value = addons.status === 'rejected' || catalog.status === 'rejected'
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
onMounted(loadHooks)
watch(canInspect, () => emit('close'))
</script>

<template>
  <el-drawer :model-value="true" append-to-body title="准入失败诊断" size="min(650px, 96vw)" @close="emit('close')">
    <article class="diagnosis">
      <h3>{{ issue.title }}</h3>
      <p v-if="context">{{ context }}</p>
      <dl>
        <template v-if="namespace"><dt>命名空间</dt><dd>{{ namespace }}</dd></template>
        <template v-if="issue.gpu">
          <dt>GPU 规格</dt><dd>{{ issue.gpu.spec }}</dd>
          <dt>本次申请</dt><dd>{{ issue.gpu.requested }} 张</dd>
          <dt>拒绝时已用 / 上限</dt><dd>{{ issue.gpu.used }} / {{ issue.gpu.hard }} 张</dd>
        </template>
        <template v-else-if="issue.resource"><dt>涉及资源</dt><dd>{{ issue.resource }}</dd></template>
        <template v-if="issue.name">
          <dt>{{ { webhook: 'Webhook', policy: '原生策略', quota: '资源配额', limits: '限制范围', security: '安全级别' }[issue.kind] }}</dt>
          <dd>{{ issue.name }}</dd>
        </template>
        <template v-if="issue.binding"><dt>绑定</dt><dd>{{ issue.binding }}</dd></template>
        <template v-if="issue.service"><dt>回调 Service</dt><dd>{{ issue.service }}</dd></template>
      </dl>
      <p>{{ issue.advice }}</p>
      <router-link v-if="namespaceLink" :to="namespaceLink" target="_blank" rel="noopener">
        {{ issue.kind === 'quota' ? '查看命名空间配额' : issue.kind === 'limits' ? '查看限制范围' : '查看命名空间' }}
      </router-link>
      <router-link v-else-if="issue.gpu && perm.currentTenant && perm.has('tenant:namespace:request')"
        :to="{ name: 'overview', query: { tab: 'requests' } }">查看空间配额与扩容申请</router-link>
      <template v-if="canInspect && issue.kind === 'policy'">
        <router-link :to="{ name: 'cluster-detail', query: { clusterId, admissionPolicy: issue.name } }" target="_blank" rel="noopener">查看当前策略</router-link>
        <router-link v-if="issue.binding" :to="{ name: 'cluster-detail', query: { clusterId, admissionPolicy: issue.name, binding: issue.binding } }" target="_blank" rel="noopener">查看当前绑定</router-link>
      </template>
      <template v-if="canInspect && issue.kind === 'webhook'">
        <header>
          <h3>当前集群配置</h3>
          <el-button text size="small" :loading="loading" @click="loadHooks">刷新</el-button>
        </header>
        <p>按名称和错误中可识别的 Service 匹配。以下状态来自当前清单，可能与报错时不同。</p>
        <p v-if="failed">无法读取 Webhook 清单，请检查集群连接和权限。</p>
        <p v-else-if="loading">正在核对 Webhook 和组件目录…</p>
        <p v-else-if="!live.length">当前未找到匹配项，配置可能已变更或删除。</p>
        <p v-else-if="live.length > 1">有多个候选项，请逐一核对匹配规则。</p>
        <p v-if="incomplete">部分组件目录查询失败，归属信息可能不完整。</p>
        <section v-for="{ hook, owner, warning, query } in live" :key="hook.uid + '/' + hook.name">
          <strong>{{ webhookTypeLabels[hook.type] }} · {{ hook.configuration }}</strong>
          <dl>
            <dt>所属组件</dt><dd>{{ owner || '未确认' }}</dd>
            <dt>回调目标</dt><dd>{{ hook.target }}</dd>
            <dt>后端状态</dt><dd>{{ webhookStatuses[hook.status][0] }}</dd>
            <dt>失败策略</dt><dd>{{ hook.failurePolicy }} · 超时 {{ hook.timeoutSeconds }} 秒{{ hook.paused ? ' · 已停用' : '' }}</dd>
          </dl>
          <p v-if="warning">{{ warning }}</p>
          <router-link :to="{ name: 'cluster-detail', query }" target="_blank" rel="noopener">查看 Webhook</router-link>
          <router-link :to="{ name: 'cluster-detail', query: { ...query, related: '1' } }" target="_blank" rel="noopener">查看关联组件</router-link>
        </section>
      </template>
      <p v-else-if="!canInspect && (issue.kind === 'webhook' || issue.kind === 'policy')">如需核对集群配置，请联系管理员并提供资源名称及失败时间。</p>
    </article>
  </el-drawer>
</template>

<style scoped>
.diagnosis { color: var(--text-2); line-height: 1.65; overflow-wrap: anywhere; }
h3, strong, dd { color: var(--text-1); }
h3 { margin: 0; font-size: 16px; }
p { margin: 10px 0; }
dl { display: grid; grid-template-columns: 108px minmax(0, 1fr); gap: 6px; margin: 14px 0; }
dd { margin: 0; }
header, section { border-top: 1px solid var(--border); padding-top: 16px; margin-top: 18px; }
header { display: flex; align-items: center; justify-content: space-between; }
a { color: var(--el-color-primary); margin-right: 16px; }
</style>

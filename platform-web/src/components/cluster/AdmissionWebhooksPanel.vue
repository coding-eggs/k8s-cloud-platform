<script setup lang="ts">
import { computed, ref, toRaw, watch } from 'vue'
import { Refresh, Search } from '@element-plus/icons-vue'
import { useClusterExtensions, type ClusterExtensions } from '@/composables/useClusterExtensions'
import { extensionComponents, extensionOperators, controllerHint, releaseKey } from '@/utils/extensionRelations'
import type { AdmissionWebhook, K8sComponentStatus } from '@/types'
import { webhookStatuses as statuses, webhookCategory as category, webhookTypeLabels } from '@/utils/webhookStatus'
import { fmtDate } from '@/utils/format'
import WebhookMaintenance from './WebhookMaintenance.vue'
import EmptyState from '@/components/EmptyState.vue'

const props = defineProps<{
  clusterId: string
  canManage?: boolean
  components?: K8sComponentStatus[]
  inventory?: ClusterExtensions
  canViewNamespace?: boolean
}>()
const emit = defineEmits<{ related: [row: AdmissionWebhook]; namespace: [name: string] }>()
const inventory = props.inventory ?? useClusterExtensions(() => props.clusterId)
const { items: hooks, loading: pending, failed } = inventory.hooks
const operatorLinks = computed(() => new Map(hooks.value.map(row => [toRaw(row),
  extensionOperators(row, inventory.operators.items.value)])))
function operatorHint(row: AdmissionWebhook) {
  return operatorLinks.value.get(toRaw(row))?.filter(link => !link.owner).map(link => link.operator.name + ' Operator').join('、')
}
function operatorWarning(row: AdmissionWebhook) {
  return operatorLinks.value.get(toRaw(row))?.find(link => link.warning)?.warning
}
function origin(row: AdmissionWebhook) {
  if (row.protectedHook) return '平台 GPU 准入'
  const linked = extensionComponents(row, props.components ?? []).find(m => m.owner)
  const owner = operatorLinks.value.get(toRaw(row))?.find(link => link.owner)?.operator
  return linked?.component.name || (owner && owner.name + ' Operator') || row.component || row.releaseName || row.managedBy || '未标注'
}
const selected = ref<AdmissionWebhook>()
const search = ref('')
const kind = ref('')
const state = ref('')
function resources(row: AdmissionWebhook) {
  return [...new Set(row.rules.flatMap(rule => rule.resources))].join('、') || '无匹配规则'
}
const issues = computed(() => hooks.value.filter(row => category(row) === 'issue'))
const blocking = computed(() => issues.value.filter(row => !row.paused && row.failurePolicy === 'Fail').length)
const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  return hooks.value.filter(row => (!kind.value || kind.value === row.type)
    && (!state.value || (state.value === 'paused' ? row.paused : state.value === category(row)))
    && (!q || [row.name, webhookTypeLabels[row.type], row.configuration, row.target, row.managedBy, row.owner, row.gpuNamespace, origin(row), operatorHint(row), operatorWarning(row), row.releaseName,
      ...row.rules.flatMap(rule => [...rule.resources, ...rule.apiGroups, ...rule.operations])]
      .join(' ').toLowerCase().includes(q)))
})

function refresh() {
  selected.value = undefined
  inventory.operators.refreshIfUsed()
  return inventory.hooks.load(true)
}
function openLinked(row: AdmissionWebhook) {
  selected.value = row
}
function related(row: AdmissionWebhook) {
  selected.value = undefined
  emit('related', row)
}
watch(() => props.clusterId, () => {
  selected.value = undefined
  search.value = kind.value = state.value = ''
  void inventory.hooks.load()
}, { immediate: true })
defineExpose({ refresh, openLinked })
</script>

<template>
  <section v-loading="pending" class="admission">
    <div class="toolbar">
      <h3>准入 Webhook <span v-if="!failed">共 {{ hooks.length }} 条</span></h3>
      <el-select v-model="kind" aria-label="准入类型" style="width: 178px">
        <el-option label="全部类型" value="" />
        <el-option v-for="(text, key) in webhookTypeLabels" :key="key" :label="text" :value="key" />
      </el-select>
      <el-select v-model="state" aria-label="后端状态" style="width: 144px">
        <el-option label="全部状态" value="" />
        <el-option :label="'异常 (' + issues.length + ')'" value="issue" />
        <el-option label="有就绪端点" value="ready" />
        <el-option label="已停用" value="paused" />
        <el-option label="未确认" value="unknown" />
      </el-select>
      <el-input v-model="search" clearable :prefix-icon="Search" placeholder="搜索名称、回调目标、资源或 API 组" style="width: 310px" />
      <el-button :icon="Refresh" :disabled="pending" @click="refresh">刷新</el-button>
    </div>
    <EmptyState v-if="failed" title="无法读取准入配置" description="请检查集群连接和 Webhook 配置读取权限后刷新。" />
    <template v-else>
      <el-alert v-if="issues.length" type="warning" :closable="false" show-icon>
        <template #title>
          {{ issues.length }} 条 Webhook 后端异常。<template v-if="blocking">其中 {{ blocking }} 条采用 Fail 策略，回调失败时会拒绝匹配的请求。</template>
          <el-button v-if="state !== 'issue'" link type="primary" @click="state = 'issue'; search = kind = ''">只看异常</el-button>
        </template>
      </el-alert>
      <p class="hint">仅检查 Service、端口和 EndpointSlice。未发起回调，无法据此确认 TLS 或实际准入结果。</p>
      <el-table :data="filtered" :empty-text="hooks.length ? '没有符合筛选条件的 Webhook' : '暂无准入 Webhook'">
        <el-table-column label="Webhook / 配置名称" min-width="260">
          <template #default="{ row }">
            <el-tag v-if="row.paused" type="warning" size="small">已停用</el-tag>
            <el-tag v-if="row.protectedHook" type="info" size="small">平台托管</el-tag>
            <el-button link type="primary" class="hook" @click="selected = row">{{ row.name }}</el-button>
            <div v-if="row.configuration !== row.name" class="secondary">{{ row.configuration }}</div>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="152">
          <template #default="{ row }: { row: AdmissionWebhook }">{{ webhookTypeLabels[row.type] }}</template>
        </el-table-column>
        <el-table-column label="组件 / 来源" min-width="156">
          <template #default="{ row }">
            <div>{{ origin(row) }}</div>
            <div v-if="operatorHint(row)" class="secondary">关联 · {{ operatorHint(row) }}</div>
            <div v-if="operatorWarning(row)" class="operator-warning">{{ operatorWarning(row) }}</div>
            <el-button link type="primary" @click="related(row)">关联资源</el-button>
          </template>
        </el-table-column>
        <el-table-column label="回调目标" prop="target" min-width="225" />
        <el-table-column label="后端状态" width="148">
          <template #default="{ row }: { row: AdmissionWebhook }">
            <el-tooltip :content="statuses[row.status][1]" placement="top">
              <el-tag :type="category(row) === 'issue' ? 'danger' : category(row) === 'ready' ? 'success' : 'info'">
                {{ statuses[row.status][0] }}
              </el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="失败策略 / 超时" width="146">
          <template #default="{ row }">{{ row.failurePolicy }} · {{ row.timeoutSeconds }} 秒</template>
        </el-table-column>
        <el-table-column label="匹配资源" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">{{ resources(row) }}</template>
        </el-table-column>
        <el-table-column width="80" fixed="right">
          <template #default="{ row }"><el-button link type="primary" @click="selected = row">详情</el-button></template>
        </el-table-column>
      </el-table>
    </template>

    <el-drawer :model-value="!!selected" title="Webhook 详情" size="min(780px, 94vw)" append-to-body @close="selected = undefined">
      <template v-if="selected">
        <h3 class="name">{{ selected.name }}</h3>
        <el-alert :title="statuses[selected.status][0]" :description="statuses[selected.status][1]"
          :type="category(selected) === 'issue' ? 'warning' : 'info'" show-icon :closable="false" />
        <dl>
          <dt>配置名称</dt><dd>{{ selected.configuration }}</dd>
          <dt>类型</dt><dd>{{ webhookTypeLabels[selected.type] }} · {{ selected.type }}WebhookConfiguration</dd>
          <dt>创建时间</dt><dd>{{ fmtDate(selected.createdAt) }}</dd>
          <dt>组件 / 来源</dt>
          <dd>{{ origin(selected) }} <el-button link type="primary" @click="related(selected)">关联资源</el-button></dd>
          <dt>Helm 发布</dt><dd>{{ releaseKey(selected) || selected.releaseName || '未标注' }}</dd>
          <template v-if="selected.gpuNamespace">
            <dt>GPU 配额</dt>
            <dd><el-button v-if="canViewNamespace" link type="primary" @click="emit('namespace', selected.gpuNamespace)">
              {{ selected.gpuNamespace }} · 查看命名空间配额
            </el-button><span v-else>{{ selected.gpuNamespace }}</span></dd>
          </template>
          <dt>所属资源</dt><dd>{{ selected.owner || '无 ownerReferences' }}</dd>
          <dt>回调目标</dt><dd>{{ selected.target }}</dd>
          <dt>失败策略</dt><dd>{{ selected.failurePolicy }} · 超时 {{ selected.timeoutSeconds }} 秒，回调出错时{{ selected.failurePolicy === 'Fail' ? '拒绝匹配的请求' : '跳过此 Webhook' }}</dd>
        </dl>
        <el-alert v-if="controllerHint(selected) && !selected.protectedHook" type="warning" :closable="false"
          :title="controllerHint(selected) + '。手动变更可能被控制器覆盖，请优先核对管理方配置。'" />
        <WebhookMaintenance :key="[clusterId, selected.uid, selected.resourceVersion, selected.name].join('/')"
          :cluster-id="clusterId" :row="selected" :can-manage="!!canManage" @changed="refresh" />
        <h3>匹配规则</h3>
        <el-table :data="selected.rules" empty-text="无匹配规则">
          <el-table-column label="操作" min-width="112"><template #default="{ row }">{{ row.operations.join('、') }}</template></el-table-column>
          <el-table-column label="API 组 / 版本" min-width="160">
            <template #default="{ row }">{{ row.apiGroups.map((g: string) => g || 'core').join('、') }} / {{ row.apiVersions.join('、') }}</template>
          </el-table-column>
          <el-table-column label="资源" min-width="150"><template #default="{ row }">{{ row.resources.join('、') }}</template></el-table-column>
          <el-table-column label="范围" prop="scope" min-width="116" />
        </el-table>
        <dl>
          <dt>匹配策略</dt><dd>{{ selected.matchPolicy }}</dd>
          <dt>命名空间选择器</dt><dd>{{ selected.namespaceSelector || '不限' }}</dd>
          <dt>对象选择器</dt><dd>{{ selected.objectSelector || '不限' }}</dd>
          <dt>附加条件名称</dt><dd>{{ selected.conditions.join('、') || '无' }}</dd>
        </dl>
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.operator-warning { color: var(--warning); font-size: 13px; }
.admission { min-height: 200px; }
.toolbar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 16px; }
h3 { margin: 0 0 12px; font-size: 15px; }
.toolbar h3 { margin: 0 auto 0 0; }
h3 span, .secondary, .hint { color: var(--text-3); font-size: 13px; font-weight: 400; }
h3 span { margin-left: 8px; }
.hint { margin: 12px 0; }
.name, .secondary, .hook { overflow-wrap: anywhere; }
.hook { white-space: normal; text-align: left; height: auto; line-height: 1.5; }
dl { display: grid; grid-template-columns: 116px minmax(0, 1fr); margin: 20px 0 24px; gap: 10px; line-height: 1.6; }
dt { color: var(--text-2); }
dd { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>

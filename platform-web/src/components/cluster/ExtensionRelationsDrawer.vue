<script setup lang="ts">
import { healthSummary } from '@/utils/componentHealth'
import { computed, ref, watch } from 'vue'
import { Refresh, Search } from '@element-plus/icons-vue'
import type { ClusterExtensions } from '@/composables/useClusterExtensions'
import type { K8sComponentStatus } from '@/types'
import { webhookStatuses, webhookTypeLabels } from '@/utils/webhookStatus'
import {
  controllerHint, extensionComponents, extensionOperators, operatorStatus, extensionIssue, relatedReasons, releaseKey,
  type Extension, type ExtensionFocus,
} from '@/utils/extensionRelations'

const props = defineProps<{ focus: ExtensionFocus; inventory: ClusterExtensions; components: K8sComponentStatus[] }>()
const emit = defineEmits<{ close: []; inspect: [item: Extension]; component: [code: string]; operator: [code: string]; refreshOperator: [] }>()
const { hooks, crds, operators } = props.inventory
const operator = computed(() => props.focus.type === 'operator' ? props.focus.operator : undefined)
const operatorMatches = computed(() => item.value ? extensionOperators(item.value, operators.items.value) : [])
const missing = computed(() => {
  if (!operator.value?.operatorInstalled || crds.loading.value || crds.failed.value) return []
  const names = new Set(crds.items.value.map(row => row.name))
  return operator.value.operatorResources?.requiredCrds.filter(name => !names.has(name)) ?? []
})
const item = computed(() => props.focus.type === 'resource' ? props.focus.item : undefined)
const component = computed(() => {
  const focus = props.focus
  return focus.type === 'component' ? props.components.find(c => c.code === focus.code) : undefined
})
function stateLabel(row: K8sComponentStatus) {
  if (row.state === 'INSTALLED_UNHEALTHY') return healthSummary(row)
  return { INSTALLED_HEALTHY: '运行正常', UNKNOWN: '未探测', NOT_INSTALLED: '未探测到' }[row.state]
}
const matches = computed(() => item.value ? extensionComponents(item.value, props.components) : [])
const showHooks = computed(() => !item.value || 'group' in item.value)
const showCrds = computed(() => !item.value || 'type' in item.value)
const pending = computed(() => (showHooks.value && hooks.loading.value) || (showCrds.value && crds.loading.value))
const query = ref('')
function load(force = false) {
  if (operator.value && force) emit('refreshOperator')
  if (item.value && force) operators.refreshIfUsed()
  if (showHooks.value) void hooks.load(force)
  if (showCrds.value) void crds.load(force)
}
watch(() => props.focus.type === 'operator' ? props.focus.operator.code : props.focus,
  () => { query.value = ''; load() }, { immediate: true })

function describe(row: Extension) {
  const current = item.value
  let warning = ''
  let reasons: string[]
  if (current) {
    if ('type' in row && 'group' in current) reasons = relatedReasons(row, current)
    else if ('group' in row && 'type' in current) reasons = relatedReasons(current, row)
    else return
  } else if (operator.value) {
    const match = extensionOperators(row, [operator.value])[0]
    if (!match) return
    reasons = match.reasons
    warning = match.warning
  } else {
    const match = extensionComponents(row, props.components).find(m => m.component.code === component.value?.code)
    if (!match) return
    reasons = match.reasons
  }
  if (!reasons.length) return
  const hook = 'type' in row
  const status = hook ? row.status : row.conversionStatus
  const labels = []
  if (hook && row.paused) labels.push('已停用')
  if (!hook && row.state !== 'ESTABLISHED') labels.push({ CONFLICT: '名称冲突', PENDING: '待建立', TERMINATING: '删除中' }[row.state])
  if (status) labels.push(webhookStatuses[status][0])
  return {
    row, reasons, kind: hook ? webhookTypeLabels[row.type] : 'CRD',
    detail: hook ? row.configuration + ' · ' + row.target : row.kind + ' · ' + row.servedVersions.join('、'),
    controller: controllerHint(row), warning, issue: !!warning || extensionIssue(row), label: labels.join(' · ') || '已建立',
  }
}
const rows = computed(() => {
  const list: Extension[] = []
  if (showHooks.value) list.push(...hooks.items.value)
  if (showCrds.value) list.push(...crds.items.value)
  return list.map(describe).filter(r => r != null).sort((a, b) =>
    Number(b.issue) - Number(a.issue) || a.row.name.localeCompare(b.row.name))
})
const visible = computed(() => {
  const q = query.value.trim().toLowerCase()
  return q ? rows.value.filter(r => [r.row.name, r.kind, r.detail, r.controller, ...r.reasons].join(' ').toLowerCase().includes(q)) : rows.value
})
const hasCrds = computed(() => rows.value.some(r => r.kind === 'CRD'))
const issues = computed(() => rows.value.filter(r => r.issue).length)
const failCount = computed(() => rows.value.filter(({ row }) => 'type' in row && !row.paused && row.failurePolicy === 'Fail').length)
const partial = computed(() => (showHooks.value && hooks.failed.value) || (showCrds.value && crds.failed.value))
</script>

<template>
  <el-drawer :model-value="true" title="关联资源" size="min(990px, 95vw)" append-to-body @close="emit('close')">
    <div class="summary">
      <h3>{{ operator ? operator.name + ' Operator' : component?.name || item?.name }}</h3>
      <el-tag v-if="operator" type="info">{{ operatorStatus(operator) }}</el-tag>
      <el-tag v-if="component" type="info">{{ stateLabel(component) }}</el-tag>
      <el-tag v-if="item" type="info">{{ 'group' in item ? 'CRD' : webhookTypeLabels[item.type] }}</el-tag>
      <el-button :icon="Refresh" :disabled="pending" @click="load(true)">刷新清单</el-button>
    </div>
    <template v-if="operator">
      <p v-if="focus.type === 'operator'">集群 · {{ focus.clusterName }}　平台预期的 Helm 发布 · {{ releaseKey(operator.operatorResources) }}</p>
      <el-alert v-if="operator.operatorResources?.releaseState === 'UNKNOWN'" type="warning" :closable="false"
        title="无法核实 Helm 发布状态，暂不判断卸载残留。" />
      <el-alert v-if="missing.length" type="warning" :closable="false" :title="'缺少必需 CRD · ' + missing.join('、')" />
    </template>
    <template v-if="item">
      <p v-if="'type' in item">{{ item.configuration }} · {{ item.target }}</p>
      <p v-if="releaseKey(item)">资源声明的 Helm 发布 · {{ releaseKey(item) }}</p>
      <p v-if="controllerHint(item)">{{ controllerHint(item) }}，手动变更可能被控制器覆盖。</p>
      <p v-if="item.serviceSource?.managedBy">回调 Service 管理方 · {{ item.serviceSource.managedBy }}</p>
      <p v-if="releaseKey(item.serviceSource)">回调 Service 的 Helm 发布 · {{ releaseKey(item.serviceSource) }}</p>
      <p v-if="item.serviceSource?.controller">回调 Service 的控制器 · {{ item.serviceSource.controller }}</p>
      <div v-for="match in matches" :key="match.component.code" class="match">
        <el-button type="primary" link @click="emit('component', match.component.code)">{{ match.component.name }}</el-button>
        <el-tag size="small" type="info">{{ match.owner ? '发布匹配' : '关联线索' }}</el-tag>
        <span>{{ stateLabel(match.component) }} · {{ match.reasons.join('、') }}</span>
      </div>
      <div v-for="link in operatorMatches" :key="link.operator.code" class="match">
        <el-button type="primary" link @click="emit('operator', link.operator.code)">{{ link.operator.name }} Operator</el-button>
        <el-tag size="small" type="info">{{ link.owner ? '发布匹配' : link.required ? '目录匹配' : '关联线索' }}</el-tag>
        <span>{{ operatorStatus(link.operator) }} · {{ link.reasons.join('、') }}</span>
        <span v-if="link.warning" class="warning">{{ link.warning }}</span>
      </div>
      <p v-if="operators.loading.value" class="muted">正在核对中间件 Operator 目录…</p>
      <p v-else-if="operators.failed.value" class="warning">中间件 Operator 目录读取失败，关联结果不完整。</p>
      <p v-else-if="!matches.length && !operatorMatches.length" class="muted">未匹配到可见目录中的发布或 API 组，仍可按下方关联依据核对。</p>
    </template>
    <p class="muted">只有资源声明的 Helm 发布名和命名空间唯一匹配时才标记发布归属。必需 CRD 名称、规则、控制器 API 组和共用 Service 仅说明相关。</p>
    <el-alert v-if="partial" type="error" :closable="false" show-icon
      :title="[showHooks && hooks.failed.value ? 'Webhook' : '', showCrds && crds.failed.value ? 'CRD' : ''].filter(Boolean).join('、') + ' 清单读取失败，结果不完整。'" />
    <el-alert v-if="component?.state === 'NOT_INSTALLED' && rows.length" type="warning" :closable="false" show-icon
      title="未探测到组件，仍有相关资源。请核对安装位置与历史发布，确认是否存在卸载残留。" />
    <el-alert v-if="failCount || hasCrds"
      type="warning" :closable="false" show-icon>
      <template #title>
        <template v-if="failCount">有 {{ failCount }} 条相关 Webhook 采用 Fail 策略且未标记停用。移除回调后端可能阻塞匹配请求。</template>
        <template v-if="hasCrds">变更前请逐项查看 CRD 实例和转换依赖，删除定义会影响全部实例。</template>
      </template>
    </el-alert>
    <div class="summary list-heading">
      <h4>{{ item ? (showHooks ? '相关准入 Webhook' : '相关 CRD') : 'Webhook 与 CRD' }}</h4>
      <span v-if="!pending" class="muted">{{ partial ? '已读取' : '共' }} {{ rows.length }} 项 · 需核查 {{ issues }} 项</span>
      <el-input v-model="query" :prefix-icon="Search" clearable placeholder="搜索名称、目标或关联依据" style="width: 268px" />
    </div>
    <el-table v-loading="pending" :data="visible" :empty-text="partial ? '清单不完整，请重试' : query ? '无匹配项' : '未发现明确关联'">
      <el-table-column prop="kind" label="类型" width="152" />
      <el-table-column label="名称 / 详情" min-width="240">
        <template #default="{ row }">
          <el-button link type="primary" class="name" @click="emit('inspect', row.row)">{{ row.row.name }}</el-button>
          <div class="muted">{{ row.detail }}</div>
        </template>
      </el-table-column>
      <el-table-column label="关联依据" min-width="224">
        <template #default="{ row }">
          <div v-for="reason in row.reasons" :key="reason">{{ reason }}</div>
          <div v-if="row.controller" class="muted">{{ row.controller }}</div>
        </template>
      </el-table-column>
      <el-table-column label="状态" min-width="138">
        <template #default="{ row }">
          <div v-if="row.warning" class="warning">{{ row.warning }}</div>
          <span :class="{ warning: row.issue }">{{ row.label }}</span>
        </template>
      </el-table-column>
    </el-table>
  </el-drawer>
</template>

<style scoped>
.summary, .match { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.summary { margin-bottom: 14px; }
h3, h4 { margin: 0; overflow-wrap: anywhere; }
.summary .el-button, .summary .el-input { margin-left: auto; }
p, .match { margin: 10px 0; line-height: 1.65; overflow-wrap: anywhere; }
.list-heading { margin-top: 20px; }
.el-alert + .el-alert { margin-top: 10px; }
.muted { color: var(--text-3); font-size: 13px; overflow-wrap: anywhere; }
.warning { color: var(--warning); }
.name { white-space: normal; height: auto; text-align: left; line-height: 1.5; overflow-wrap: anywhere; }
</style>

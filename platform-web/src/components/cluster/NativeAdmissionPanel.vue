<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import { clusterApi } from '@/api'
import type { NativeEntry, NativeInventory, NativeKind } from '@/types'
import NativeAdmissionGuide from './NativeAdmissionGuide.vue'
import NativeAdmissionEditor from './NativeAdmissionEditor.vue'

const props = defineProps<{ clusterId: string; canManage: boolean; initialPolicy?: string; initialBinding?: string }>()
const inventory = ref<NativeInventory>()
const loading = ref(false)
const failed = ref(false)
const bindingTab = ref(false)
const policyFilter = ref('')
const query = ref('')
const selected = ref<NativeEntry>()
const editor = ref<{ kind: NativeKind; row?: NativeEntry; policyName?: string }>()
const policy = 'ValidatingAdmissionPolicy'
const binding = 'ValidatingAdmissionPolicyBinding'
const policies = computed(() => inventory.value?.policies ?? [])
const bindings = computed(() => inventory.value?.bindings ?? [])
const byName = computed(() => new Map(policies.value.map(p => [p.name, p])))
const linked = computed(() => {
  const result = new Map<string, NativeEntry[]>()
  for (const row of bindings.value) {
    const name = row.spec.policyName!
    if (!result.has(name)) result.set(name, [])
    result.get(name)!.push(row)
  }
  return result
})
const rows = computed(() => {
  const filter = query.value.trim().toLowerCase()
  return (bindingTab.value ? bindings.value : policies.value).filter(row =>
    (!policyFilter.value || row.spec.policyName === policyFilter.value) &&
    [row.name, row.managedBy, row.spec.policyName, resources(row), ...(row.spec.validationActions ?? [])]
      .join(' ').toLowerCase().includes(filter))
})
function resources(row: NativeEntry) {
  const rules = row.spec.matchConstraints?.resourceRules ?? []
  return [...new Set(rules.flatMap(rule => rule.resources ?? []))].join('、')
}
function showBindings(row: NativeEntry) {
  bindingTab.value = true
  query.value = ''
  policyFilter.value = row.name
}
let followLink = true
function openLinkedPolicy(data: NativeInventory) {
  if (!followLink || !props.initialPolicy || !data.supported) return
  followLink = false
  bindingTab.value = !!props.initialBinding
  selected.value = props.initialBinding
    ? data.bindings.find(b => b.name === props.initialBinding && b.spec.policyName === props.initialPolicy)
    : data.policies.find(p => p.name === props.initialPolicy)
  if (!selected.value) ElMessage.warning('当前未找到与报错信息一致的策略或绑定，请核对清单')
}
let sequence = 0
async function refresh() {
  const id = ++sequence
  selected.value = editor.value = undefined
  policyFilter.value = ''
  inventory.value = undefined
  failed.value = false
  loading.value = !!props.clusterId
  if (!props.clusterId) return
  try {
    const result = await clusterApi.nativeAdmission(props.clusterId)
    if (id === sequence) {
      inventory.value = result
      openLinkedPolicy(result)
    }
  } catch {
    if (id === sequence) failed.value = true
  } finally {
    if (id === sequence) loading.value = false
  }
}
watch(() => props.clusterId, () => {
  query.value = ''
  bindingTab.value = false
  void refresh()
}, { immediate: true })
defineExpose({ refresh })
</script>

<template>
  <section v-loading="loading" class="native">
    <div class="toolbar">
      <el-radio-group v-model="bindingTab" @change="query = policyFilter = ''">
        <el-radio-button :value="false">策略（{{ policies.length }}）</el-radio-button>
        <el-radio-button :value="true">绑定（{{ bindings.length }}）</el-radio-button>
      </el-radio-group>
      <el-tag v-if="policyFilter" closable @close="policyFilter = ''">策略 · {{ policyFilter }}</el-tag>
      <el-input v-model="query" clearable :prefix-icon="Search" placeholder="搜索名称、资源、动作或管理方" />
      <el-button :icon="Refresh" :loading="loading" @click="refresh">刷新</el-button>
      <template v-if="canManage && inventory?.supported">
        <el-button type="primary" @click="editor = { kind: policy }">新建策略</el-button>
        <el-button :disabled="!policies.length" @click="editor = { kind: binding }">新建绑定</el-button>
      </template>
    </div>
    <el-alert v-if="failed" type="error" :closable="false" title="读取失败，请检查集群连接及 RBAC 权限后刷新" />
    <el-empty v-else-if="inventory && !inventory.supported" description="集群未提供原生准入策略和绑定的 v1 API" />
    <template v-else-if="inventory">
      <div class="policy-intro">
        <p>API Server 在集群内执行 CEL 规则。绑定决定适用范围和校验失败时的动作，建议先用 Warn 和 Audit 观察。</p>
        <NativeAdmissionGuide />
      </div>
      <el-table :key="String(bindingTab)" :data="rows" row-key="uid" :empty-text="query ? '没有匹配的资源' : bindingTab ? '暂无绑定' : '暂无原生准入策略'">
        <el-table-column :label="bindingTab ? '绑定名称' : '策略名称'" min-width="210">
          <template #default="{ row }">
            <el-link type="primary" @click="selected = row">{{ row.name }}</el-link>
            <div v-if="row.managedBy" class="hint">{{ row.managedBy }} · 只读</div>
          </template>
        </el-table-column>
        <template v-if="bindingTab">
          <el-table-column label="关联策略" min-width="200">
            <template #default="{ row }">
              <el-link v-if="byName.has(row.spec.policyName)" @click="selected = byName.get(row.spec.policyName)">{{ row.spec.policyName }}</el-link>
              <el-tag v-else type="danger">策略缺失 · {{ row.spec.policyName }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="绑定范围" min-width="160">
            <template #default="{ row }">{{ row.spec.matchResources?.namespaceSelector?.matchLabels?.['kubernetes.io/metadata.name'] || (row.spec.matchResources ? '查看匹配条件' : '策略全部范围') }}</template>
          </el-table-column>
          <el-table-column label="校验失败动作" min-width="165">
            <template #default="{ row }">
              <el-tag v-for="action in row.spec.validationActions" :key="action" :type="action === 'Deny' ? 'danger' : 'info'">{{ action }}</el-tag>
            </template>
          </el-table-column>
        </template>
        <template v-else>
          <el-table-column label="匹配资源" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ resources(row) || '查看匹配条件' }}</template>
          </el-table-column>
          <el-table-column label="执行出错时" width="115">
            <template #default="{ row }">{{ row.spec.failurePolicy || 'Fail' }}</template>
          </el-table-column>
          <el-table-column label="类型检查" min-width="120">
            <template #default="{ row }">
              <el-link v-if="row.warnings.length" type="warning" @click="selected = row">{{ row.warnings.length }} 条警告</el-link>
              <span v-else>{{ row.pending ? '待更新' : '无已报警告' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="关联绑定" width="110">
            <template #default="{ row }">
              <el-button v-if="linked.has(row.name)" link type="primary" @click="showBindings(row)">{{ linked.get(row.name)?.length }} 个绑定</el-button>
              <span v-else>未绑定</span>
            </template>
          </el-table-column>
        </template>
        <el-table-column v-if="canManage" label="操作" width="165" fixed="right">
          <template #default="{ row }">
            <el-button v-if="!bindingTab" link type="primary" @click="editor = { kind: binding, policyName: row.name }">绑定</el-button>
            <el-button v-if="!row.managedBy" link type="primary" @click="editor = { kind: row.kind, row }">维护</el-button>
          </template>
        </el-table-column>
      </el-table>
    </template>
    <el-drawer :model-value="!!selected" :title="selected?.name" size="min(720px, 95%)" append-to-body @close="selected = undefined">
      <template v-if="selected">
        <p>{{ selected.kind }} · 资源版本 {{ selected.resourceVersion }}</p>
        <el-alert v-for="(warning, i) in selected.warnings" :key="i" type="warning" :title="warning" :closable="false" />
        <pre>{{ JSON.stringify(selected.spec, null, 2) }}</pre>
      </template>
    </el-drawer>
    <NativeAdmissionEditor v-if="editor && canManage" v-bind="editor" :policies="policies" :cluster-id="clusterId"
      @close="editor = undefined" @changed="bindingTab = editor.kind === binding; query = ''; refresh()" />
  </section>
</template>

<style scoped>
.native { min-height: 180px; }
.toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.toolbar .el-input { width: min(100%, 300px); }
.toolbar .el-button { margin: 0; }
.policy-intro { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; margin: 16px 0 12px; }
.policy-intro p { margin: 0; line-height: 1.6; }
.hint, p { color: var(--el-text-color-secondary); font-size: 13px; }
.hint { margin-top: 4px; }
.el-tag + .el-tag { margin-left: 5px; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.6; }
</style>

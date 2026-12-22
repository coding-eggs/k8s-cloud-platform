<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Box, Grid } from '@element-plus/icons-vue'
import { applicationApi, appServiceApi } from '@/api'
import type {
  ApplicationView, AppOverview, PipelineCanvasNode, PipelineConnection,
  PipelineDeployTarget, PipelineServiceTarget,
} from '@/types'
import { defaultDeployment, deploymentRows, imageRepo, imageTagPreview, selectAllServices } from './runParameters'

const props = defineProps<{
  nodes: PipelineCanvasNode[]
  maskedNodes?: PipelineCanvasNode[]
  tenantId?: string
  clusterId?: string
  namespace?: string
  connections: PipelineConnection[]
  modelValue: PipelineDeployTarget
  sharedTag?: ReturnType<typeof imageTagPreview>
  editing?: boolean
}>()
const emit = defineEmits<{
  'update:modelValue': [value: PipelineDeployTarget]
  valid: [valid: boolean]
}>()

const apps = ref<ApplicationView[]>([])
const overview = ref<AppOverview>()
const loadingApps = ref(false)
const loadingServices = ref(false)
const selectedApp = computed(() => apps.value.find(app => app.id === props.modelValue.appId))
const rows = computed(() => deploymentRows(overview.value?.services ?? [], props.nodes, props.connections, props.maskedNodes))
const available = computed(() => rows.value.filter(row => !row.reason))
const selected = computed(() => new Map(props.modelValue.targets.map(t => [t.serviceKey, t.nodeId])))
const allChecked = computed(() => available.value.length > 0 && available.value.every(row => selected.value.has(row.serviceKey)))
const invalid = computed(() => props.modelValue.targets.filter(t => !available.value.some(row =>
  row.serviceKey === t.serviceKey && (!t.nodeId || row.candidates.some(node => node.id === t.nodeId)))))
const pendingSource = computed(() => props.modelValue.targets.some(t => !t.nodeId))

function setTargets(targets: PipelineServiceTarget[]) {
  emit('update:modelValue', { appId: props.modelValue.appId, targets })
}

let choosingFirstApp = !props.modelValue.appId
function chooseApp(appId: string) {
  // 只有首次选择时才恢复对应应用的明确默认值。切换应用要重新确认服务。
  const useDefaults = !props.editing && choosingFirstApp && appId
  choosingFirstApp = false
  emit('update:modelValue', useDefaults ? defaultDeployment(props.nodes, appId) : { appId: appId || '', targets: [] })
}

type Row = ReturnType<typeof deploymentRows>[number]
function tagPreview(row: Row) {
  if (row.reason) return ''
  const source = row.candidates.find(node => node.id === (selected.value.get(row.serviceKey) || row.singleSource))
  const tag = props.sharedTag ?? (source && imageTagPreview(source))
  return tag ? (tag.fixed ? ':' : ' · ') + tag.label : ''
}

function chooseService(row: Row, checked: boolean, nodeId?: string) {
  const remaining = props.modelValue.targets.filter(t => t.serviceKey !== row.serviceKey)
  if (checked) remaining.push({
    serviceKey: row.serviceKey,
    nodeId: nodeId ?? row.singleSource,
  })
  setTargets(remaining)
}

function toggleAll(checked: boolean) {
  setTargets(checked ? selectAllServices(rows.value, selected.value) : [])
}

// 同仓库多个来源待选时，屏蔽上游可能同时移除全部候选，也可能只剩一个。
watch(rows, visible => {
  if (!pendingSource.value || !overview.value) return
  const services = overview.value.services
  let changed = false
  const targets = props.modelValue.targets.flatMap(target => {
    if (target.nodeId) return [target]
    const row = visible.find(row => row.serviceKey === target.serviceKey)
    if (!row && services.some(service => service.key === target.serviceKey)) {
      changed = true
      return []
    }
    if (!row?.singleSource || row.reason) return [target]
    changed = true
    return [{ ...target, nodeId: row.singleSource }]
  })
  if (changed) setTargets(targets)
})

watch(() => [props.clusterId, props.namespace, props.tenantId], async (_, __, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  apps.value = []
  loadingApps.value = false
  if (!props.clusterId || !props.namespace) return
  loadingApps.value = true
  try {
    const all = await applicationApi.list(props.clusterId, props.tenantId)
    if (current) apps.value = (all ?? []).filter(app =>
      app.namespace === props.namespace && (app.liveReleaseNo ?? 0) > 0)
  } catch {
    // 请求拦截器已提示
  } finally {
    if (current) loadingApps.value = false
  }
}, { immediate: true })

watch(selectedApp, async (app, _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  overview.value = undefined
  loadingServices.value = false
  if (!app) return
  loadingServices.value = true
  try {
    const detail = await appServiceApi.overview(app.id, props.tenantId)
    if (current) overview.value = detail
  } catch {
    // 请求拦截器已提示
  } finally {
    if (current) loadingServices.value = false
  }
}, { immediate: true })

const error = computed(() => {
  if (!props.clusterId || !props.namespace) return '请先选择集群和命名空间'
  if (loadingApps.value || loadingServices.value) return ''
  if (props.modelValue.appId && !selectedApp.value) return '当前应用不可用，请重新选择'
  if (selectedApp.value?.status === 'DELETING') return '该应用正在删除'
  if (overview.value?.activeExecution && !props.editing) return '该应用正在发布，请稍后再试'
  if (invalid.value.length) return '以下服务的发布目标已不可用，请重新选择 ' + invalid.value.map(t => t.serviceKey).join('、')
  if (pendingSource.value) return '同一仓库有多个镜像节点，请为勾选的服务选择来源'
  return ''
})
watch(() => Boolean(!error.value && selectedApp.value && overview.value && selected.value.size),
  valid => emit('valid', valid), { immediate: true })
</script>

<template>
  <div class="deploy-target" :class="{ 'run-target': !editing }">
    <div class="app-picker">
      <span v-if="!editing" class="app-label">目标应用</span>
      <el-select :model-value="modelValue.appId" filterable clearable placeholder="选择应用" aria-label="目标应用"
                 :loading="loadingApps" :disabled="!clusterId || !namespace"
                 no-data-text="同一命名空间内没有已发布的应用" @change="chooseApp">
        <template v-if="!editing" #prefix><el-icon><Grid /></el-icon></template>
        <el-option v-for="app in apps" :key="app.id" :value="app.id" :label="app.displayName || app.name" />
      </el-select>
      <template v-if="!editing">
        <span v-if="namespace" class="namespace">命名空间 <b>{{ namespace }}</b></span>
        <span v-if="overview" class="selection-count">已选 <b>{{ selected.size }} / {{ rows.length }}</b> 个服务</span>
      </template>
    </div>

    <template v-if="editing && nodes[0]">
      <el-select :model-value="modelValue.targets[0]?.serviceKey" filterable clearable placeholder="选择服务"
                 aria-label="目标服务" :disabled="!selectedApp" :loading="loadingServices" no-data-text="应用下没有服务"
                 @change="(key: string) => setTargets(key ? [{ nodeId: nodes[0]!.id, serviceKey: key }] : [])">
        <el-option v-for="row in rows" :key="row.serviceKey" :value="row.serviceKey" :disabled="!!row.reason"
                   :label="row.serviceKey" :title="row.repo">
          {{ row.serviceKey }}<span v-if="row.reason" class="option-note"> · {{ row.reason }}</span>
        </el-option>
      </el-select>
      <span class="note">{{ namespace }} · {{ imageRepo(nodes[0], connections) || '请配置镜像仓库和镜像名' }}</span>
    </template>

    <div v-else-if="loadingServices" class="note">正在加载应用服务…</div>
    <template v-else-if="overview">
      <div v-if="!rows.length" class="note">{{ overview.services.length ? '该应用对应的镜像节点已全部屏蔽' : '应用下没有服务' }}</div>
      <div v-else class="service-list">
        <div class="service-row service-head">
          <el-checkbox aria-label="全选可部署服务" title="全选可部署服务"
                       :model-value="allChecked" :indeterminate="selected.size > 0 && !allChecked"
                       :disabled="!available.length && !selected.size" @change="toggleAll(Boolean($event))">
            服务名称
          </el-checkbox>
          <span>镜像节点</span>
          <span>部署镜像</span>
        </div>
        <div v-for="row in rows" :key="row.serviceKey" class="service-row">
          <div class="service-name">
            <el-checkbox :model-value="selected.has(row.serviceKey)" :disabled="!!row.reason" :title="row.serviceKey"
                         @change="chooseService(row, Boolean($event))">{{ row.serviceKey }}</el-checkbox>
          </div>
          <span v-if="row.reason" class="note">{{ row.reason }}</span>
          <el-select v-else-if="row.candidates.length > 1" size="small" :aria-label="row.serviceKey + ' 镜像来源'"
                     placeholder="选择镜像来源" :model-value="selected.get(row.serviceKey)"
                     @change="(id: string) => chooseService(row, true, id)">
            <el-option v-for="n in row.candidates" :key="n.id" :value="n.id" :label="n.name ? n.name + ' · ' + n.id : n.id" />
          </el-select>
          <span v-else-if="row.candidates[0]" class="image-node" :title="row.candidates[0].id">
            <el-icon><Box /></el-icon>{{ row.candidates[0].name || row.candidates[0].id }}
          </span>
          <div class="repo">{{ row.repo || '—' }}<code>{{ tagPreview(row) }}</code></div>
        </div>
      </div>
    </template>

    <div v-if="error" class="note error" role="alert">
      {{ error }}
      <el-button v-if="invalid.length && !editing" link type="primary"
                 @click="setTargets(modelValue.targets.filter(t => !invalid.includes(t)))">移除不可用项</el-button>
    </div>
  </div>
</template>

<style scoped>
.deploy-target { display: grid; gap: 8px; font-size: 13px; color: var(--text-2); }
.app-picker { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 14px; }
.app-picker .el-select { width: min(100%, 340px); }
.note, .option-note { font-size: 12px; color: var(--text-3); overflow-wrap: anywhere; }
.error { color: var(--danger); }
.run-target { grid-template-columns: minmax(0, 1fr); gap: 15px; }
.run-target .app-picker .el-select { width: min(100%, 355px); }
.run-target .note { color: var(--run-muted); }
.run-target .error { color: var(--danger); }
.app-label { flex: 0 0 64px; font-size: 14px; }
.namespace { color: var(--run-muted); overflow-wrap: anywhere; }
.namespace b { margin-left: 6px; font-weight: 500; color: var(--text-2); }
.selection-count { margin-left: auto; white-space: nowrap; }
.selection-count b, .repo code { color: var(--info); }
.service-list {
  min-width: 0;
  border: 1px solid var(--run-line);
  border-radius: 8px;
  background: var(--panel);
  overflow: hidden;
}
.service-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.35fr) minmax(0, 2.15fr);
  align-items: center;
  gap: 4px 16px;
  min-height: 42px;
  padding: 6px 15px;
  overflow-wrap: anywhere;
}
.service-row + .service-row { border-top: 1px solid var(--run-line); }
.service-head { min-height: 38px; background: color-mix(in srgb, var(--panel) 90%, var(--info)); }
.service-row .el-checkbox { height: auto; max-width: 100%; }
.service-row :deep(.el-checkbox__label) { font-size: 13px; overflow: hidden; text-overflow: ellipsis; color: var(--text-2); }
.service-name :deep(.el-checkbox:not(.is-disabled) .el-checkbox__label) { font-weight: 600; color: var(--text-1); }
.image-node { display: flex; align-items: center; gap: 7px; color: var(--text-1); }
.image-node .el-icon { color: var(--text-2); flex: none; font-size: 15px; }
.repo code { font: 600 13px ui-monospace, Consolas, monospace; }
@media (max-width: 740px) {
  .run-target .app-picker .el-select { flex: 1 1 calc(100% - 78px); min-width: 0; }
  .namespace { max-width: 100%; }
  .service-row { grid-template-columns: minmax(0, 1fr); }
  .service-head > span { display: none; }
  .service-row:not(.service-head) > :not(.service-name) { margin-left: 22px; max-width: calc(100% - 22px); }
}
</style>

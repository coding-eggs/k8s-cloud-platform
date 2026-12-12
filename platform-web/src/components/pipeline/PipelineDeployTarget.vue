<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { applicationApi, appServiceApi } from '@/api'
import type { ApplicationView, AppOverview, PipelineCanvasNode, PipelineConnection } from '@/types'
import { imageRepo } from './runParameters'

const props = defineProps<{
  node: PipelineCanvasNode
  tenantId?: string
  clusterId?: string
  namespace?: string
  connections: PipelineConnection[]
  appId?: string
  serviceKey?: string
  editing?: boolean
}>()
const emit = defineEmits<{
  change: [appId: string, serviceKey: string]
  valid: [valid: boolean]
}>()

const apps = ref<ApplicationView[]>([])
const overview = ref<AppOverview>()
const loadingApps = ref(false)
const loadingServices = ref(false)
const repository = computed(() => imageRepo(props.node, props.connections))
const selectedApp = computed(() => apps.value.find(app => app.id === props.appId))
const services = computed(() => overview.value?.services.filter(service =>
  repository.value && service.desired?.imageRepo === repository.value && !service.pending && !service.canary,
) ?? [])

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
  if (!repository.value) return '请检查镜像仓库连接和镜像名'
  if (loadingApps.value || loadingServices.value) return ''
  if (props.appId && !selectedApp.value) return '当前应用不可用，请重新选择'
  if (overview.value?.activeExecution && !props.editing) return '该应用正在发布，请稍后再试'
  if (props.serviceKey && !services.value.some(s => s.key === props.serviceKey)) return '当前服务不可用，请重新选择'
  return ''
})
watch(() => Boolean(!error.value && props.appId && props.serviceKey
  && services.value.some(s => s.key === props.serviceKey)), valid => emit('valid', valid), { immediate: true })
</script>

<template>
  <div class="deploy-target">
    <el-select :model-value="appId" filterable clearable placeholder="选择应用" aria-label="目标应用"
               :loading="loadingApps" :disabled="!repository || !clusterId || !namespace"
               no-data-text="同一命名空间内没有已发布的应用"
               @update:model-value="(id: string) => emit('change', id || '', '')">
      <el-option v-for="app in apps" :key="app.id" :value="app.id" :label="app.displayName || app.name" />
    </el-select>
    <el-select :model-value="serviceKey" filterable clearable placeholder="选择服务" aria-label="目标服务"
               :disabled="!selectedApp" :loading="loadingServices"
               no-data-text="该仓库没有可用的服务，请检查待发布改动或灰度状态"
               @update:model-value="(key: string) => emit('change', appId || '', key || '')">
      <el-option v-for="service in services" :key="service.key" :value="service.key" :label="service.key" />
    </el-select>
    <div v-if="error" class="note error">{{ error }}</div>
    <div v-else class="note">{{ namespace }} · {{ repository }}</div>
  </div>
</template>

<style scoped>
.deploy-target {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(180px, 100%), 1fr));
  gap: 8px;
}
.note {
  grid-column: 1 / -1;
  font-size: 12px;
  color: var(--text-3);
  overflow-wrap: anywhere;
}
.error { color: var(--danger); }
</style>

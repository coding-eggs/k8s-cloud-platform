<script setup lang="ts">
/**
 * 服务详情（设计 §8）：概览 / 配置 / Pod 与日志 / 监控。
 * 灰度中（线上快照带 canary 块）的服务配置锁定：灰度在应用页服务列表「管理灰度」里全量或回退。
 *
 * 配置页签改的是「期望配置」，不碰线上；保存带读到的 version（乐观锁）。
 * 冲突时不丢用户输入：提示条给两条路 —— 载入最新（丢弃我的修改）/ 保留我的修改并取最新版本。
 * Pod / 日志 / 监控复用资源域的 PodLogDialog、WorkloadLogsDialog、MetricsPanel，
 * 工作负载名按台账约定 `<slug>-<key>`。
 */
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { nodePortError } from '@/utils/businessResources'
import { ElMessage, ElMessageBox } from 'element-plus'
import { appReleaseApi, appServiceApi, applicationApi, podApi, serviceApi, workloadApi } from '@/api'
import { useNodeAddresses } from '@/composables/useNodeAddresses'
import { cleanExposure, gatewayAddress, gatewayPathProblem, gatewayStatus, isGatewayExpose } from '@/utils/appGateway'
import AppGatewayHttps from '@/components/app-release/AppGatewayHttps.vue'
import { FEATURE_LABELS, newServiceFlags } from '@/components/app-release/appFeatures'
import { useApplicationContext } from '@/composables/useApplicationContext'
import { useTenantApplicationId } from '@/router/tenantSwitch'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { podLabelSelector } from '@/utils/podSelector'
import { fmtAge, fmtDate, podPhaseType } from '@/utils/format'
import PageHeader from '@/components/PageHeader.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import StatusBadgeTip from '@/components/StatusBadgeTip.vue'
import EmptyState from '@/components/EmptyState.vue'
import PodLogDialog from '@/components/PodLogDialog.vue'
import WorkloadLogsDialog from '@/components/WorkloadLogsDialog.vue'
import MetricsPanel from '@/components/workload/MetricsPanel.vue'
import AppEnvEditor from '@/components/app-release/AppEnvEditor.vue'
import AppTagInput from '@/components/app-release/AppTagInput.vue'
import AppReleaseGuide from '@/components/app-release/AppReleaseGuide.vue'
import AppQuantityInput from '@/components/app-release/AppQuantityInput.vue'
import AppConfigFilesEditor from '@/components/app-release/AppConfigFilesEditor.vue'
import AppResourcesForm from '@/components/app-release/AppResourcesForm.vue'
import AppSchedulingForm from '@/components/app-release/AppSchedulingForm.vue'
import AppVolumesForm from '@/components/app-release/AppVolumesForm.vue'
import {
  cleanCommandLists, cleanConfigFiles, cleanScheduling, configFileProblems, dataMountOf,
  gpuCardsProblem, mountProblems, nodeSelectorProblems, tolerationProblems, volumeProblems,
} from '@/components/app-release/desiredFormUtil'
import AppServiceOtelForm from '@/components/app-release/AppServiceOtelForm.vue'
import AppServiceRuntimeRows from '@/components/app-release/AppServiceRuntimeRows.vue'
import { useClusterComponents } from '@/composables/useClusterComponents'
import { storageProblem, storageWarning, useResourceOptions } from '@/composables/useResourceOptions'
import { useResourceContext } from '@/stores/context'
import type { AppCopyItem, AppDependencyRow, AppServiceDesired, AppServiceRow, AppServiceState, AppSettings, ApplicationView, K8sPod, K8sService } from '@/types'
import type { WorkloadDetail } from '@/types/workload'

const route = useRoute()
const router = useRouter()
const { tenantId, ensure } = useApplicationContext()
const { state, setTenant, setCluster, setNamespace } = useResourceContext()
const perm = usePermission()
const canWrite = computed(() => perm.has(apiCodes.applicationWrite))

const appId = useTenantApplicationId(route, () => perm.currentTenant?.tenantId)
const key = computed(() => String(route.params.key ?? ''))

const app = ref<ApplicationView | null>(null)
const row = ref<AppServiceRow | null>(null)
const copyItems = ref<AppCopyItem[]>([])
const copySlots = computed(() => new Set(copyItems.value.flatMap(i => i.slotId ? [i.slotId] : [])))
const entryPending = computed(() => copyItems.value.some(i => i.kind === 'ENTRY_PORT'))
const pendingKeys = ref<string[]>([])
const allRows = ref<AppServiceRow[]>([])
/** 应用设置（期望值）：可观测页签据此说明本服务是否会被链路追踪 */
const appSettings = ref<AppSettings>({})
const deps = ref<AppDependencyRow[]>([])
const loading = ref(false)
const notFound = ref(false)

const STATE_META: Record<AppServiceState, { text: string; type: 'success' | 'warning' | 'danger' | 'info' | 'neutral' }> = {
  READY: { text: '运行正常', type: 'success' },
  PENDING: { text: '启动中', type: 'warning' },
  FAILED: { text: '异常', type: 'danger' },
  MISSING: { text: '线上缺失', type: 'danger' },
  UNKNOWN: { text: '状态未知', type: 'neutral' },
  NOT_RELEASED: { text: '未发布', type: 'info' },
}
const PENDING_TEXT: Record<string, string> = { ADDED: '新增，待发布', CHANGED: '有待发布改动', DELETED: '待删除' }

/** 孤儿服务（线上有、台账无行）：version 为 null，配置只读 */
const orphan = computed(() => !!row.value && row.value.version == null)
/** 待删除的服务后端拒绝修改；没有写权限同样只读 */
const pendingDelete = computed(() => row.value?.pending === 'DELETED')
/** 灰度中：后端拒绝修改 / 移除，前端同样锁住 */
const inCanary = computed(() => !!row.value?.canary)
const readonly = computed(() => orphan.value || pendingDelete.value || inCanary.value || !canWrite.value)
const workloadName = computed(() => (app.value ? `${app.value.slug}-${key.value}` : ''))

// ---------- 表单 ----------
const form = ref<AppServiceDesired>({ imageRepo: '', imageTag: '' })
const baseline = ref('')
/** 读到/保存后的期望配置原样副本：用来区分「原本就有的空串参数」和「用户新加了没填的空行」 */
let original: AppServiceDesired = { imageRepo: '', imageTag: '' }
const version = ref<number | null>(null)
/** 已保存的期望配置（响应式副本）：组件门禁只拦「从关到开」，保存里已开的始终可关 / 可保留 */
const saved = ref<AppServiceDesired | null>(null)
const { options: storageOptions } = useResourceOptions()
const storageIssue = computed(() => {
  const next = form.value, before = saved.value
  if (!next.port || !next.persistenceEnabled) return ''
  if (before?.port && before.persistenceEnabled && (before.storageClass?.trim() || '') === (next.storageClass?.trim() || '')) return ''
  return storageProblem(storageOptions, next.storageClass)
})

// ---------- 组件门禁（spec 2026-11-07 §2）：未探测 = 不可用 ----------
const comps = useClusterComponents(computed(() => app.value?.clusterId))
const GATED_CODES = ['hpa-resource-metrics', 'servicemonitor', 'otel-collection', 'otel-logs', 'routes']
const flagAvailable = computed<Record<string, boolean>>(() =>
  Object.fromEntries(GATED_CODES.map((c) => [c, comps.available(c)])))
const flagNotices = computed<Record<string, string>>(() =>
  Object.fromEntries(GATED_CODES.map((c) => [c, comps.notice(c)])))
const hpaLocked = computed(() =>
  !form.value.autoscalingEnabled && !saved.value?.autoscalingEnabled && !flagAvailable.value['hpa-resource-metrics'])
const metricsLocked = computed(() =>
  !form.value.metricsEnabled && !saved.value?.metricsEnabled && !flagAvailable.value.servicemonitor)
/** 已保存的协议可以保留；更换协议会创建新的网关配置。 */
function gatewayLocked(protocol: string): boolean {
  return !flagAvailable.value.routes && (!saved.value?.port || saved.value.expose !== protocol)
}
const featureIssue = computed(() => {
  const code = newServiceFlags(saved.value, form.value, appSettings.value).find(c => !comps.available(c))
  return code ? (FEATURE_LABELS[code] ?? code) + '：' + comps.unavailableReason(code) : ''
})

function clone<T>(v: T): T {
  return JSON.parse(JSON.stringify(v)) as T
}
function snapshotOf(): string {
  return JSON.stringify(buildDesired())
}
function fillForm(d: AppServiceDesired): void {
  original = clone(d)
  saved.value = clone(d)
  const c = clone(d)
  c.env = (c.env ?? []).map((e) => ({ ...e }))
  form.value = c
  baseline.value = snapshotOf()
}
const dirty = computed(() => !!row.value && snapshotOf() !== baseline.value)

/** 组装要提交的 desired：未识别的字段原样保留（后端白名单，不认的会拒绝，所以只带读到的）；空串不发 */
function buildDesired(): AppServiceDesired {
  const d: AppServiceDesired = clone(form.value)
  d.imageRepo = (d.imageRepo ?? '').trim()
  d.imageTag = (d.imageTag ?? '').trim()
  cleanCommandLists(d, original)
  // 调度与挂载：空行 / 空对象不提交，否则会变成待发布改动
  cleanScheduling(d)
  for (const k of Object.keys(d)) {
    const v = d[k]
    if (v === '' || v == null || (Array.isArray(v) && v.length === 0 && k !== 'env')) delete d[k]
  }
  d.env = (d.env ?? []).filter((e) => e.name || e.value || e.secretName).map((e) => {
    const o = { ...e }
    if (o.kind !== 'SECRET') { delete o.secretName; delete o.secretKey } else { delete o.value }
    return o
  })
  // 配置文件：路径去首尾空白；路径和内容都空的新行丢掉；没有文件就不带这个键（后端同样不存空列表）
  const files = cleanConfigFiles(form.value.configFiles)
  if (files.length) d.configFiles = files
  else delete d.configFiles
  cleanExposure(d)
  return d
}

/** 探针类型（缺省 http 不存；tcp 存 'tcp'）。用户手动选过就不再跟着暴露方式自动切 */
const probeTypeTouched = ref(false)
const probeTypeModel = computed<'http' | 'tcp'>({
  get: () => (form.value.probeType === 'tcp' ? 'tcp' : 'http'),
  set: (v) => {
    probeTypeTouched.value = true
    if (v === 'tcp') form.value.probeType = 'tcp'
    else delete form.value.probeType
  },
})

/** 对外暴露方式（表单里用 none 表示「不暴露」，保存时去掉） */
const exposeMode = computed<string>({
  get: () => (form.value.expose === 'nodeport' || isGatewayExpose(form.value.expose)
    ? form.value.expose as string : 'none'),
  set: (v) => {
    const wasTcp = form.value.expose === 'gateway-tcp'
    form.value.expose = v
    cleanExposure(form.value)
    if (!probeTypeTouched.value) {
      if (v === 'gateway-tcp') form.value.probeType = 'tcp'
      else if (wasTcp && v === 'gateway-https') delete form.value.probeType
    }
  },
})
watch(() => form.value.port, port => {
  if (!port) cleanExposure(form.value)
})
const gatewayError = computed(() => gatewayPathProblem(form.value))
const liveGatewayAddress = computed(() => gatewayAddress(row.value?.ingress, addr.defaultHost))
const liveGatewayStatus = computed(() => gatewayStatus(row.value?.ingress))
const nodePortModel = computed<number | undefined>({
  get: () => (typeof form.value.nodePort === 'number' ? form.value.nodePort : undefined),
  set: (v) => { if (v == null) delete form.value.nodePort; else form.value.nodePort = v },
})

// ---------- 配置文件（编辑与校验在 AppConfigFilesEditor / desiredFormUtil） ----------
const dataMount = computed(() => dataMountOf(form.value))
const filesInvalid = computed(() => configFileProblems(form.value.configFiles, dataMount.value).some(Boolean))
/** 调度 / 挂载的软校验（权威校验在后端）：这里带上行号，保存按钮旁边直接写出来 */
const schedulingMessages = computed(() => [
  ...nodeSelectorProblems(form.value).map((m) => m && `节点选择：${m}`),
  ...tolerationProblems(form.value).map((m, i) => m && `容忍第 ${i + 1} 行：${m}`),
].filter((m): m is string => !!m))
const volumeMessages = computed(() => [
  ...volumeProblems(form.value, perm.canManageRestrictedResources, copySlots.value).map((m, i) => m && `卷 ${form.value.volumes?.[i]?.name?.trim() || `#${i + 1}`}：${m}`),
  ...mountProblems(form.value).map((m, i) => m && `挂载点第 ${i + 1} 行：${m}`),
].filter((m): m is string => !!m))
const schedulingInvalid = computed(() => schedulingMessages.value.length > 0)
const volumesInvalid = computed(() => volumeMessages.value.length > 0)
/**
 * 保存被拦下的原因。以前只写在按钮的 title 里，悬停才看得到，
 * 用户会把「某个页签有半填的行」误当成「改了这边也保存不了」。第一条问题直接显示在按钮旁边。
 */
const saveBlockedReason = computed(() => {
  if (readonly.value) return '当前只读（灰度中 / 待删除 / 无写权限），配置不能保存'
  if (gatewayError.value) return gatewayError.value
  if (storageIssue.value) return storageIssue.value
  if (featureIssue.value) return featureIssue.value
  if (exposeMode.value === 'nodeport') {
    const error = nodePortError(nodePortModel.value, original.nodePort)
    if (error) return error
  }
  const gpuError = gpuCardsProblem(form.value)
  if (gpuError) return gpuError
  if (filesInvalid.value) return '配置文件有问题，见「配置文件」页签'
  if (schedulingMessages.value.length) return `调度：${schedulingMessages.value[0]}`
  if (volumeMessages.value.length) return `挂载：${volumeMessages.value[0]}`
  return ''
})
/** 被拦下是哪个页签的问题（红字可点击跳过去）；只读 / 没有改动时为空 */
const saveBlockedTab = computed<'basic' | 'resources' | 'files' | 'scheduling' | 'volumes' | null>(() => {
  if (readonly.value) return null
  if (gatewayError.value || (exposeMode.value === 'nodeport' && nodePortError(nodePortModel.value, original.nodePort))) return 'basic'
  if (gpuCardsProblem(form.value)) return 'resources'
  if (filesInvalid.value) return 'files'
  if (schedulingInvalid.value) return 'scheduling'
  if (volumesInvalid.value) return 'volumes'
  return null
})
function jumpToBlockedTab(): void {
  const t = saveBlockedTab.value
  if (t) cfgTab.value = t
}

async function load(opts: { keepForm?: boolean } = {}): Promise<void> {
  if (!appId.value || !key.value) return
  loading.value = true
  notFound.value = false
  const target = key.value
  const targetApp = appId.value
  try {
    const [a, o, copy] = await Promise.all([
      applicationApi.get(appId.value, tenantId.value),
      appServiceApi.overview(appId.value, tenantId.value),
      applicationApi.copyStatus(appId.value, tenantId.value).catch(() => null),
    ])
    if (target !== key.value || targetApp !== appId.value) return
    copyItems.value = copy?.items.filter(item => item.serviceKey === target) ?? []
    // 工作负载卷编辑器按共享资源上下文取候选，在呈现子表单前对齐目标。
    if (a.tenantId && state.tenantId !== a.tenantId) setTenant(a.tenantId)
    if (state.clusterId !== a.clusterId) setCluster(a.clusterId)
    if (state.namespace !== a.namespace) setNamespace(a.namespace)
    app.value = a
    allRows.value = o.services
    pendingKeys.value = o.pendingKeys
    deps.value = o.dependencies
    appSettings.value = o.settings?.settings ?? {}
    const r = o.services.find((s) => s.key === target) ?? null
    row.value = r
    if (!r) { notFound.value = true; return }
    if (opts.keepForm) {
      version.value = r.version
    } else {
      version.value = r.version
      fillForm(r.desired)
    }
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

// ---------- 保存 / 冲突 ----------
const saving = ref(false)
const conflict = ref(false)
const saveError = ref('')

async function save(confirmEntryPort = false): Promise<void> {
  if (version.value == null || !row.value || saving.value || saveBlockedReason.value) return
  saving.value = true
  saveError.value = ''
  try {
    const out = await appServiceApi.update({
      appId: appId.value,
      serviceKey: key.value,
      desired: buildDesired(),
      ...(confirmEntryPort ? { confirmEntryPort: true } : {}),
      version: version.value,
      tenantId: tenantId.value,
    })
    conflict.value = false
    ElMessage.success('已保存，发布后生效')
    fillForm(out.desired)
    version.value = out.version
    await load({ keepForm: true })
    baseline.value = snapshotOf()
  } catch (e) {
    const msg = e instanceof Error ? e.message : '保存失败'
    saveError.value = msg
    // 用户输入原样保留在表单里；冲突另给明确的两条路
    conflict.value = msg.includes('冲突')
  } finally {
    saving.value = false
  }
}
/** 他人改过：丢弃我的修改，载入最新 */
async function discardAndReload(): Promise<void> {
  conflict.value = false
  saveError.value = ''
  await load()
}
/** 他人改过：保留我的修改，只取最新版本号，再点保存即覆盖对方 */
async function keepMineWithLatest(): Promise<void> {
  conflict.value = false
  saveError.value = ''
  await load({ keepForm: true })
  ElMessage.info('已取得最新版本，你的修改仍在表单中；再次保存将覆盖对方的改动')
}
function resetForm(): void {
  if (row.value) fillForm(row.value.desired)
  conflict.value = false
  saveError.value = ''
}

// ---------- 导航 / 移除 ----------
function back(): void {
  router.push(`/applications/${appId.value}`)
}
async function remove(): Promise<void> {
  const r = row.value
  if (!r || r.version == null) return
  const published = r.state !== 'NOT_RELEASED'
  try {
    await ElMessageBox.confirm(
      published ? `移除服务「${r.key}」？标记待删除，下次发布时勾选后才从集群移除。` : `移除服务「${r.key}」？尚未发布，直接删除配置。`,
      '移除服务', { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' })
  } catch { return }
  try {
    await appServiceApi.remove({ appId: appId.value, serviceKey: r.key, version: r.version, tenantId: tenantId.value })
    // 接口不返回走了哪条路径（直接删行 / 标记待删除），文案对两种都成立
    ElMessage.success('已移除；若该服务已发布过，需在下次发布时勾选才会从集群删除')
    back()
  } catch {
    // 失败（多半是冲突）不能清掉表单里没保存的输入
    await load({ keepForm: true })
  }
}

// ---------- Pod 与日志 / 监控 ----------
const tab = ref('overview')
const cfgTab = ref('basic')
function readConfigSection() {
  const section = route.query.config
  if (typeof section === 'string' && ['basic', 'env', 'files', 'resources', 'scheduling', 'volumes', 'advanced', 'observability'].includes(section)) {
    tab.value = 'config'
    cfgTab.value = section
  }
}
watch(() => route.query.config, readConfigSection, { immediate: true })
const wl = ref<WorkloadDetail | null>(null)
const pods = ref<K8sPod[]>([])
const podLoading = ref(false)
const podError = ref(false)
const ctx = computed(() => ({
  tenantId: app.value?.tenantId || tenantId.value || '',
  clusterId: app.value?.clusterId ?? '',
  namespace: app.value?.namespace ?? '',
}))
const runtimeReady = computed(() => !!row.value && row.value.state !== 'NOT_RELEASED' && !!app.value)

/** 线上快照里本服务的期望配置与应用设置（概览三行只看它们：改了没发布的不算） */
const liveDesired = ref<AppServiceDesired | null>(null)
const liveSettings = ref<AppSettings | null>(null)
async function loadLiveDesired(): Promise<void> {
  const no = app.value?.liveReleaseNo
  if (!runtimeReady.value || no == null) { liveDesired.value = null; liveSettings.value = null; return }
  try {
    const r = await appReleaseApi.get(appId.value, no, tenantId.value ?? undefined)
    liveDesired.value = r?.snapshot?.services?.[key.value] ?? null
    liveSettings.value = r?.snapshot?.app ?? null
  } catch {
    liveDesired.value = null
    liveSettings.value = null
  }
}
watch([runtimeReady, () => app.value?.liveReleaseNo, key], () => { void loadLiveDesired() }, { immediate: true })

async function loadPods(): Promise<void> {
  if (!runtimeReady.value) return
  podLoading.value = true
  podError.value = false
  try {
    const d = await workloadApi.get(workloadName.value, ctx.value)
    if (!appId.value) return
    wl.value = d
    pods.value = (await podApi.list({ ...ctx.value, labelSelector: podLabelSelector(d.selector, workloadName.value) })) ?? []
  } catch {
    podError.value = true
  } finally {
    podLoading.value = false
  }
}
watch([tab, runtimeReady], ([t, ok]) => { if ((t === 'pods' || t === 'monitor') && ok && !wl.value) void loadPods() })

// ---------- 对外访问（读线上 Service：自动分配的 NodePort 只有集群知道） ----------
const liveSvc = ref<K8sService | null>(null)
const addr = useNodeAddresses()
async function loadLiveService(): Promise<void> {
  liveSvc.value = null
  if (!runtimeReady.value || (row.value?.kind !== 'SERVICE' && !row.value?.ingress)) return
  if (row.value?.ingress?.protocol !== 'HTTPS' || row.value.ingress.reason === 'PendingRelease') {
    void addr.load(ctx.value.clusterId || null)
  }
  try {
    liveSvc.value = await serviceApi.get(workloadName.value, ctx.value)
  } catch {
    // 读不到就不显示访问地址（拦截器已提示）
  }
}
const liveNodePort = computed(() => (liveSvc.value?.type === 'NodePort' ? liveSvc.value.ports?.[0]?.nodePort ?? null : null))
const nodePortUrl = computed(() => (liveNodePort.value && addr.defaultHost
  ? `http://${addr.defaultHost}:${liveNodePort.value}` : ''))
watch([runtimeReady, workloadName], ([ok]) => { if (ok) void loadLiveService(); else liveSvc.value = null }, { immediate: true })

const logVisible = ref(false)
const logPod = ref<K8sPod | null>(null)
const allLogsVisible = ref(false)
function openLogs(p: K8sPod): void { logPod.value = p; logVisible.value = true }
function readyCount(p: K8sPod): string {
  const cs = (p.containerDetails ?? []).filter((c) => !c.init)
  return `${cs.filter((c) => c.ready).length}/${cs.length}`
}
function openWorkloadPage(): void {
  if (!app.value) return
  // 资源页按顶栏命名空间取数：先把上下文对到应用所在的命名空间
  setNamespace(app.value.namespace)
  router.push(`/resources/workloads/detail?name=${encodeURIComponent(workloadName.value)}`)
}
function openPodPage(p: K8sPod): void {
  if (!app.value || !p.name) return
  setNamespace(app.value.namespace)
  router.push(`/resources/pods/detail?name=${encodeURIComponent(p.name)}&namespace=${encodeURIComponent(app.value.namespace)}`)
}

const otherServiceKeys = computed(() => allRows.value.filter((s) => s.kind === 'SERVICE' && s.key !== key.value).map((s) => s.key))
const envServiceKeys = computed(() => form.value.port ? [key.value, ...otherServiceKeys.value] : otherServiceKeys.value)

onMounted(async () => {
  await ensure()
  await load()
})
watch([key, appId], () => {
  if (!appId.value) {
    app.value = null
    row.value = null
  }
  wl.value = null
  pods.value = []
  copyItems.value = []
  tab.value = 'overview'
  readConfigSection()
  void load()
})
</script>

<template>
  <div class="app-svc" v-loading="loading && !row">
    <PageHeader :title="`服务 ${key}`" :description="app ? `${app.displayName || app.name} · ${app.namespace}` : undefined">
      <AppReleaseGuide />
      <el-button @click="back">返回应用</el-button>
      <el-button type="danger" plain :disabled="!row || readonly" @click="remove">移除服务</el-button>
    </PageHeader>

    <EmptyState v-if="notFound" title="服务不存在" description="它可能已被移除，或应用中没有这个名称。">
      <el-button @click="back">返回应用</el-button>
    </EmptyState>

    <el-tabs v-else-if="row && app" v-model="tab" class="app-svc__tabs">
      <!-- 概览 -->
      <el-tab-pane label="概览" name="overview">
        <section class="panel app-svc__card">
          <div class="app-svc__kv"><span class="k">状态</span>
            <StatusBadge :label="STATE_META[row.state]?.text ?? row.state" :type="STATE_META[row.state]?.type ?? 'neutral'" />
          </div>
          <div class="app-svc__kv"><span class="k">类型</span>{{ row.kind === 'SERVICE' ? '服务（有端口）' : '后台进程（无端口）' }}</div>
          <div class="app-svc__kv"><span class="k">期望镜像</span><code>{{ row.image }}</code></div>
          <div class="app-svc__kv"><span class="k">线上镜像</span><code v-if="row.liveImage">{{ row.liveImage }}</code><span v-else class="muted">未发布</span></div>
          <div class="app-svc__kv"><span class="k">副本数</span>{{ row.replicas ?? '—' }}
            <span v-if="liveDesired?.autoscalingEnabled" class="muted">（由 HPA 管理）</span>
          </div>
          <div class="app-svc__kv"><span class="k">待发布</span>
            <el-tag v-if="row.pending" type="warning" effect="light" size="small">{{ PENDING_TEXT[row.pending] }}</el-tag>
            <span v-else class="muted">无</span>
          </div>
          <div v-if="row.kind === 'SERVICE'" class="app-svc__kv"><span class="k">集群内地址</span>
            <code>{{ workloadName }}:{{ row.desired.port }}</code>
          </div>
          <div v-if="row.kind === 'SERVICE' || row.ingress" class="app-svc__kv"><span class="k">对外访问</span>
            <template v-if="row.ingress">
              <span>网关 {{ row.ingress.protocol }} 端口 <code>{{ row.ingress.port }}</code></span>
              <el-link v-if="liveGatewayAddress && (row.ingress.protocol === 'HTTP' || (runtimeReady && row.ingress.protocol === 'HTTPS' && liveGatewayStatus.type === 'success'))"
                       :href="liveGatewayAddress" target="_blank" rel="noopener noreferrer" type="primary" :underline="false"
                       class="app-svc__address">{{ liveGatewayAddress }}</el-link>
              <code v-else-if="liveGatewayAddress" class="app-svc__address">{{ liveGatewayAddress }}</code>
              <span v-else-if="row.ingress.protocol === 'HTTPS' && row.ingress.reason !== 'PendingRelease'" class="muted">等待平台返回访问域名</span>
              <span v-else-if="row.ingress.reason !== 'PendingRelease'">任一节点 IP:{{ row.ingress.port }}</span>
              <el-tag :type="liveGatewayStatus.type" effect="light" size="small">{{ liveGatewayStatus.text }}</el-tag>
              <span v-if="liveGatewayStatus.type === 'danger' && (row.ingress.reason || row.ingress.message)" class="muted">
                {{ row.ingress.reason }} {{ row.ingress.message }}
              </span>
            </template>
            <template v-if="liveNodePort && (!row.ingress || row.ingress.reason === 'PendingRelease')">
              <span>NodePort <code>{{ liveNodePort }}</code>（任一节点 IP:{{ liveNodePort }}）</span>
              <el-link v-if="nodePortUrl" :href="nodePortUrl" target="_blank" rel="noopener" type="primary" :underline="false">{{ nodePortUrl }}</el-link>
            </template>
            <span v-else-if="!row.ingress" class="muted">{{ runtimeReady ? '不对外暴露（仅集群内可访问）' : '未发布' }}</span>
          </div>
          <div class="app-svc__kv"><span class="k">工作负载</span>
            <code>{{ workloadName }}</code>
            <el-button v-if="runtimeReady" link type="primary" @click="openWorkloadPage">查看工作负载详情</el-button>
          </div>
          <AppServiceRuntimeRows v-if="runtimeReady" :live="liveDesired" :live-settings="liveSettings" :workload-name="workloadName" :ctx="ctx" />
          <el-alert v-if="orphan" class="app-svc__alert" type="warning" :closable="false" show-icon
                    title="线上有这个服务，但应用里已没有它的配置记录。配置不可编辑，可在发布时勾选删除。" />
        </section>
      </el-tab-pane>

      <!-- 配置 -->
      <el-tab-pane label="配置" name="config">
        <el-alert v-if="orphan" class="app-svc__alert" type="warning" :closable="false" show-icon
                  title="孤儿服务：配置来自线上快照，只读，不能保存。" />
        <el-alert v-else-if="pendingDelete" class="app-svc__alert" type="warning" :closable="false" show-icon
                  title="该服务已标记待删除，配置只读；下次发布勾选后会从集群移除。" />
        <el-alert v-else-if="inCanary" class="app-svc__alert" type="warning" :closable="false" show-icon
                  title="该服务灰度中，配置锁定：先在应用页服务列表「管理灰度」里全量或回退，再改配置。" />
        <el-alert v-else-if="!canWrite" class="app-svc__alert" type="info" :closable="false" show-icon
                  title="你没有应用写权限，配置只读。" />
        <el-alert v-if="conflict" class="app-svc__alert" type="error" :closable="false" show-icon
                  title="配置冲突：服务已被他人修改">
          <div>你的修改还在表单里，没有丢。可以载入最新版本（放弃你的修改），或保留你的修改并取得最新版本号后再次保存（会覆盖对方的改动）。</div>
          <div class="app-svc__conflict-actions">
            <el-button size="small" @click="discardAndReload">载入最新，放弃我的修改</el-button>
            <el-button size="small" type="primary" @click="keepMineWithLatest">保留我的修改，取最新版本</el-button>
          </div>
        </el-alert>
        <el-alert v-else-if="saveError" class="app-svc__alert" type="error" :closable="false" show-icon :title="saveError" />

        <el-tabs v-model="cfgTab" type="card" class="app-svc__cfg">
          <el-tab-pane label="基本" name="basic">
            <el-form label-width="110px" :disabled="readonly" @submit.prevent>
              <el-form-item label="镜像仓库" required><el-input v-model="form.imageRepo" placeholder="不含 tag" /></el-form-item>
              <el-form-item label="镜像 tag" required>
                <AppTagInput v-model="form.imageTag" :repo="form.imageRepo" pin-selection />
                <div v-if="row?.newTag && row.desired?.imageRepo === form.imageRepo && row.newTagRef !== form.imageTag" class="app-svc__newtag">
                  镜像仓库里有更晚推送的 tag「{{ row.newTag }}」
                  <el-link type="warning" :underline="false" :disabled="readonly || !row.newTagRef" @click="row.newTagRef && (form.imageTag = row.newTagRef)">{{ row.newTagRef ? '采用' : '仓库未提供摘要' }}</el-link>
                </div>
              </el-form-item>
              <el-form-item label="端口">
                <el-input-number v-model="form.port" :min="1" :max="65535" :controls="false" placeholder="留空" />
                <span class="app-svc__tip">填了端口就是服务，清空则变为后台进程</span>
              </el-form-item>
              <el-form-item v-if="form.port" label="对外暴露">
                <el-radio-group v-model="exposeMode">
                  <el-radio value="none">不暴露</el-radio>
                  <el-radio value="nodeport">NodePort</el-radio>
                  <el-tooltip :disabled="!flagNotices.routes" :content="flagNotices.routes" placement="top">
                    <span class="app-svc__radio-wrap">
                      <el-radio value="gateway-http" :disabled="gatewayLocked('gateway-http')">网关 HTTP</el-radio>
                      <el-radio value="gateway-https" :disabled="gatewayLocked('gateway-https')">网关 HTTPS</el-radio>
                      <el-radio value="gateway-tcp" :disabled="gatewayLocked('gateway-tcp')">网关 TCP</el-radio>
                    </span>
                  </el-tooltip>
                </el-radio-group>
                <span v-if="exposeMode === 'nodeport'" class="app-svc__tip">NodePort：每台节点都开放同一个端口，集群外用「节点 IP:端口」访问</span>
                <div v-else-if="isGatewayExpose(exposeMode)" class="app-svc__gateway-help">
                  <AppGatewayHttps v-if="exposeMode === 'gateway-https'" v-model="form.gatewayPathPrefix"
                                   :disabled="readonly" :problem="gatewayError" />
                  <template v-else-if="exposeMode === 'gateway-http'">通过网关以 HTTP 访问服务。如需网关提供证书并解密，请选择网关 HTTPS。</template>
                  <template v-else>网关直接转发 TCP 流量。使用 TLS 透传时由服务处理证书和解密。</template>
                </div>
              </el-form-item>
              <el-form-item v-if="form.port && isGatewayExpose(exposeMode)" label="对外端口">
                <span v-if="row?.ingress && isGatewayExpose(saved?.expose)">
                  <code>{{ row.ingress.port }}</code>（由平台从网关端口池分配，关闭网关暴露后回收）
                </span>
                <span v-else class="muted">{{ entryPending ? '确认目标入口后由平台分配' : '保存后由平台从网关端口池分配' }}</span>
              </el-form-item>
              <el-form-item v-if="form.port && exposeMode === 'nodeport'" label="NodePort 端口">
                <el-input-number v-model="nodePortModel" :min="1" :max="65535" :controls="false" placeholder="留空由平台分配" />
                <span class="app-svc__tip">新增或修改端口可选 30000～32767，留空由平台分配。已有端口可以原样保留。</span>
              </el-form-item>
              <el-form-item v-if="entryPending" label="目标入口">
                <el-button type="primary" plain :loading="saving" :disabled="!!saveBlockedReason" @click="save(true)">
                  保存配置并确认入口
                </el-button>
                <div class="app-svc__tip">网关端口自动分配。NodePort 可指定端口或留空自动分配。</div>
              </el-form-item>
              <el-form-item label="副本数">
                <el-input-number v-model="form.replicas" :min="0" :max="100" :disabled="readonly || !!form.autoscalingEnabled" />
                <span v-if="form.autoscalingEnabled" class="app-svc__tip">副本数由 HPA 在 {{ form.minReplicas ?? 1 }}–{{ form.maxReplicas ?? '?' }} 间调整（见「高级」）</span>
              </el-form-item>
            </el-form>
          </el-tab-pane>

          <el-tab-pane label="环境变量" name="env">
            <AppEnvEditor v-model="form.env" :dependencies="deps" :service-keys="envServiceKeys" :ctx="ctx" :disabled="readonly" />
          </el-tab-pane>

          <el-tab-pane name="files">
            <template #label>配置文件<i v-if="filesInvalid" class="app-svc__tab-dot" title="这个页签有没填完的内容">•</i></template>
            <AppConfigFilesEditor v-model="form.configFiles" :data-mount="dataMount" :dependencies="deps" :service-keys="otherServiceKeys" :disabled="readonly" />
          </el-tab-pane>

          <el-tab-pane label="资源与命令" name="resources">
            <el-form label-width="110px" :disabled="readonly" @submit.prevent>
              <AppResourcesForm :form="form" :disabled="readonly" :ctx="ctx" :live-spec-id="liveDesired?.gpuSpecId" />
            </el-form>
          </el-tab-pane>

          <el-tab-pane name="scheduling">
            <template #label>调度<i v-if="schedulingInvalid" class="app-svc__tab-dot" title="这个页签有没填完的内容">•</i></template>
            <AppSchedulingForm :form="form" :disabled="readonly" :cluster-id="app?.clusterId" />
          </el-tab-pane>

          <el-tab-pane name="volumes">
            <template #label>挂载<i v-if="volumesInvalid" class="app-svc__tab-dot" title="这个页签有没填完的内容">•</i></template>
            <AppVolumesForm :form="form" :ctx="ctx" :service-key="key" :disabled="readonly" />
          </el-tab-pane>

          <el-tab-pane label="高级" name="advanced">
            <el-form label-width="110px" :disabled="readonly" @submit.prevent>
              <el-form-item v-if="form.port" label="持久化"><el-switch v-model="form.persistenceEnabled" /></el-form-item>
              <template v-if="form.port && form.persistenceEnabled">
                <el-form-item label="存储大小"><AppQuantityInput v-model="form.storageSize" kind="storage" :disabled="readonly" placeholder="如 10" /></el-form-item>
                <el-form-item label="存储类">
                  <el-select v-model="form.storageClass" clearable filterable placeholder="留空使用默认">
                    <el-option v-for="name in storageOptions.storageClasses" :key="name" :value="name" :label="name"
                      :disabled="!!storageOptions.storageErrors[name]">{{ name }} {{ storageOptions.storageErrors[name] || storageOptions.storageWarnings[name] }}</el-option>
                  </el-select>
                  <span v-if="storageIssue" class="form-tip warn">{{ storageIssue }}</span>
                  <span v-else-if="storageWarning(storageOptions, form.storageClass)" class="form-tip warn" role="status">{{ storageWarning(storageOptions, form.storageClass) }}</span>
                </el-form-item>
                <el-form-item label="挂载路径"><el-input v-model="form.mountPath" placeholder="如 /data" /></el-form-item>
              </template>
              <el-form-item label="自动扩缩容">
                <el-tooltip :disabled="!hpaLocked" :content="flagNotices['hpa-resource-metrics']" placement="top">
                  <span><el-switch v-model="form.autoscalingEnabled" :disabled="hpaLocked" /></span>
                </el-tooltip>
                <span v-if="flagNotices['hpa-resource-metrics']" class="app-svc__tip warn">{{ flagNotices['hpa-resource-metrics'] }}</span>
              </el-form-item>
              <template v-if="form.autoscalingEnabled">
                <el-form-item label="最小副本"><el-input-number v-model="form.minReplicas" :min="1" /></el-form-item>
                <el-form-item label="最大副本"><el-input-number v-model="form.maxReplicas" :min="1" /></el-form-item>
                <el-form-item label="目标 CPU %"><el-input-number v-model="form.targetCpu" :min="1" :max="100" placeholder="默认 60" /></el-form-item>
                <el-form-item label="目标内存 %">
                  <el-input-number v-model="form.targetMemory" :min="1" :max="100" placeholder="不设" />
                  <span class="app-svc__tip">按内存请求的百分比；不填只按 CPU 扩缩。需设置内存请求</span>
                </el-form-item>
              </template>
              <!-- 后端缺省=开启（!FALSE.equals）：没写 probeEnabled 就是开；切换时一律写显式 true/false -->
              <el-form-item label="健康探针">
                <el-switch :model-value="form.probeEnabled !== false" @update:model-value="(v: string | number | boolean) => (form.probeEnabled = v === true)" />
              </el-form-item>
              <el-form-item v-if="form.probeEnabled !== false" label="探针类型">
                <el-radio-group v-model="probeTypeModel">
                  <el-radio value="http">HTTP</el-radio>
                  <el-radio value="tcp">TCP 端口</el-radio>
                </el-radio-group>
                <span class="app-svc__tip">HTTP 请求探针路径；TCP 只检查服务端口能否连上（非 HTTP 服务用）</span>
              </el-form-item>
              <el-form-item v-if="form.probeEnabled !== false && probeTypeModel === 'http'" label="探针路径"><el-input v-model="form.probePath" placeholder="默认 /，如 /healthz" /></el-form-item>
              <el-form-item label="暴露指标">
                <el-tooltip :disabled="!metricsLocked || !form.port" :content="flagNotices.servicemonitor" placement="top">
                  <span><el-switch v-model="form.metricsEnabled" :disabled="!!form.port && metricsLocked" /></span>
                </el-tooltip>
                <span v-if="form.port && flagNotices.servicemonitor" class="app-svc__tip warn">{{ flagNotices.servicemonitor }}</span>
              </el-form-item>
              <el-form-item v-if="form.metricsEnabled" label="指标路径"><el-input v-model="form.metricsPath" placeholder="如 /metrics" /></el-form-item>
            </el-form>
          </el-tab-pane>

          <el-tab-pane label="可观测" name="observability">
            <AppServiceOtelForm v-model="form.otel" :original="saved?.otel" :workload-name="workloadName"
                                :readonly="readonly" :available="flagAvailable" :notices="flagNotices"
                                :app-tracing="!!appSettings.tracing" />
          </el-tab-pane>
        </el-tabs>

        <div class="app-svc__save">
          <el-button type="primary" :loading="saving" :disabled="!dirty || !!saveBlockedReason"
                     :title="saveBlockedReason" @click="save()">保存</el-button>
          <el-button :disabled="readonly || !dirty" @click="resetForm">还原</el-button>
          <span v-if="saveBlockedReason" class="app-svc__save-why" :class="{ 'is-jump': !!saveBlockedTab }"
                :title="saveBlockedTab ? '点击跳到出问题的页签' : ''" @click="jumpToBlockedTab">{{ saveBlockedReason }}</span>
          <span v-else-if="!dirty" class="muted">没有改动（表单内容与已保存的一致）</span>
          <span v-else class="muted">保存只改期望配置，发布后才会生效到集群。</span>
        </div>
      </el-tab-pane>

      <!-- Pod 与日志 -->
      <el-tab-pane label="Pod 与日志" name="pods" lazy>
        <EmptyState v-if="!runtimeReady" title="尚未发布" description="服务发布后，这里显示它的 Pod 和日志。" />
        <EmptyState v-else-if="podError" title="读取失败" description="工作负载读取失败，可能线上还没有创建完成。">
          <el-button @click="loadPods">重试</el-button>
        </EmptyState>
        <template v-else>
          <div class="app-svc__bar">
            <el-button :loading="podLoading" @click="loadPods">刷新</el-button>
            <el-button :disabled="!pods.length" @click="allLogsVisible = true">聚合日志</el-button>
          </div>
          <el-table v-loading="podLoading" :data="pods" size="small" empty-text="当前没有 Pod">
            <el-table-column label="名称" min-width="300">
              <template #default="{ row: p }"><el-button link type="primary" @click="openPodPage(p)"><code>{{ p.name }}</code></el-button></template>
            </el-table-column>
            <el-table-column label="就绪" width="80"><template #default="{ row: p }">{{ readyCount(p) }}</template></el-table-column>
            <el-table-column label="状态" width="120">
              <template #default="{ row: p }"><StatusBadgeTip :label="p.phase ?? 'Unknown'" :type="podPhaseType(p.phase)" :reason="p.statusReason" /></template>
            </el-table-column>
            <el-table-column label="重启" width="70"><template #default="{ row: p }">{{ p.restarts ?? 0 }}</template></el-table-column>
            <el-table-column label="节点" min-width="120"><template #default="{ row: p }">{{ p.nodeName ?? '—' }}</template></el-table-column>
            <el-table-column label="存活" min-width="240">
              <template #default="{ row: p }">{{ fmtDate(p.creationTime) }}（{{ fmtAge(p.creationTime) }}）</template>
            </el-table-column>
            <el-table-column label="操作" width="90" fixed="right">
              <template #default="{ row: p }"><el-button link type="primary" @click="openLogs(p)">日志</el-button></template>
            </el-table-column>
          </el-table>
        </template>
      </el-tab-pane>

      <!-- 监控 -->
      <el-tab-pane label="监控" name="monitor" lazy>
        <EmptyState v-if="!runtimeReady" title="尚未发布" description="服务发布后才有监控数据。" />
        <MetricsPanel
          v-else-if="wl"
          dimension="workload"
          :name="wl.name"
          :kind="wl.kind"
          :tenant-id="ctx.tenantId"
          :cluster-id="ctx.clusterId"
          :namespace="ctx.namespace"
        />
        <EmptyState v-else-if="podError" title="读取失败" description="工作负载读取失败，无法取得监控。" />
        <div v-else class="muted">加载中…</div>
      </el-tab-pane>
    </el-tabs>

    <PodLogDialog v-if="app" v-model="logVisible" :pod="logPod" :tenant-id="ctx.tenantId" :cluster-id="ctx.clusterId" :namespace="ctx.namespace" />
    <WorkloadLogsDialog v-if="app" v-model="allLogsVisible" :pods="pods" :tenant-id="ctx.tenantId" :cluster-id="ctx.clusterId" :namespace="ctx.namespace" />
  </div>
</template>

<style scoped>
.muted { color: var(--text-3); font-size: 12.5px; }
.app-svc__tabs { margin: 0 10px; }
.app-svc__card { padding: 16px 18px; }
.app-svc__kv { display: flex; align-items: center; gap: 12px; padding: 6px 0; font-size: 13.5px; }
.app-svc__kv .k { width: 90px; flex-shrink: 0; color: var(--text-3); }
.app-svc__alert { margin-bottom: 12px; }
.app-svc__conflict-actions { margin-top: 8px; }
.app-svc__cfg { margin-top: 4px; }
.app-svc__tip { margin-left: 10px; color: var(--text-3); font-size: 12px; }
.app-svc__radio-wrap { display: inline-flex; flex-wrap: wrap; }
.app-svc__gateway-help { width: 100%; font-size: 12px; color: var(--text-3); line-height: 1.6; }
.app-svc__address { min-width: 0; overflow-wrap: anywhere; }
.app-svc__kv:has(.app-svc__address) { flex-wrap: wrap; }
.app-svc__radio-wrap .el-radio { margin-right: 30px; }
.app-svc__tip.warn { color: var(--el-color-warning); }
.app-svc__save { display: flex; align-items: center; gap: 10px; margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--el-border-color-lighter); }
.app-svc__save-why { font-size: 12.5px; color: var(--el-color-danger); }
.app-svc__save-why.is-jump { cursor: pointer; text-decoration: underline dotted; text-underline-offset: 3px; }
.app-svc__save-why.is-jump:hover { text-decoration: underline; }
.app-svc__tab-dot { margin-left: 3px; font-style: normal; color: var(--el-color-danger); }
.app-svc__bar { display: flex; gap: 8px; margin-bottom: 10px; }
.app-svc__newtag { width: 100%; font-size: 12px; color: var(--el-color-warning); margin-top: 4px; }
</style>

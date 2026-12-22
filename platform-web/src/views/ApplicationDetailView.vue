<script setup lang="ts">
import AdmissionFailure from '@/components/AdmissionFailure.vue'
/**
 * 应用页（设计 §8）：服务与依赖一览，待发布改动，发布入口。
 *
 * 数据只有一个来源：`/application/overview`（服务现读状态 + 期望配置 + 乐观锁版本）。
 * 待发布改动由后端比较「期望配置 vs 线上快照」得出，这里不另存草稿。
 * 发布对话框、进度面板、发布记录、回滚、拓扑在 components/app-release/。
 * 进度由 AppExecutionPanel 轮询 execution/active（只在执行进行中），每次轮询回调 load(true) 刷新服务状态。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { appReleaseApi, appServiceApi, applicationApi } from '@/api'
import { useApplicationContext } from '@/composables/useApplicationContext'
import { gatewayAddress, gatewayStatus } from '@/utils/appGateway'
import { useTenantApplicationId } from '@/router/tenantSwitch'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import PageHeader from '@/components/PageHeader.vue'
import StatusBadge from '@/components/StatusBadge.vue'
import EmptyState from '@/components/EmptyState.vue'
import AppReleaseDialog from '@/components/app-release/AppReleaseDialog.vue'
import AppRollbackDialog from '@/components/app-release/AppRollbackDialog.vue'
import AppExecutionPanel from '@/components/app-release/AppExecutionPanel.vue'
import AppReleaseHistory from '@/components/app-release/AppReleaseHistory.vue'
import AppMonitoringPanel from '@/components/app-release/AppMonitoringPanel.vue'
import AppReleaseTimeline from '@/components/app-release/AppReleaseTimeline.vue'
import AppEventsPanel from '@/components/app-release/AppEventsPanel.vue'
import AppDependencyDialog from '@/components/app-release/AppDependencyDialog.vue'
import AppDependencyDetail from '@/components/app-release/AppDependencyDetail.vue'
import AppTopology from '@/components/app-release/AppTopology.vue'
import AppReleaseGuide from '@/components/app-release/AppReleaseGuide.vue'
import AppSettingsPanel from '@/components/app-release/AppSettingsPanel.vue'
import AppCanaryDrawer from '@/components/app-release/AppCanaryDrawer.vue'
import AppCopyDialog from '@/components/app-release/AppCopyDialog.vue'
import AppCopyChecklist from '@/components/app-release/AppCopyChecklist.vue'
import { copyBlockedReason, copyConfigSection, pendingCopy } from '@/components/app-release/applicationCopy'
import { useResourceContext } from '@/stores/context'
import { INIT_STATUS, depStatus, ownershipText, usersOf } from '@/components/app-release/dependencyUtil'
import { imageTag, isL7, isRunning, tagLabel } from '@/components/app-release/releaseUtil'
import type { AppCopyItem, AppCopyStatus, AppDependencyRow, AppOverview, AppServiceRow, AppServiceState, ApplicationView } from '@/types'

const route = useRoute()
const router = useRouter()
const { tenantId, ensure } = useApplicationContext()
const perm = usePermission()
/** 写操作（添加/移除服务、发布）要 tenant:application:write；后端同样会拒，这里只是不让用户点注定失败的按钮 */
const canWrite = computed(() => perm.has(apiCodes.applicationWrite))

const appId = useTenantApplicationId(route, () => perm.currentTenant?.tenantId)
const app = ref<ApplicationView | null>(null)
const copyVisible = ref(false)
const hasUncertainCopy = ref(false)
const copyStatus = ref<AppCopyStatus>()
const copyStatusFailed = ref(false)
const settingsArea = ref<HTMLElement>()
const resourceContext = useResourceContext()
const overview = ref<AppOverview | null>(null)
const timelineNo = ref<number | null>(null)
const historyArea = ref<HTMLElement | null>(null)
const loading = ref(false)
const loadFailed = ref(false)

const STATE_META: Record<AppServiceState, { text: string; type: 'success' | 'warning' | 'danger' | 'info' | 'neutral' }> = {
  READY: { text: '运行正常', type: 'success' },
  PENDING: { text: '启动中', type: 'warning' },
  FAILED: { text: '异常', type: 'danger' },
  MISSING: { text: '线上缺失', type: 'danger' },
  UNKNOWN: { text: '状态未知', type: 'neutral' },
  NOT_RELEASED: { text: '未发布', type: 'info' },
}
const PENDING_META: Record<string, { text: string; type: 'success' | 'warning' | 'danger' }> = {
  ADDED: { text: '新增，待发布', type: 'success' },
  CHANGED: { text: '有待发布改动', type: 'warning' },
  DELETED: { text: '待删除', type: 'danger' },
}
const APP_STATUS: Record<string, { text: string; type: 'success' | 'warning' | 'danger' | 'info' | 'neutral' }> = {
  DRAFT: { text: '未发布', type: 'info' },
  DEPLOYING: { text: '发布中', type: 'warning' },
  READY: { text: '运行正常', type: 'success' },
  FAILED: { text: '发布失败', type: 'danger' },
  INTERRUPTED: { text: '已中断', type: 'danger' },
  OFFLINE: { text: '已下线', type: 'info' },
}

const editable = computed(() => canWrite.value)
const blockedReason = computed(() => (canWrite.value ? '' : '没有应用写权限'))

const pendingCount = computed(() => overview.value?.pendingKeys.length ?? 0)
const live = computed(() => overview.value?.liveReleaseNo ?? app.value?.liveReleaseNo ?? 0)
const statusMeta = computed(() => APP_STATUS[overview.value?.status ?? app.value?.status ?? ''] ?? { text: '未知', type: 'neutral' as const })
const active = computed(() => overview.value?.activeExecution ?? null)
const lastFailed = computed(() => {
  const e = overview.value?.lastExecution
  return e && !overview.value?.activeExecution && (e.status === 'FAILED' || e.status === 'INTERRUPTED') ? e : null
})
/** 进度面板展示：活动执行（含 INTERRUPTED）优先，否则是最近一次失败 */
const panelExecution = computed(() => active.value ?? lastFailed.value)
/** PENDING / RUNNING 在推进，不能再发布；INTERRUPTED 可以（新发布取代它） */
const publishing = computed(() => isRunning(active.value?.status))
const copyBlocked = computed(() => !overview.value ? '正在读取线上版本' :
  copyBlockedReason(canWrite.value && perm.has(apiCodes.applicationRead), overview.value.status,
    live.value, overview.value.services.some(s => !!s.canary), publishing.value))
const copyOpenBlocked = computed(() => hasUncertainCopy.value && canWrite.value && perm.has(apiCodes.applicationRead) ? '' : copyBlocked.value)

function enterCopiedApp(target: ApplicationView) {
  const tenant = target.tenantId ?? app.value?.tenantId ?? tenantId.value
  if (tenant && tenant !== tenantId.value) resourceContext.setTenant(tenant)
  resourceContext.setCluster(target.clusterId)
  resourceContext.setNamespace(target.namespace)
  void router.push(`/applications/${target.id}`)
}

function editCopyField(item: AppCopyItem) {
  if (!item.serviceKey || item.serviceKey === '@app') {
    settingsArea.value?.scrollIntoView({ block: 'start' })
    return
  }
  const section = copyConfigSection(item.path)
  void router.push({ path: `/applications/${appId.value}/services/${encodeURIComponent(item.serviceKey)}`, query: { config: section } })
}
const isOffline = computed(() => (overview.value?.status ?? app.value?.status) === 'OFFLINE')
/** 有线上发布且线上快照里有服务才能下线（已下线 / 从未发布的后端也会拒） */
const canOffline = computed(() => live.value > 0 && !isOffline.value
  && (overview.value?.services ?? []).some((s) => s.state !== 'NOT_RELEASED'))
const offlining = ref(false)

async function offlineApp(): Promise<void> {
  if (!app.value) return
  let note = ''
  try {
    const r = await ElMessageBox.prompt(
      `将删除应用「${app.value.displayName || app.value.name}」在集群里的全部工作负载、Service、配置等对象，服务立即停止。`
        + '持久化数据卷、服务配置和依赖的中间件都保留；之后重新发布即可上线。',
      '确认下线',
      { confirmButtonText: '下线', cancelButtonText: '取消', type: 'warning', inputPlaceholder: '下线说明（可选）',
        inputValidator: (v: string) => (v && v.length > 200 ? '说明最多 200 字' : true) },
    )
    note = (r as { value?: string }).value?.trim() ?? ''
  } catch {
    return
  }
  offlining.value = true
  try {
    await appReleaseApi.offline({ appId: appId.value, note: note || undefined, tenantId: tenantId.value })
    ElMessage.success('已开始下线')
    await afterExecutionChange()
  } catch {
    // 拦截器已提示
  } finally {
    offlining.value = false
  }
}

let loadNumber = 0
async function load(silent = false): Promise<void> {
  if (!appId.value) return
  if (!silent) loading.value = true
  loadFailed.value = false
  const target = appId.value
  const number = ++loadNumber
  try {
    const [a, o, status] = await Promise.all([
      applicationApi.get(target, tenantId.value),
      appServiceApi.overview(target, tenantId.value),
      applicationApi.copyStatus(target, tenantId.value).catch(() => null),
    ])
    if (target !== appId.value || number !== loadNumber) return
    app.value = a
    hasUncertainCopy.value = !!pendingCopy(a.id, a.tenantId ?? tenantId.value, sessionStorage)
    overview.value = o
    copyStatusFailed.value = !status
    if (status) copyStatus.value = status
  } catch {
    // 拦截器已提示；静默轮询失败不覆盖已有数据
    if (!silent && target === appId.value && number === loadNumber) loadFailed.value = true
  } finally {
    if (number === loadNumber) loading.value = false
  }
}

function goList(): void {
  router.push('/applications')
}
function openService(row: AppServiceRow): void {
  router.push(`/applications/${appId.value}/services/${encodeURIComponent(row.key)}`)
}
/** 服务行的 Pod 归因 → 事件页签，并只看这个服务 */
function openServiceEvents(key: string): void {
  eventsServiceKey.value = key
  bottomTab.value = 'events'
  void nextTick(() => historyArea.value?.scrollIntoView({ block: 'start' }))
}

// ---------- 入口灰度（不在灰度：开启灰度对话框；灰度中：管理抽屉） ----------
const canaryVisible = ref(false)
const canaryMode = ref<'start' | 'manage'>('start')
const canaryKey = ref<string | null>(null)
/** 每次 load 后取最新行，抽屉里的权重 / 状态跟着刷新 */
const canaryRow = computed(() => overview.value?.services.find((s) => s.key === canaryKey.value) ?? null)
/** 开启灰度不可用的原因（看列表上的信息先拦一层，后端以线上快照为准再校验）；空串 = 可开启 */
/** 线上应用设置为 L7 网格：集群内调用也能分流，没有网关暴露的服务也能灰度 */
const l7 = computed(() => isL7(overview.value?.settings?.live))
/** 灰度中的服务：应用设置里网格不能进出 L7 / 换 waypoint */
const canaryKeys = computed(() => (overview.value?.services ?? []).filter((s) => s.canary).map((s) => s.key))
function canaryStartBlocked(row: AppServiceRow): string {
  if (!canWrite.value) return '没有应用写权限'
  if (publishing.value) return '有进行中的执行，结束后再操作'
  if (row.state === 'NOT_RELEASED') return '服务尚未上线'
  if (row.desired?.port == null) return '后台进程没有端口，不能灰度'
  if (!l7.value && row.ingress?.reason === 'PendingRelease') return '请先发布网关 HTTPS，再开启入口灰度'
  if (!l7.value && !row.ingress) return '应用未开启 L7 网格（在应用设置里开启并选择 waypoint），且服务没有网关暴露'
  if (row.desired?.persistenceEnabled) return '有状态服务（开启了持久化）不能灰度'
  return ''
}
function openCanary(row: AppServiceRow): void {
  canaryKey.value = row.key
  canaryMode.value = row.canary ? 'manage' : 'start'
  canaryVisible.value = true
}

// ---------- 发布 / 回滚 ----------
const releaseVisible = ref(false)
const rollbackVisible = ref(false)
const rollbackTarget = ref<number | null>(null)
/** 递增 → 发布记录重新加载 */
const historyKey = ref(0)

function openRelease(): void {
  releaseVisible.value = true
}
function openRollback(releaseNo: number): void {
  rollbackTarget.value = releaseNo
  rollbackVisible.value = true
}
async function afterExecutionChange(): Promise<void> {
  await load(true)
  historyKey.value++
}
// 执行状态变了（结束 / 失败 / 中断）→ 发布记录跟着刷新；轮询期间状态不变就不重复拉
watch(() => `${overview.value?.lastExecution?.id ?? ''}:${active.value?.id ?? ''}:${panelExecution.value?.status ?? ''}`, (now, old) => {
  if (old !== undefined && now !== old) historyKey.value++
})

// ---------- 添加服务 ----------
const addVisible = ref(false)
const adding = ref(false)
const addError = ref('')
const addForm = ref({ key: '', imageRepo: '', imageTag: '', port: undefined as number | undefined, replicas: 1 })

const keyHint = computed(() => {
  const k = addForm.value.key
  if (!k) return ''
  if ((overview.value?.dependencies ?? []).some((d) => d.key === k)) return '名称已被依赖占用（依赖与服务共用一个命名空间）'
  if (!/^[a-z]([a-z0-9-]{0,18}[a-z0-9])?$/.test(k)) return '至多 20 位，小写字母、数字、连字符，字母开头，不以连字符结尾'
  if (/-(env|secret|headless|files)$/.test(k)) return '不能以 -env、-secret、-headless、-files 结尾（平台保留）'
  return ''
})
const canAdd = computed(() => !!addForm.value.key && !keyHint.value && !!addForm.value.imageRepo.trim() && !!addForm.value.imageTag.trim())

function openAdd(): void {
  addForm.value = { key: '', imageRepo: '', imageTag: '', port: undefined, replicas: 1 }
  addError.value = ''
  addVisible.value = true
}
async function submitAdd(): Promise<void> {
  if (!canAdd.value) return
  adding.value = true
  addError.value = ''
  const f = addForm.value
  try {
    await appServiceApi.create({
      appId: appId.value,
      serviceKey: f.key,
      desired: {
        imageRepo: f.imageRepo.trim(),
        imageTag: f.imageTag.trim(),
        ...(f.port ? { port: f.port } : {}),
        replicas: f.replicas,
        env: [],
      },
      tenantId: tenantId.value,
    })
    addVisible.value = false
    ElMessage.success('服务已添加，发布后生效')
    await load(true)
  } catch (e) {
    // 拦截器已弹 toast；对话框内再留一份，避免提示一闪而过
    addError.value = e instanceof Error ? e.message : '添加失败'
  } finally {
    adding.value = false
  }
}

async function removeService(row: AppServiceRow): Promise<void> {
  if (row.version == null) {
    ElMessage.warning('该服务线上存在但配置记录已缺失，请在发布时勾选删除')
    return
  }
  const published = row.state !== 'NOT_RELEASED'
  try {
    await ElMessageBox.confirm(
      published
        ? `移除服务「${row.key}」？它会被标记为待删除，下次发布时勾选后才真正从集群移除。`
        : `移除服务「${row.key}」？它还没有发布过，会直接删除配置。`,
      '移除服务',
      { type: 'warning', confirmButtonText: '移除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await appServiceApi.remove({ appId: appId.value, serviceKey: row.key, version: row.version, tenantId: tenantId.value })
    // 接口不返回走了哪条路径（直接删行 / 标记待删除），文案对两种都成立
    ElMessage.success('已移除；若该服务已发布过，需在下次发布时勾选才会从集群删除')
  } catch {
    // 冲突等错误拦截器已提示；刷新让用户看到最新版本
  }
  await load(true)
}

/** 网关端口的 listener 状态：已生效时列表里不再多挂一个标签，只在异常 / 未知时提示 */
function ingressState(row: AppServiceRow) {
  return gatewayStatus(row.ingress)
}

function httpsAddress(row: AppServiceRow): string {
  if (row.ingress?.protocol !== 'HTTPS' || row.state === 'NOT_RELEASED' || ingressState(row).type !== 'success') return ''
  return gatewayAddress(row.ingress)
}

function exposeTip(row: AppServiceRow): string {
  const ing = row.ingress
  if (!ing) return ''
  if (ing.reason === 'PendingRelease') return ing.message || ingressState(row).text
  const base = ing.protocol === 'HTTPS'
    ? (gatewayAddress(ing) || '等待平台返回访问域名') + ' · ' + ingressState(row).text
    : `集群外用「任一节点 IP:${ing.port}」访问（${ing.protocol}）`
  const why = `${ing.reason ?? ''} ${ing.message ?? ''}`.trim()
  return ingressState(row).type === 'danger' && why ? `${base}；${why}` : base
}

function tagCell(row: AppServiceRow): string {
  const want = tagLabel(imageTag(row.image))
  const cur = tagLabel(imageTag(row.liveImage))
  return cur && cur !== want ? `${cur} → ${want}` : want
}

function tagTooltip(row: AppServiceRow): string {
  const lines: string[] = []
  function add(label: string, image: string) {
    const digest = image.match(/@(sha256:[0-9a-f]{64})$/)?.[1]
    lines.push(`${label} ${tagLabel(imageTag(image))}：${digest ?? '未记录 SHA-256'}`)
  }
  if (row.liveImage) add('线上', row.liveImage)
  if (row.image && row.image !== row.liveImage && row.pending !== 'DELETED') add('期望', row.image)
  return lines.join('\n')
}

// ---------- 依赖 ----------
const depAddVisible = ref(false)
const copyDependency = ref<AppCopyItem>()
function openDependencyForm(item?: AppCopyItem) {
  copyDependency.value = item
  depAddVisible.value = true
}
const depDetailVisible = ref(false)
const depDetailKey = ref('')
const depDetail = computed<AppDependencyRow | null>(
  () => overview.value?.dependencies.find((d) => d.key === depDetailKey.value) ?? null,
)
/** 依赖名与服务名共用一个命名空间 */
const usedKeys = computed(() => [
  ...(overview.value?.dependencies ?? []).map((d) => d.key),
  ...(overview.value?.services ?? []).map((s) => s.key),
])
const usedInstanceIds = computed(() =>
  (overview.value?.dependencies ?? []).map((d) => d.instanceId).filter((i): i is string => !!i))

function openDepDetail(d: AppDependencyRow): void {
  depDetailKey.value = d.key
  depDetailVisible.value = true
}
function openDepByKey(key: string): void {
  const d = overview.value?.dependencies.find((x) => x.key === key)
  if (d) openDepDetail(d)
}
async function afterDepAdded(): Promise<void> {
  await load(true)
}
async function afterDepRemoved(): Promise<void> {
  await load(true)
}

// 实例创建中 / 初始化执行中：低频刷新概览，让状态走到终态（其它状态不轮询；抽屉关了表格也更新）
let depTimer: number | null = null
watch(
  () => (overview.value?.dependencies ?? []).some((d) => d.status === 'CREATING' || d.initStatus === 'RUNNING'),
  (creating) => {
    if (depTimer !== null) {
      window.clearInterval(depTimer)
      depTimer = null
    }
    if (creating) depTimer = window.setInterval(() => void load(true), 5000)
  },
)
onBeforeUnmount(() => {
  if (depTimer !== null) window.clearInterval(depTimer)
})

const bottomTab = ref('releases')
const primaryTab = ref('detail')
watch(() => route.query.releaseNo, no => {
  if (no) { primaryTab.value = 'detail'; bottomTab.value = 'releases' }
}, { immediate: true })
/** 服务行点「事件」时带给事件页签的服务筛选（组件自己也能改，双向绑定） */
const eventsServiceKey = ref('')

onMounted(async () => {
  await ensure()
  await load()
})
watch(appId, () => {
  timelineNo.value = null
  overview.value = null
  app.value = null
  copyVisible.value = false
  hasUncertainCopy.value = false
  copyStatus.value = undefined
  copyStatusFailed.value = false
  depAddVisible.value = false
  primaryTab.value = 'detail'
  void load()
})
</script>

<template>
  <div class="app-detail" v-loading="loading && !overview">
    <PageHeader :title="app?.displayName || app?.name || '应用'">
      <AppReleaseGuide />
      <el-button @click="goList">返回列表</el-button>
      <el-button :loading="loading" @click="load()">刷新</el-button>
      <el-tooltip :disabled="!copyOpenBlocked" :content="copyOpenBlocked" placement="bottom">
        <span><el-button :disabled="!!copyOpenBlocked" @click="copyVisible = true">复制应用</el-button></span>
      </el-tooltip>
      <el-button
        type="primary"
        :disabled="!overview || !editable || publishing"
        :title="blockedReason || (publishing ? '有进行中的发布，结束后才能再次发布' : '')"
        @click="openRelease"
      >
        发布{{ pendingCount ? ` · ${pendingCount} 项改动` : '' }}
      </el-button>
      <el-button
        v-if="canOffline"
        type="danger"
        plain
        :loading="offlining"
        :disabled="!editable || publishing"
        :title="blockedReason || (publishing ? '有进行中的发布，结束后才能下线' : '')"
        @click="offlineApp"
      >
        下线
      </el-button>
    </PageHeader>

    <EmptyState v-if="loadFailed" title="加载失败" description="应用不存在，或没有访问权限。">
      <el-button @click="load()">重试</el-button>
    </EmptyState>

    <template v-else-if="overview && app">
      <el-tabs v-model="primaryTab" aria-label="应用视图">
        <el-tab-pane label="应用详情" name="detail" />
        <el-tab-pane label="监控" name="monitor" />
      </el-tabs>
      <AppMonitoringPanel v-if="primaryTab === 'monitor'" :application="app" :overview="overview"
        :tenant-id="tenantId" @timeline="timelineNo = $event" @dependency="openDepByKey" @refresh-status="load(true)" />
      <template v-else>
      <div class="app-detail__meta">
        <StatusBadge :label="statusMeta.text" :type="statusMeta.type" />
        <span v-if="isOffline">已于 <b>#{{ live }}</b> 下线，重新发布即可上线</span>
        <span v-else>线上 <b>{{ live ? `#${live}` : '未发布' }}</b></span>
        <span class="muted">命名空间 {{ app.namespace }}</span>
        <span v-if="app.description" class="muted">{{ app.description }}</span>
      </div>

      <el-alert v-if="copyStatusFailed" title="复制来源与待办加载失败，请刷新重试" type="warning" :closable="false" />
      <AppCopyChecklist v-if="copyStatus?.sourceAppId" :key="app.id" :status="copyStatus" :app="app" :tenant-id="tenantId"
                        :editable="editable" @edit="editCopyField" @dependency="openDependencyForm" @saved="load(true)" />
      <AppExecutionPanel :scope="app"
        v-if="panelExecution"
        :app-id="appId"
        :tenant-id="tenantId"
        :execution="panelExecution"
        :services="overview.services"
        :live-no="live"
        :can-write="editable"
        @tick="load(true)"
        @changed="afterExecutionChange"
        @rollback="openRollback(live)"
      />

      <section class="panel app-detail__sec">
        <div class="app-detail__sec-head">
          <h3>服务</h3>
          <el-button type="primary" plain :disabled="!editable" :title="blockedReason" @click="openAdd">+ 添加服务</el-button>
        </div>
        <EmptyState v-if="!overview.services.length" title="还没有服务" description="添加一个服务：填镜像和端口，填了端口就是服务，不填就是后台进程。" />
        <el-table v-else :data="overview.services" size="default">
          <el-table-column label="名称" min-width="150">
            <template #default="{ row }">
              <el-link type="primary" @click="openService(row)">{{ row.key }}</el-link>
              <el-tag size="small" effect="plain" class="app-detail__kind">{{ row.kind === 'SERVICE' ? '服务' : '后台进程' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="镜像 tag" min-width="170">
            <template #default="{ row }">
              <el-tooltip :content="tagTooltip(row)" placement="top" popper-class="app-detail__tag-tip">
                <code tabindex="0">{{ tagCell(row) }}</code>
              </el-tooltip>
              <el-tooltip v-if="row.newTag && row.pending !== 'DELETED'" :content="row.newTagRef ? `${row.newTagRef}\n点「发布」可采用该版本` : '仓库未提供该版本的镜像摘要'" placement="top" popper-class="app-detail__tag-tip">
                <el-tag type="warning" size="small" effect="light" class="app-detail__newtag">● 有新版本 {{ row.newTag }}</el-tag>
              </el-tooltip>
            </template>
          </el-table-column>
          <el-table-column label="副本" width="80">
            <template #default="{ row }">{{ row.replicas ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="对外端口" min-width="170">
            <template #default="{ row }">
              <template v-if="row.ingress">
                <el-tooltip :content="exposeTip(row)" placement="top">
                  <span class="app-detail__expose">
                    <el-tag size="small" effect="plain">网关 {{ row.ingress.protocol }}</el-tag>
                    <code>{{ row.ingress.port }}</code>
                    <el-tag v-if="ingressState(row).type !== 'success'" size="small" :type="ingressState(row).type" effect="light">{{ ingressState(row).text }}</el-tag>
                  </span>
                </el-tooltip>
                <a v-if="httpsAddress(row)" :href="httpsAddress(row)" target="_blank" rel="noopener noreferrer"
                   class="app-detail__https" :title="httpsAddress(row)" @click.stop>{{ httpsAddress(row) }}</a>
              </template>
              <span v-if="row.nodePort && (!row.ingress || row.ingress.reason === 'PendingRelease')" class="app-detail__expose">
                <el-tag size="small" effect="plain">NodePort</el-tag>
                <code>{{ row.nodePort }}</code>
              </span>
              <span v-else-if="!row.ingress" class="muted">{{ row.kind === 'SERVICE' && row.state !== 'NOT_RELEASED' ? '仅集群内' : '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" min-width="220">
            <template #default="{ row }">
              <StatusBadge :label="STATE_META[row.state as AppServiceState]?.text ?? row.state" :type="STATE_META[row.state as AppServiceState]?.type ?? 'neutral'" />
              <el-tooltip v-if="row.canary" :content="`灰度版本 ${row.canary.image}，${row.canary.replicas} 副本`" placement="top">
                <el-tag size="small" type="primary" effect="light" class="app-detail__canary">灰度中 {{ row.canary.weight }}%</el-tag>
              </el-tooltip>
              <!-- 未就绪时给一条中文归因（调度失败 / 拉镜像失败 / 崩溃循环），点了跳到「事件」页签并只看这个服务 -->
              <el-tooltip
                v-if="row.podIssues?.length"
                :content="`${row.podIssues.join('；')}（点击查看该服务的事件）`"
                placement="top"
              >
                <span class="app-detail__issue" @click="openServiceEvents(row.key)">{{ row.podIssues[0] }}</span>
              </el-tooltip>
              <AdmissionFailure compact v-for="(issue, i) in row.podIssues" :key="i" :scope="app" :message="issue" :context="row.key" />
            </template>
          </el-table-column>
          <el-table-column label="待发布" min-width="140">
            <template #default="{ row }">
              <el-tag v-if="row.pending" :type="PENDING_META[row.pending]?.type" effect="light" size="small">
                {{ PENDING_META[row.pending]?.text }}
              </el-tag>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="200" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openService(row)">配置</el-button>
              <template v-if="row.kind === 'SERVICE'">
                <el-button v-if="row.canary" link type="primary" @click="openCanary(row)">管理灰度</el-button>
                <el-tooltip v-else :disabled="!canaryStartBlocked(row)" :content="canaryStartBlocked(row)" placement="top">
                  <span class="app-detail__op"><el-button link type="primary" :disabled="!!canaryStartBlocked(row)" @click="openCanary(row)">开启灰度</el-button></span>
                </el-tooltip>
              </template>
              <el-button link type="danger" :disabled="!editable || row.pending === 'DELETED' || !!row.canary" :title="row.canary ? '灰度中，先全量或回退' : ''" @click="removeService(row)">移除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </section>

      <section class="panel app-detail__sec">
        <div class="app-detail__sec-head">
          <h3>依赖</h3>
          <el-button type="primary" plain :disabled="!editable" :title="blockedReason" @click="openDependencyForm()">+ 添加依赖</el-button>
        </div>
        <EmptyState v-if="!overview.dependencies.length" title="暂无依赖" description="数据库、缓存等依赖在这里统一管理，服务通过 ${依赖名.host} 引用。" />
        <el-table v-else :data="overview.dependencies">
          <el-table-column label="名称" min-width="140">
            <template #default="{ row }"><el-link type="primary" @click="openDepDetail(row)">{{ row.key }}</el-link></template>
          </el-table-column>
          <el-table-column label="类型" width="100">
            <template #default="{ row }">{{ row.type === 'EXTERNAL' ? '外部连接' : '中间件' }}</template>
          </el-table-column>
          <el-table-column label="来源" width="120">
            <template #default="{ row }">{{ ownershipText(row) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="120">
            <template #default="{ row }"><StatusBadge :label="depStatus(row).text" :type="depStatus(row).type" /></template>
          </el-table-column>
          <el-table-column label="初始化" width="110">
            <template #default="{ row }">
              <StatusBadge v-if="row.initStatus" :label="INIT_STATUS[row.initStatus]?.text ?? row.initStatus" :type="INIT_STATUS[row.initStatus]?.type ?? 'neutral'" />
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="使用方" min-width="160">
            <template #default="{ row }">
              <template v-if="usersOf(overview.services, row.key).length">被 {{ usersOf(overview.services, row.key).join('、') }} 使用</template>
              <span v-else class="muted">暂无引用</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="80" fixed="right">
            <template #default="{ row }"><el-button link type="primary" @click="openDepDetail(row)">详情</el-button></template>
          </el-table-column>
        </el-table>
      </section>

      <section v-if="overview.settings" ref="settingsArea" class="panel app-detail__sec">
        <div class="app-detail__sec-head">
          <h3>应用设置</h3>
          <span class="muted">链路追踪与服务网格作用于全部服务</span>
        </div>
        <AppSettingsPanel :app-id="appId" :tenant-id="tenantId" :cluster-id="app?.clusterId" :namespace="app?.namespace"
                          :view="overview.settings" :editable="editable" :canary-keys="canaryKeys" @saved="load(true)" />
      </section>

      <div ref="historyArea">
      <el-tabs v-model="bottomTab" class="app-detail__tabs">
        <el-tab-pane label="发布记录" name="releases" lazy>
          <AppReleaseHistory
            :source-app="app"
            :app-id="appId"
            :tenant-id="tenantId"
            :live-no="live"
            :can-write="editable"
            :busy="publishing"
            :reload-key="historyKey"
            @rollback="openRollback"
            @timeline="timelineNo = $event"
          />
        </el-tab-pane>
        <el-tab-pane label="拓扑" name="topology" lazy>
          <AppTopology
            :app-id="appId"
            :services="overview.services"
            :dependencies="overview.dependencies"
            @open-dependency="openDepByKey"
          />
        </el-tab-pane>
        <el-tab-pane label="事件" name="events" lazy>
          <AppEventsPanel :scope="app"
            v-model:service-key="eventsServiceKey"
            :app-id="appId"
            :tenant-id="tenantId"
            :services="overview.services"
          />
        </el-tab-pane>
      </el-tabs>
      </div>
      </template>
      <AppReleaseTimeline v-if="timelineNo !== null" :key="app.id + ':' + timelineNo"
        :application="app" :release-no="timelineNo" :tenant-id="tenantId" @close="timelineNo = null" />
    </template>

    <AppReleaseDialog :scope="app"
      v-model="releaseVisible"
      :app-id="appId"
      :tenant-id="tenantId"
      :services="overview?.services ?? []"
      :pending-keys="overview?.pendingKeys ?? []"
      @published="afterExecutionChange"
    />
    <AppRollbackDialog
      v-model="rollbackVisible"
      :app-id="appId"
      :tenant-id="tenantId"
      :cluster-id="app?.clusterId"
      :target-no="rollbackTarget"
      :live-no="live || null"
      @rolled-back="afterExecutionChange"
    />
    <AppCanaryDrawer
      v-if="app"
      v-model="canaryVisible"
      :mode="canaryMode"
      :app="app"
      :tenant-id="tenantId"
      :row="canaryRow"
      :services="overview?.services ?? []"
      :dependencies="overview?.dependencies ?? []"
      :live-no="live"
      :can-write="canWrite"
      :busy="publishing"
      :l7="l7"
      @changed="afterExecutionChange"
    />

    <AppCopyDialog v-if="app" :key="app.id" v-model="copyVisible" :source="app" :live="live" :blocked="copyBlocked"
                   :tenant-id="tenantId" @refresh="load(true)" @open-app="enterCopiedApp" />
    <AppDependencyDialog
      v-if="app"
      v-model="depAddVisible"
      :copy-item="copyDependency"
      :app-id="appId"
      :tenant-id="app.tenantId ?? tenantId"
      :cluster-id="app.clusterId"
      :namespace="app.namespace"
      :used-keys="usedKeys"
      :used-instance-ids="usedInstanceIds"
      @added="afterDepAdded"
    />
    <AppDependencyDetail
      v-model="depDetailVisible"
      :cluster-id="app?.clusterId ?? ''"
      :namespace="app?.namespace ?? ''"
      :dep="depDetail"
      :services="overview?.services ?? []"
      :app-id="appId"
      :tenant-id="tenantId"
      :can-write="editable"
      @refresh="load(true)"
      @removed="afterDepRemoved"
    />

    <el-dialog v-model="addVisible" title="添加服务" width="520px" class="app-svc-dlg" destroy-on-close>
      <el-form label-width="90px" @submit.prevent>
        <el-form-item label="名称" required>
          <el-input v-model="addForm.key" placeholder="如 api（创建后不可改，决定资源名）" maxlength="20" />
          <div v-if="keyHint" class="app-svc-dlg__err">{{ keyHint }}</div>
        </el-form-item>
        <el-form-item label="镜像仓库" required>
          <el-input v-model="addForm.imageRepo" placeholder="不含 tag，如 harbor.example.com/t-demo/api" />
        </el-form-item>
        <el-form-item label="镜像 tag" required>
          <el-input v-model="addForm.imageTag" placeholder="如 1.4.2" />
        </el-form-item>
        <el-form-item label="端口">
          <el-input-number v-model="addForm.port" :min="1" :max="65535" :controls="false" placeholder="留空" />
          <span class="app-svc-dlg__tip">填了端口就是服务，不填就是后台进程</span>
        </el-form-item>
        <el-form-item label="副本数">
          <el-input-number v-model="addForm.replicas" :min="0" :max="100" />
        </el-form-item>
        <el-alert v-if="addError" type="error" :closable="false" show-icon :title="addError" />
      </el-form>
      <template #footer>
        <el-button @click="addVisible = false">取消</el-button>
        <el-button type="primary" :loading="adding" :disabled="!canAdd" @click="submitAdd">添加</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.muted { color: var(--text-3); }
.app-detail__meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 16px;
  margin: 0 10px 12px;
  font-size: 13px;
}
.app-detail__banner { margin-bottom: 12px; }
.app-detail__sec { padding: 18px var(--section-inset); margin-bottom: var(--section-gap); }
.app-detail__sec-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 14px;
}
.app-detail__sec-head h3 { margin: 0; font-size: 16px; font-weight: 600; }
.app-detail__kind { margin-left: 8px; }
.app-detail__newtag { margin-left: 8px; }
.app-detail__expose { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.app-detail__https { display: block; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: var(--el-color-primary); }
.app-detail__tabs { margin: 0 4px; }
</style>

<style>
.app-detail__tag-tip { max-width: min(80vw, 76ch); white-space: pre-line; overflow-wrap: anywhere; }
/* el-dialog 内部节点没有 data-v-*，scoped 打不到；唯一前缀 app-svc-dlg */
.app-svc-dlg .app-svc-dlg__err { color: var(--el-color-danger); font-size: 12px; }
.app-svc-dlg .app-svc-dlg__tip { margin-left: 10px; color: var(--el-text-color-secondary); font-size: 12px; }
.app-detail__canary { margin-left: 6px; }
/* 状态列里的 Pod 归因：一行省略号，点了跳事件页签 */
.app-detail__issue {
  display: block; margin-top: 4px; max-width: 100%;
  font-size: 12px; color: var(--el-color-danger); cursor: pointer;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.app-detail__issue:hover { text-decoration: underline; }
.app-detail__op { display: inline-flex; margin: 0 12px; }
</style>

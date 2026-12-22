<script setup lang="ts">
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { isManaged, managedReason } from '@/utils/managedResource'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh, MoreFilled } from '@element-plus/icons-vue'
import { useRoute, useRouter } from 'vue-router'
import { workloadApi, podApi } from '@/api'
import type { K8sPod, PodContainerDetail } from '@/types'
import type { WorkloadDetail, Affinity, Toleration, VolumeDef, PvcTemplate } from '@/types/workload'
import { LABEL_DATAPLANE_MODE, LABEL_USE_WAYPOINT } from '@/utils/waypoint'
import { useResourceContext } from '@/stores/context'
import { useClusterComponents } from '@/composables/useClusterComponents'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadgeTip from '@/components/StatusBadgeTip.vue'
import KvTags from '@/components/KvTags.vue'
import ObjectDiagnosticsPanel from '@/components/workload/ObjectDiagnosticsPanel.vue'
import MetricsPanel from '@/components/workload/MetricsPanel.vue'
import PodTerminal from '@/components/PodTerminal.vue'
import PodLogDialog from '@/components/PodLogDialog.vue'
import WorkloadLogsDialog from '@/components/WorkloadLogsDialog.vue'
import WorkloadObservabilityDialog from '@/components/workload/WorkloadObservabilityDialog.vue'
import { fmtAge, fmtDate, podPhaseType, workloadStatus } from '@/utils/format'
import { podLabelSelector } from '@/utils/podSelector'
import { sumCpuCores, sumMemBytes } from '@/utils/metrics'
import { formatBytes } from '@/utils/quantity'
import FieldHelp from "@/components/workload/FieldHelp.vue";
import YamlBlock from '@/components/YamlBlock.vue'
import ManagedOwnerTag from '@/components/ManagedOwnerTag.vue'

import WorkloadScaleDialog from '@/components/workload/WorkloadScaleDialog.vue'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'

const perm = usePermission()
const scaleDialog = ref<InstanceType<typeof WorkloadScaleDialog> | null>(null)
const route = useRoute()
const router = useRouter()
const { state, ready, currentTenant, currentCluster, load } = useResourceContext()

const name = computed(() => (route.query.name as string) || '')

const ctxParams = computed(() => ({
  tenantId: state.tenantId!,
  clusterId: state.clusterId!,
  namespace: state.namespace!,
}))

/** 组件旗标：`otel-logs` 决定工作负载日志开关能不能打开（采集栈没开应用日志时禁掉） */
const components = useClusterComponents(computed(() => state.clusterId ?? null))
/**
 * 2026-11-07 口径：未探测 = 不可用（只有旗标明确 available 才允许开启，后端同一判据硬拦）。
 * 不可用时入口仍可打开 —— 已开启的追踪/日志要能关掉；弹窗里只锁「从关到开」。
 */
const otelLogsAvailable = computed(() => components.available('otel-logs'))
const otelLogsReason = computed(() => components.unavailableReason('otel-logs'))
/** 集群是否启用「工作负载可观测」（OTel 采集栈健康） */
const otelAvailable = computed(() => components.available('otel-collection'))
const otelReason = computed(() => components.unavailableReason('otel-collection'))

const detail = ref<WorkloadDetail | null>(null)
const ambiguousName = ref(false)
const pods = ref<K8sPod[]>([])
const loading = ref(false)
const loadError = ref(false)
/** 监控面板引用：全局刷新时联动重取指标 */
const metricsRef = ref<InstanceType<typeof MetricsPanel> | null>(null)

let refreshId = 0
async function refresh(): Promise<void> {
  const id = ++refreshId
  if (!ready.value || !name.value) return
  const params = { ...ctxParams.value }
  const target = name.value
  loading.value = true
  loadError.value = false
  try {
    let result = await workloadApi.get(target, params)
    if (id !== refreshId) return
    const kind = String(route.query.kind ?? '').toLowerCase()
    const ambiguous = !!kind && kind !== 'workload' && result.kind?.toLowerCase() !== kind
    if (ambiguous) {
      const candidates = await workloadApi.list({ ...params, fieldSelector: 'metadata.name=' + target })
      if (id !== refreshId) return
      const match = candidates.find(item => item.name === target && item.kind?.toLowerCase() === kind)
      if (!match) throw new Error('工作负载已不存在')
      result = match
    }
    ambiguousName.value = ambiguous
    detail.value = result
    const items = await podApi.list({ ...params, labelSelector: podLabelSelector(result.selector, target) })
    if (id === refreshId) pods.value = items ?? []
  } catch {
    if (id === refreshId) loadError.value = true
  } finally {
    if (id === refreshId) loading.value = false
  }
}

/**
 * 返回：本页入口不止一个（工作负载列表 / 中间件详情的「所属工作负载」跳转），
 * 硬编码回列表会把从中间件详情来的人送错地方 —— 有站内上一页就原路返回，
 * 直接打开（新标签页、无历史）时回工作负载列表。
 */
function goBack(): void {
  if (window.history.state?.back) router.back()
  else router.push('/resources/workloads')
}

/** 全局刷新：工作负载 + Pod 列表 + 监控指标一起重取（顶栏按钮 / 自动刷新用）。
 * 上下文/名称切换仍走 refresh()，指标由 MetricsPanel 自身的 prop watch 触发，避免重复请求。 */
async function refreshAll(): Promise<void> {
  await refresh()
  metricsRef.value?.refresh()
}
function goEditor(): void {
  if (isOpManaged.value) {
    ElMessage.warning(detail.value && isManaged(detail.value) ? managedReason(detail.value) : '该工作负载由 Operator 管理，不可编辑')
    return
  }
  if (name.value) router.push(`/resources/workloads/editor?name=${encodeURIComponent(name.value)}`)
}
function goPod(podName: string): void {
  router.push(`/resources/pods/detail?name=${encodeURIComponent(podName)}`)
}

/** 暂停/恢复更新（仅 Deployment）：翻转当前 paused，走独立端点 */
async function togglePause(): Promise<void> {
  const d = detail.value
  if (!d || d.kind !== 'deployment') return
  try {
    await workloadApi.pause(d.name, ctxParams.value, !d.paused)
    ElMessage.success(d.paused ? '已恢复更新' : '已暂停更新')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

/** 查看绑定的 Service 详情（跳 Service 列表并自动打开对应抽屉） */
function goService(name: string): void {
  router.push(`/resources/services?open=${encodeURIComponent(name)}`)
}

// ---------- Pod 操作：日志 / Exec / Yaml / 删除（复用 PodView 的交互模式）----------
// 删除（由控制器重建）
async function onDeletePod(row: K8sPod): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除 Pod「${row.name}」？若属于工作负载，控制器会自动重建新 Pod。`,
      '提示',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await podApi.delete(row.name, ctxParams.value)
    ElMessage.success('已删除')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// Yaml（只读）
const yamlVisible = ref(false)
const yamlPod = ref<K8sPod | null>(null)
const yamlText = ref('')
async function openYaml(row: K8sPod): Promise<void> {
  yamlPod.value = row
  yamlText.value = ''
  yamlVisible.value = true
  try {
    yamlText.value = await podApi.getYaml(row.name, ctxParams.value)
  } catch {
    /* 拦截器已提示 */
  }
}

// 日志（PodLogDialog：恒跟随 + 底部自动滚动 + 全屏）
const logVisible = ref(false)
const logPod = ref<K8sPod | null>(null)
/** 工作负载级日志（勾选若干 Pod → 一条带前缀的流）：入口在 Pod 列表头上 */
const workloadLogsVisible = ref(false)

// OTel 可观测接入（批次一）：语言 + 追踪/日志开关，写 pod template 的注入注解
const observabilityVisible = ref(false)
const observabilityContainers = computed(() =>
  (detail.value?.podTemplate?.spec?.containers ?? []).map((c) => c.name))
/** 已接入文件日志时，应用容器上平台卷的挂载目录（弹窗回填用） */
const observabilityLogDirectory = computed(() => {
  for (const c of detail.value?.podTemplate?.spec?.containers ?? []) {
    const m = (c.volumeMounts ?? []).find((x) => x.name === 'platform-otel-logs')
    if (m?.mountPath) return m.mountPath
  }
  return undefined
})
/** 主容器上的工作负载级采样率（OTEL_TRACES_SAMPLER_ARG，如 "0.1"）；弹窗回填用 */
const observabilitySamplerArg = computed(() => {
  const container = detail.value?.podTemplate?.spec?.containers?.[0]
  const env = (container?.envs ?? []).find((e) => e.name === 'OTEL_TRACES_SAMPLER_ARG')
  return env?.value ?? undefined
})

function openLogs(row: K8sPod): void {
  logPod.value = row
  logVisible.value = true
}

// Exec（xterm 完整终端，WS 经 platform-api 中继）
const execVisible = ref(false)
const execPod = ref<K8sPod | null>(null)
const execContainer = ref('')

function openExec(row: K8sPod): void {
  execPod.value = row
  execContainer.value = (row.containers ?? [])[0] ?? ''
  execVisible.value = true
}

// Pod 操作下拉：日志 / Exec / Yaml / 删除
function onPodCommand(cmd: string, row: K8sPod): void {
  switch (cmd) {
    case 'logs': openLogs(row); break
    case 'exec': openExec(row); break
    case 'yaml': openYaml(row); break
    case 'delete': onDeletePod(row); break
  }
}

// ---------- 自动刷新 ----------
/** 0 = 不刷新；其余为毫秒间隔 */
const REFRESH_OPTIONS: { label: string; value: number }[] = [
  { label: '不刷新', value: 0 },
  { label: '10s', value: 10_000 },
  { label: '20s', value: 20_000 },
  { label: '60s', value: 60_000 },
]
const autoRefresh = ref<number>(0)
let timer: number | null = null

function stopAutoRefresh(): void {
  if (timer != null) { window.clearInterval(timer); timer = null }
}
function scheduleAutoRefresh(): void {
  stopAutoRefresh()
  if (autoRefresh.value > 0) {
    // 上一次还没回来就跳过这一拍，避免请求堆积
    timer = window.setInterval(() => { if (!loading.value) void refreshAll() }, autoRefresh.value)
  }
}
watch(autoRefresh, scheduleAutoRefresh)
onBeforeUnmount(stopAutoRefresh)

// ---------- 左侧：基本信息派生 ----------
const kindLabel = computed(() => {
  switch (detail.value?.kind) {
    case 'deployment': return 'Deployment'
    case 'statefulset': return 'StatefulSet'
    case 'daemonset': return 'DaemonSet'
    default: return detail.value?.kind ?? '—'
  }
})
const status = computed(() => workloadStatus(detail.value?.kind, detail.value?.replicas, detail.value?.readyReplicas,
  detail.value?.statusReason))

/** 服务网格两个保留 label（pod template 上；缺省 = 跟随命名空间，不是"未纳入"） */
const meshDataplaneMode = computed(() => detail.value?.podTemplate?.labels?.[LABEL_DATAPLANE_MODE] ?? '')
const meshUseWaypoint = computed(() => detail.value?.podTemplate?.labels?.[LABEL_USE_WAYPOINT] ?? '')
const replicasText = computed(() => {
  const d = detail.value
  if (!d) return '—'
  if (d.kind === 'daemonset') return d.readyReplicas != null ? `${d.readyReplicas} 就绪` : '—'
  return `${d.readyReplicas ?? 0}/${d.replicas ?? 0}`
})
const serviceAccount = computed(() => detail.value?.podTemplate?.spec?.serviceAccountName || 'default')

/** 是否由 Operator/控制器/平台托管（ownerReferences 非空，或 managedBy 非空）→ 禁用编辑并展示管理方 */
const isOpManaged = computed(() =>
  (detail.value?.ownerReferences?.length ?? 0) > 0 || isManaged(detail.value))

// ---------- 监控指标配额（CPU/内存 % 切换用；指标是全体 pod 的 sum，故 limit = 单 pod × 副本数）----------
const metricContainers = computed(() => detail.value?.podTemplate?.spec?.containers ?? [])
const replicaFactor = computed(() => {
  const d = detail.value
  if (!d) return 1
  // daemonset 无 replicas 语义 → 退到 readyReplicas；其余用 replicas（缺失再退 readyReplicas）
  const r = d.kind === 'daemonset' ? (d.readyReplicas ?? 1) : (d.replicas ?? d.readyReplicas ?? 1)
  return r > 0 ? r : 1
})
const cpuLimit = computed(() => {
  const per = sumCpuCores(metricContainers.value)
  return per == null ? null : per * replicaFactor.value
})
const memoryLimit = computed(() => {
  const per = sumMemBytes(metricContainers.value)
  return per == null ? null : per * replicaFactor.value
})

// ---------- 中间：Pod 副本列表派生 ----------
function podImages(pod: K8sPod): string[] {
  return (pod.containerDetails ?? []).filter((c) => !c.init).map((c) => c.image).filter(Boolean) as string[]
}
function readyCount(pod: K8sPod): string {
  const cs = (pod.containerDetails ?? []).filter((c) => !c.init)
  return `${cs.filter((c) => c.ready).length}/${cs.length}`
}

// ---------- 右侧：更新策略 / 调度策略 / 存储 ----------
interface KV { label: string; value: string }
const strategyRows = computed<KV[]>(() => {
  const d = detail.value
  const s = d?.strategy
  if (!s || !s.type) return []
  const rows: KV[] = [{ label: '类型', value: s.type }]
  const ru = s.rollingUpdate
  if (ru) {
    // maxSurge：Deployment / DaemonSet（StatefulSet 不支持）
    if (d?.kind !== 'statefulset' && ru.maxSurge != null) rows.push({ label: 'maxSurge', value: ru.maxSurge })
    // maxUnavailable：Deployment / StatefulSet / DaemonSet
    if (ru.maxUnavailable != null) rows.push({ label: 'maxUnavailable', value: ru.maxUnavailable })
    // partition：StatefulSet（/ DaemonSet）
    if (d?.kind === 'statefulset' && ru.partition != null) rows.push({ label: 'partition', value: String(ru.partition) })
  }
  return rows
})

const nodeSelector = computed<Record<string, string>>(() => detail.value?.podTemplate?.spec?.nodeSelector ?? {})
const tolerations = computed<Toleration[]>(() => detail.value?.podTemplate?.spec?.tolerations ?? [])
function tolText(t: Toleration): string {
  const parts = [t.key ?? '*']
  if (t.operator && t.operator !== 'Exists') parts.push(t.operator, t.value ?? '')
  if (t.effect) parts.push(`(${t.effect})`)
  return parts.filter(Boolean).join(' ')
}
function describeAffinity(aff?: Affinity | null): string[] {
  if (!aff) return []
  const out: string[] = []
  const na = aff.nodeAffinity
  if (na?.required?.nodeSelectorTerms?.length) out.push(`节点亲和（必须）· ${na.required.nodeSelectorTerms.length} 组`)
  if (na?.preferred?.length) out.push(`节点亲和（优先）· ${na.preferred.length} 项`)
  const pf = aff.podAffinity
  if (pf?.required?.length) out.push(`Pod 亲和（必须）· ${pf.required.length} 组`)
  if (pf?.preferred?.length) out.push(`Pod 亲和（优先）· ${pf.preferred.length} 项`)
  const pa = aff.podAntiAffinity
  if (pa?.required?.length) out.push(`Pod 反亲和（必须）· ${pa.required.length} 组`)
  if (pa?.preferred?.length) out.push(`Pod 反亲和（优先）· ${pa.preferred.length} 项`)
  return out
}

const volumes = computed<VolumeDef[]>(() => detail.value?.podTemplate?.spec?.volumes ?? [])
function volumeRef(v: VolumeDef): string {
  switch (v.type) {
    case 'configMap': return v.configMap?.name ?? ''
    case 'secret': return v.secret?.secretName ?? ''
    case 'persistentVolumeClaim': return v.persistentVolumeClaim?.claimName ?? ''
    case 'hostPath': return v.hostPath?.path ?? ''
    case 'emptyDir': return v.emptyDir?.medium === 'Memory' ? '内存' : ''
    case 'projected': {
      const kinds = (v.projected?.sources ?? [])
        .map((s) => s.serviceAccountToken ? 'token'
            : s.configMap ? 'configMap'+ "/" + s.configMap.name
                : s.secret ? 'secret' + "/" + s.secret.name
                    : s.downwardAPI ? 'downwardAPI' : '')
        .filter(Boolean)
      return kinds.length ? `${kinds.join(' + ')}` : ''
    }
    case 'downwardAPI': {
      const n = (v.downwardAPI?.items ?? []).length
      return n ? `${n} 个文件` : ''
    }
    case 'csi': return v.csi?.driver ?? ''
    case 'nfs': return [v.nfs?.server, v.nfs?.path].filter(Boolean).join(':')
    default: return ''
  }
}
const pvcTemplates = computed<PvcTemplate[]>(() => detail.value?.volumeClaimTemplates ?? [])

// ---------- 上下文联动 ----------
onMounted(() => {
  void load()
  if (ready.value) void refresh()
})
watch(ready, (r) => { if (r && !detail.value) void refresh() })
watch([name, ctxParams, () => route.query.kind], () => {
  ++refreshId
  detail.value = null
  pods.value = []
  if (ready.value) void refresh()
})

const contextDesc = computed(() => {
  if (!ready.value) return '请在顶栏选择租户 / 集群 / 命名空间'
  return `${currentTenant.value?.name ?? ''} · ${currentCluster.value?.clusterName ?? ''} / ${state.namespace}`
})
</script>

<template>
  <div v-loading="loading || !ready" class="wl-page">
    <PageHeader title="工作负载详情">

      <span class="refresh-bar">
        <el-tooltip content="立即刷新" placement="bottom" :show-after="100">
          <el-button :icon="Refresh" circle size="small" :disabled="!ready" @click="refreshAll" />
        </el-tooltip>
        <el-select v-model="autoRefresh" size="small" style="width: 108px">
          <el-option v-for="o in REFRESH_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
      </span>
      <span v-if="ambiguousName">此空间内有其他类型的同名工作负载，本页仅供查看。</span>
      <el-button size="small" @click="goBack">返回</el-button>
      <el-tooltip v-if="detail?.kind === 'deployment'" :content="isOpManaged ? '由 Operator 管理，不可操作' : ''" :disabled="!isOpManaged" placement="bottom">
        <el-button size="small" :disabled="!perm.has(apiCodes.workloadUpdate) || !detail || isOpManaged || ambiguousName" @click="togglePause">{{ detail?.paused ? '恢复更新' : '暂停更新' }}</el-button>
      </el-tooltip>
      <!-- 看日志是**只读**动作，排在主操作「编辑」前面；没有 Pod 时没日志可看 -->
      <el-button size="small" :disabled="!pods.length" @click="workloadLogsVisible = true">
        全部 Pod 日志
      </el-button>
      <el-tooltip :disabled="otelAvailable" placement="bottom"
                  :content="`工作负载可观测不可开启（${otelReason}）；已开启的仍可在这里关闭`">
        <el-button size="small" :disabled="!perm.has(apiCodes.workloadUpdate) || !detail || isOpManaged || ambiguousName" @click="observabilityVisible = true">
          可观测
        </el-button>
      </el-tooltip>
      <el-tooltip :content="isOpManaged ? '由 Operator 管理，不可编辑' : ''" :disabled="!isOpManaged" placement="bottom">
        <el-button size="small" type="primary" :disabled="!perm.has(pageCodes.workload.edit) || !perm.has(apiCodes.workloadUpdate) || !detail || isOpManaged || ambiguousName" @click="goEditor">编辑</el-button>
      </el-tooltip>

    </PageHeader>

    <el-alert v-if="ready && !loadError && detail?.scaleUpBlockedReason"
      class="scale-notice" type="warning" :closable="false" show-icon
      :title="`当前工作负载暂不能扩容，仍可缩容。${detail.scaleUpBlockedReason}`" />

    <EmptyState v-if="!ready" title="尚未选择上下文" description="请在顶栏依次选择租户、集群、命名空间后查看工作负载详情。" />

    <template v-else-if="loadError">
      <EmptyState title="加载失败" description="该工作负载可能已被删除，或当前上下文下不存在。">
        <el-button type="primary" @click="goBack">返回列表</el-button>
      </EmptyState>
    </template>

    <div v-else-if="detail" class="wl-detail">
      <!-- 左：基本信息 -->
      <aside class="col col-side">
        <section class="panel info-card">
          <h3 class="info-title">基本信息</h3>
          <AdmissionFailure :scope="ctxParams" :message="detail.statusReason" :terminating="detail.terminatingReplicas" :context="detail.name" />
          <div class="info-name">{{ detail.name }} </div>
          <div class="info-rows">
            <div class="info-row">
              <span class="k">类型</span>
              <el-tag :effect="detail.kind === 'statefulset' ? 'success' : detail.kind === 'daemonset' ? 'warning' : 'plain'" size="small">{{ kindLabel }}</el-tag>
            </div>
            <div v-if="isOpManaged" class="info-row col-row op-row">
              <ManagedOwnerTag v-if="isManaged(detail)" :row="detail" :cluster-id="state.clusterId" :tenant-id="state.tenantId" class="op-badge op-owner" />
              <el-tag v-else type="warning" size="small" effect="plain" class="op-badge">Operator 管理</el-tag>
              <span class="v stack">
                <div v-for="(o, i) in detail.ownerReferences ?? []" :key="i" class="stack-line mono owner-ref">{{ o.apiVersion }}.{{ o.kind }}.{{ o.name }}<FieldHelp tip="<apiVersion>.<kind>.<name>"></FieldHelp></div>
              </span>
            </div>

            <div class="info-row"><span class="k">状态</span><StatusBadgeTip :label="status.label" :type="status.type" :reason="detail.statusReason" /></div>
            <div class="info-row"><span class="k">副本数</span><el-button v-if="perm.has(apiCodes.workloadUpdate) && !ambiguousName && !isOpManaged && detail.kind !== 'daemonset'"
                link type="primary" aria-label="调整副本数" @click="scaleDialog?.open(detail)">{{ replicasText }} ✎</el-button>
              <span v-else class="v">{{ replicasText }}</span></div>
            <div v-if="detail.kind !== 'daemonset'" class="info-row"><span class="k">就绪最短秒数</span><span class="v">{{ detail.minReadySeconds ?? 0 }}</span></div>
            <div v-if="detail.kind === 'deployment'" class="info-row">
              <span class="k">更新状态</span>
              <el-tag v-if="detail.paused" type="warning" size="small" effect="plain">已暂停</el-tag>
              <span v-else class="v">正常</span>
            </div>
            <div class="info-row col-row">
              <span class="k">镜像</span>
              <code v-for="(c, i) in detail.podTemplate?.spec.containers" :key="i" class="res-name img-cell">
                <span class="muted">{{c.name}}:</span> {{ c.image }}
              </code>
            </div>

            <div class="info-row"><span class="k">ServiceAccount</span><code class="mono v">{{ serviceAccount }}</code></div>
            <div v-if="detail.kind === 'statefulset'" class="info-row"><span class="k">Headless Service</span><code class="mono v">{{ detail.serviceName || detail.name }}</code></div>
            <div v-if="detail.kind === 'statefulset'" class="info-row"><span class="k">Pod 管理策略</span><span class="v">{{ detail.podManagementPolicy || 'OrderedReady' }}</span></div>
            <div v-if="detail.kind === 'statefulset'" class="info-row">
              <span class="k">PVC 保留策略</span>
              <span class="v mono">删除: {{ detail.persistentVolumeClaimRetentionPolicy?.whenDeleted || 'Retain' }} · 缩容: {{ detail.persistentVolumeClaimRetentionPolicy?.whenScaled || 'Retain' }}</span>
            </div>
            <div v-if="detail.kind === 'statefulset'" class="info-row"><span class="k">编号起始值</span><span class="v">{{ detail.ordinals?.start ?? 0 }}</span></div>
            <div class="info-row col-row"><span class="k">描述</span><span class="v desc">{{ detail.description || '—' }}</span></div>
            <!-- 服务网格（B3 §11）：pod template 上的两个 istio 保留 label。
                 未设 = 跟随命名空间（Pod 级标签优先于命名空间级），故这里不显示成"未纳入"。 -->
            <div class="info-row">
              <span class="k">服务网格</span>
              <span class="v">
                <template v-if="meshDataplaneMode === 'ambient'">
                  <el-tag size="small" type="success" effect="light">已纳入 ambient</el-tag>
                </template>
                <template v-else-if="meshDataplaneMode === 'none'">
                  <el-tag size="small" type="info" effect="light">显式排除（none）</el-tag>
                </template>
                <span v-else class="muted">未设（跟随命名空间）</span>
                <el-tag v-if="meshUseWaypoint" size="small" effect="plain" class="mesh-tag">
                  L7 · {{ meshUseWaypoint === 'none' ? '不使用 waypoint（none）' : `waypoint: ${meshUseWaypoint}` }}
                </el-tag>
              </span>
            </div>
            <div class="info-row"><span class="k">创建时间</span><span class="v">{{ fmtDate(detail.creationTime) }}</span></div>
            <div class="info-row"><span class="k">存活时长</span><span class="v">{{ fmtAge(detail.creationTime) }}</span></div>
            <div class="info-row col-row">
              <span class="k">标签</span>
              <KvTags title="标签" :data="detail.labels ?? {}" />
            </div>
            <div class="info-row col-row">
              <span class="k">注解</span>
              <KvTags title="注解" :data="detail.annotations ?? {}" />
            </div>
          </div>
        </section>
      </aside>

      <!-- 中：Pod 副本列表（上）+ 监控指标（下） -->
      <main class="col col-main">
        <div class="main-board panel">
        <section class="list-block">
          <div class="list-head">
            <h3 class="info-title">Pod 副本</h3>
            <span class="muted count">{{ pods.length }} 个</span>
          </div>
          <EmptyState v-if="pods.length === 0 && !loading" title="暂无 Pod" description="该工作负载下当前没有运行中的 Pod。" />
          <el-table v-else :data="pods" stripe size="small">
            <el-table-column label="名称" width="350">
              <template #default="{ row }"><code class="res-name name-link" @click="goPod(row.name)">{{ row.name }}</code></template>
            </el-table-column>
<!--            <el-table-column label="镜像" min-width="180">-->
<!--              <template #default="{ row }">-->
<!--                <code v-for="(img, i) in podImages(row)" :key="i" class="res-name img-cell">{{ img }}</code>-->
<!--              </template>-->
<!--            </el-table-column>-->
            <el-table-column label="容器" width="50">
              <template #default="{ row }">{{ readyCount(row) }}</template>
            </el-table-column>
            <el-table-column label="IP" width="130">
              <template #default="{ row }"><span class="muted">{{ row.podIp ?? '—' }}</span></template>
            </el-table-column>
            <el-table-column label="调度节点" min-width="100">
              <template #default="{ row }"><span class="muted">{{ row.nodeName ?? '—' }}</span></template>
            </el-table-column>
            <el-table-column label="重启" width="50">
              <template #default="{ row }">{{ row.restarts ?? 0 }}</template>
            </el-table-column>
            <el-table-column label="状态" width="110">
              <template #default="{ row }"><StatusBadgeTip :label="row.phase ?? 'Unknown'" :type="podPhaseType(row.phase)" :reason="row.statusReason" /></template>
            </el-table-column>
            <el-table-column label="创建时间（存活时长）" width="140">
              <template #default="{ row }">
                <div class="age-cell"><div>{{ fmtDate(row.creationTime) }}</div><div class="muted">{{ fmtAge(row.creationTime) }}</div></div>
              </template>
            </el-table-column>
            <el-table-column  width="64" fixed="right">
              <template #default="{ row }">
                <el-dropdown trigger="click" @command="(cmd: string) => onPodCommand(cmd, row)">
                  <el-button link type="primary" :icon="MoreFilled" />
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="logs">日志</el-dropdown-item>
                      <el-dropdown-item v-if="perm.has(apiCodes.podExec)" command="exec" :disabled="row.phase !== 'Running'">进入终端</el-dropdown-item>
                      <el-dropdown-item command="yaml">Yaml</el-dropdown-item>
                      <el-dropdown-item v-if="perm.has(apiCodes.podDelete)" divided style="color: var(--el-color-danger)" command="delete">删除</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </template>
            </el-table-column >
          </el-table>
        </section>

        <ObjectDiagnosticsPanel :object="detail" :scope="ctxParams" />
        <MetricsPanel ref="metricsRef" dimension="workload" :name="detail.name" :kind="detail.kind" :tenant-id="state.tenantId!" :cluster-id="state.clusterId!" :namespace="state.namespace!" :cpu-limit="cpuLimit" :memory-limit="memoryLimit" />
        </div>
      </main>

      <!-- 右：对外暴露 / 更新策略 / 调度策略 / 存储 -->
      <aside class="col col-side">
        <section class="panel info-card">
          <h3 class="info-title">Service</h3>
          <div v-if="(detail.exposedServices ?? []).length" class="info-rows">
            <div v-for="svc in detail.exposedServices" :key="svc.name" class="info-row col-row svc-expose">
              <code class="res-name" @click="goService(svc.name)">{{ svc.name }}</code>
              <span class="muted stack">
                <span v-for="p in svc.ports" :key="p.port" class="mono">
                  {{ p.port }}{{p.nodePort? ':':''}}<span class="name-link">{{p.nodePort}}</span>
                </span>
              </span>
            </div>
          </div>
          <div v-else class="muted empty-line">无Service</div>
        </section>

        <section class="panel info-card">
          <h3 class="info-title">更新策略</h3>
          <div v-if="strategyRows.length" class="info-rows">
            <div v-for="r in strategyRows" :key="r.label" class="info-row">
              <span class="k">{{ r.label }}</span>
              <code class="mono v">{{ r.value }}</code>
            </div>
          </div>
          <div v-else class="muted empty-line">默认策略</div>
        </section>

        <section class="panel info-card">
          <h3 class="info-title">调度策略</h3>
          <div class="info-rows">
            <div class="info-row col-row">
              <span class="k">nodeSelector</span>
              <KvTags title="nodeSelector" :data="nodeSelector" placement="left" />
            </div>
            <div class="info-row col-row">
              <span class="k">亲和 / 反亲和</span>
              <span class="v stack">
                <span v-for="(line, i) in describeAffinity(detail?.podTemplate?.spec?.affinity)" :key="i" class="stack-line">{{ line }}</span>
                <span v-if="!describeAffinity(detail?.podTemplate?.spec?.affinity).length" class="muted">未配置</span>
              </span>
            </div>
            <div class="info-row col-row">
              <span class="k">容忍度</span>
              <span class="v stack">
                <code v-for="(t, i) in tolerations" :key="i" class="mono tol-line">{{ tolText(t) }}</code>
                <span v-if="!tolerations.length" class="muted">未配置</span>
              </span>
            </div>
          </div>
        </section>

        <section class="panel info-card">
          <h3 class="info-title">存储卷 volumes</h3>
          <div class="info-rows">
            <div class="info-row col-row">
              <span class="v stack">
                <div v-for="vol in volumes" :key="vol.name" class="stack-line vol-line">
                  <code class="mono">{{ vol.name }}</code>
                  <span class="muted">{{ vol.type }}<template v-if="volumeRef(vol)"> · {{ volumeRef(vol) }}</template></span>
                </div>
                <span v-if="!volumes.length" class="muted">无</span>
              </span>
            </div>
            <div v-if="detail.kind === 'statefulset'" class="info-row col-row">
              <span class="k">存储卷模板</span>
              <span class="v stack">
                <div v-for="t in pvcTemplates" :key="t.name" class="stack-line vol-line">
                  <code class="mono">{{ t.name }}</code>
                  <span class="muted">{{ formatBytes(t.storage) }} · {{ (t.accessModes ?? []).join('/') }}<template v-if="t.storageClassName"> · {{ t.storageClassName }}</template></span>
                </div>
                <span v-if="!pvcTemplates.length" class="muted">无</span>
              </span>
            </div>
          </div>
        </section>
      </aside>
    </div>

    <div v-else class="loading-tip">加载中…</div>

    <!-- Pod 日志（流式：恒跟随 + 底部自动滚动 + 全屏） -->
    <PodLogDialog
      v-model="logVisible"
      :pod="logPod"
      :tenant-id="ctxParams.tenantId"
      :cluster-id="ctxParams.clusterId"
      :namespace="ctxParams.namespace"
    />

    <!-- 工作负载级日志：勾选若干 Pod → 一条带 [pod/<pod>/<容器>] 前缀的流（照抄 kubectl -l --prefix）。
         `v-if="ready"`：上下文没载入时 ctxParams 三级都是 null，灌进弹窗的必要 prop 只会刷 dev 警告。 -->
    <WorkloadLogsDialog
      v-if="ready"
      v-model="workloadLogsVisible"
      :pods="pods"
      :tenant-id="ctxParams.tenantId"
      :cluster-id="ctxParams.clusterId"
      :namespace="ctxParams.namespace"
    />

    <!-- OTel 可观测接入：只改注入注解与 OTEL_SERVICE_NAME，不改规格 -->
    <WorkloadObservabilityDialog
      v-if="ready && detail"
      :visible="observabilityVisible"
      :workload-name="detail.name"
      :kind="detail.kind"
      :tenant-id="ctxParams.tenantId"
      :cluster-id="ctxParams.clusterId"
      :namespace="ctxParams.namespace"
      :annotations="detail.podTemplate?.annotations"
      :containers="observabilityContainers"
      :file-log-directory="observabilityLogDirectory"
      :sampler-arg="observabilitySamplerArg"
      :otel-available="otelAvailable"
      :otel-unavailable-reason="otelReason"
      :logs-available="otelLogsAvailable"
      :logs-unavailable-reason="otelLogsReason"
      @update:visible="observabilityVisible = $event"
      @saved="refreshAll"
    />

    <!-- Pod Exec 终端 -->
    <el-dialog v-model="execVisible" :title="`Exec · ${execPod?.name ?? ''}`" width="960px" destroy-on-close>
      <div class="log-toolbar">
        <el-select v-model="execContainer" size="small" style="width: 200px">
          <el-option v-for="c in execPod?.containers ?? []" :key="c" :label="c" :value="c" />
        </el-select>
        <span class="muted">切换容器会断开当前会话并重连；关闭弹窗即断开</span>
      </div>
      <PodTerminal
        v-if="perm.has(apiCodes.podExec) && execVisible && execPod"
        :key="execContainer"
        :tenant-id="ctxParams.tenantId"
        :cluster-id="ctxParams.clusterId"
        :namespace="ctxParams.namespace"
        :name="execPod.name"
        :container="execContainer || undefined"
      />
    </el-dialog>

    <!-- Pod Yaml（只读） -->
    <el-dialog v-model="yamlVisible" :title="`Yaml · ${yamlPod?.name ?? ''}`" width="760px">
      <YamlBlock v-if="yamlText" :yaml="yamlText" />
      <div v-else class="muted">加载中…</div>
    </el-dialog>
  </div>
    <WorkloadScaleDialog :key="JSON.stringify([state.tenantId,state.clusterId,state.namespace,name])" ref="scaleDialog" @saved="refresh" />
</template>

<style scoped>
/* 头部右侧的刷新控件组：icon + 间隔下拉，作为一个整体（PageHeader 的 .ph-actions 用大 gap 分隔子项） */
.refresh-bar {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-right: 12px;
}

/* 页面占满一屏：PageHeader 固定 + grid 撑满剩余，三列各自内部滚动（宽屏） */
.wl-page { height: 100%; display: flex; flex-direction: column; overflow: hidden; }
.scale-notice { flex: none; margin-bottom: 16px; overflow-wrap: anywhere; }

.wl-detail {
  flex: 1 1 auto;
  min-height: 0;                 /* 允许收缩 → 各列可内部滚动 */
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr) 300px;
  gap: 16px;
  align-items: stretch;          /* 三列等高填满 */
}

.col { min-width: 0; min-height: 0; display: flex; flex-direction: column; gap: 16px; }

/* 侧栏：固定高度，内容多则内部滚动（不再 sticky） */
.col-side { overflow-y: auto; }

/* 中间：一个大背板囊括列表 + 监控，整体内部滚动 */
.col-main { overflow: hidden; }
.main-board {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.info-card { padding: 16px; }

/* 窄屏：恢复单列堆叠 + 整页滚动（不固定一屏高） */
@media (max-width: 1180px) {
  .wl-page { height: auto; overflow: visible; }
  .wl-page :deep(.page-header) { flex-wrap: wrap; gap: 12px; }
  .wl-page :deep(.ph-actions) { max-width: 100%; flex-wrap: wrap; }
  .wl-page :deep(.ph-actions .el-button + .el-button) { margin-left: 0; }
  .wl-detail { flex: none; grid-template-columns: minmax(0, 1fr); align-items: start; }
  .col, .col-side, .col-main { overflow: visible; }
  .main-board { flex: none; overflow: visible; }
}
.info-title {
  margin: 0 0 12px;
  font-size: 13px;
  font-weight: 700;
  letter-spacing: .04em;
  color: var(--text-2);
}
.info-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-1);
  word-break: break-all;
  margin-bottom: 14px;
}
.info-rows { display: flex; flex-direction: column; gap: 12px; }
.info-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 13px; }
.info-row.col-row { flex-direction: column; align-items: flex-start; gap: 6px; }
.info-row .k { color: var(--text-3); flex-shrink: 0; }
.info-row .v { color: var(--text-1); text-align: right; word-break: break-all; }
.col-row .v { text-align: left; width: 100%; }
.desc { white-space: pre-wrap; line-height: 1.5; }
.mono { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 12.5px; }
.stack { display: flex; flex-direction: column; gap: 4px; width: 100%; }
.stack-line { line-height: 1.5; }
.vol-line { display: flex; align-items: baseline; gap: 6px; flex-wrap: wrap; }
.tol-line { display: inline-block; margin-bottom: 2px; }
.op-badge { margin-bottom: 6px; }
.op-owner { margin-left: 0; }
.owner-ref { word-break: break-all; color: var(--text-1); }

.list-head { display: flex; align-items: baseline; justify-content: space-between; margin-bottom: 10px; }
.list-head .info-title { margin: 0; }
.count { font-size: 12px; }

.res-name { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 13px; color: var(--text-1); }
.name-link { cursor: pointer; color: var(--accent); }
.name-link:hover { text-decoration: underline; }
.img-cell { display: inline-block; margin-right: 6px; word-break: break-all; }
.muted { color: var(--text-3); }
.mesh-tag { margin-left: 6px; }
.age-cell { line-height: 1.5; }
.empty-line { font-size: 13px; }
.svc-expose { gap: 4px; }
.loading-tip { padding: 48px; text-align: center; font-size: 13px; color: var(--text-3); }

.log-toolbar { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; }
</style>

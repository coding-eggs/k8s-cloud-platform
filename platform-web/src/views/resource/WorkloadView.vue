<script setup lang="ts">
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { admissionError } from '@/utils/admissionDiagnosis'
import WorkloadScaleDialog from '@/components/workload/WorkloadScaleDialog.vue'
import { isManaged } from '@/utils/managedResource'
import ManagedOwnerTag from '@/components/ManagedOwnerTag.vue'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { workloadApi, hpaApi, gatewayApi, podApi } from '@/api'
import type { K8sGateway, K8sWorkload, K8sHpa, K8sPod, WaypointRef } from '@/types'
import type { WorkloadDetail } from '@/types/workload'
import { useResourceContext } from '@/stores/context'
import AppOwnerLink from '@/components/app-release/AppOwnerLink.vue'
import { appIdOf } from '@/components/app-release/appOwner'
import { useClusterComponents } from '@/composables/useClusterComponents'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { canCreateHpa } from '@/utils/hpaPermissions'
import { useImageSuggest } from '@/composables/useImageSuggest'
import { nodeHost, useNodeAddresses } from '@/composables/useNodeAddresses'
import {
  canHandleWorkload,
  isWaypointGateway,
  LABEL_DATAPLANE_MODE,
  LABEL_USE_WAYPOINT,
  toWaypointRef,
  USE_WAYPOINT_NONE,
} from '@/utils/waypoint'
import { podLabelSelector } from '@/utils/podSelector'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadgeTip from '@/components/StatusBadgeTip.vue'
import WorkloadRollbackDialog from '@/components/workload/WorkloadRollbackDialog.vue'
import WorkloadObservabilityDialog from '@/components/workload/WorkloadObservabilityDialog.vue'
import WorkloadLogsDialog from '@/components/WorkloadLogsDialog.vue'
import { fmtAge, fmtDate, workloadStatus } from '@/utils/format'
import { Refresh, MoreFilled, Search, EditPen, TopRight } from '@element-plus/icons-vue'
import YamlBlock from '@/components/YamlBlock.vue'
import { useQueryFilter } from '@/composables/useQueryFilter'

const { state, ready, currentTenant, currentCluster, load } = useResourceContext()
const router = useRouter()
const perm = usePermission()
/** 镜像候选补全（「更新镜像」弹窗的输入框） */
const { fetchImageSuggestions } = useImageSuggest()

const loading = ref(false)
const list = ref<K8sWorkload[]>([])
/** canonical 键（小写 kind/name）→ 绑定的 HPA 名 */
const hpaBound = ref<Map<string, string>>(new Map())
/**客户端类型过滤：all / deployment / statefulset / daemonset */
const kindFilter = ref('all')
/**
 * 「只看不健康」（URL `?status=unhealthy`，总览工作负载卡点「不健康 3」带过来）。
 * 口径同总览（ClusterAggregationOperations.unhealthyOf）：只算 Deployment / StatefulSet，
 * 就绪副本 < 期望副本；replicas 缺省按 1、readyReplicas 缺省按 0；DaemonSet 不参与。
 */
const statusFilter = useQueryFilter('status')
const onlyUnhealthy = computed({
  get: () => statusFilter.value === 'unhealthy',
  set: (v: boolean) => { statusFilter.value = v ? 'unhealthy' : '' },
})
function isUnhealthy(w: K8sWorkload): boolean {
  if (w.kind !== 'deployment' && w.kind !== 'statefulset') return false
  return (w.readyReplicas ?? 0) < (w.replicas ?? 1)
}
/** 名称模糊搜索（前端过滤） */
const keyword = ref('')

const ctxParams = computed(() => ({
  tenantId: state.tenantId!,
  clusterId: state.clusterId!,
  namespace: state.namespace!,
}))

/** 组件旗标：`otel-logs` 决定可观测弹窗里的日志开关能不能打开 */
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

/** canonical 键：小写 kind/name —— 与 HpaEditorView 同一全局约定 */
function canonicalKey(kind: string | null | undefined, name: string | null | undefined): string {
  return `${(kind ?? '').toLowerCase()}/${name ?? ''}`
}

/** 该行工作负载绑定的 HPA 名（未绑定 → undefined） */
function hpaNameOf(row: K8sWorkload): string | undefined {
  return hpaBound.value.get(canonicalKey(row.kind, row.name))
}

async function refresh(): Promise<void> {
  if (!ready.value) return
  if (!imgVisible.value) rolloutError.value = undefined
  loading.value = true
  try {
    // 终审 Important#2：badge 是次要数据——hpaApi.list 失败不得拖垮主列表（.catch 降级为空集，
    // 仅失去 HPA 标记与「添加 HPA」显隐，工作负载照常渲染）
    const [ws, hs] = await Promise.all([
      workloadApi.list(ctxParams.value),
      hpaApi.list(ctxParams.value).catch(() => [] as K8sHpa[]),
    ])
    list.value = ws
    hpaBound.value = new Map(hs.map((h) => [canonicalKey(h.scaleTargetRef?.kind, h.scaleTargetRef?.name), h.name] as const))
    void addr.load(state.clusterId)   // 节点地址（NodePort 直连用）：并行拉，不 await（拿不到就是没有链接）
  } finally {
    loading.value = false
  }
}

const KINDS = [
  { value: 'all', label: '全部' },
  { value: 'deployment', label: 'Deployment' },
  { value: 'statefulset', label: 'StatefulSet' },
  { value: 'daemonset', label: 'DaemonSet' },
]

const filtered = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return list.value.filter(
    (w) =>
      (kindFilter.value === 'all' || w.kind === kindFilter.value) &&
      (!onlyUnhealthy.value || isUnhealthy(w)) &&
      (!kw || (w.name ?? '').toLowerCase().includes(kw)),
  )
})

function kindLabel(kind?: string | null): string {
  switch (kind) {
    case 'deployment': return 'Deployment'
    case 'statefulset': return 'StatefulSet'
    case 'daemonset': return 'DaemonSet'
    default: return kind ?? '—'
  }
}

function tagLabel(kind?: string | null): string {
  switch (kind) {
    case 'deployment': return 'plain'
    case 'statefulset': return 'success'
    case 'daemonset': return 'warning'
    default: return kind ?? 'plain'
  }
}

function replicasText(row: K8sWorkload): string {
  if (row.kind === 'daemonset') {
    return row.readyReplicas != null ? `${row.readyReplicas} 就绪` : '—'
  }
  const total = row.replicas ?? 0
  const readyCount = row.readyReplicas ?? 0
  return `${readyCount}/${total}`
}

/** 是否由 Operator/控制器/更上层对象管理（ownerReferences 非空），或由平台组件/中间件实例托管 → 禁用编辑 */
function isOpManaged(row: K8sWorkload): boolean {
  return (row.ownerReferences?.length ?? 0) > 0 || isManaged(row)
}

/** 管它的那个对象：优先 controller=true 的属主，否则第一个 */
function ownerOf(row: K8sWorkload) {
  const refs = row.ownerReferences ?? []
  return refs.find((o) => o.controller) ?? refs[0]
}

/** 非平台托管、但有属主的行（用户自己装的 Operator 等）：标属主的 kind；平台托管行走 ManagedOwnerTag */
function opLabel(row: K8sWorkload): string {
  const kind = ownerOf(row)?.kind
  return kind ? `op: ${kind}` : 'Operator'
}

function opTip(row: K8sWorkload): string {
  const o = ownerOf(row)
  return o ? `由 ${o.apiVersion} ${o.kind}「${o.name}」管理，不可编辑` : '由 Operator 管理，不可编辑'
}

/** 对外暴露端口行：port:nodePort（跨所有绑定的 NodePort/LB Service 拍平）；无则空数组 */
function exposeLines(row: K8sWorkload) {
  const out = []
  for (const svc of row.exposedServices ?? []) {
    for (const p of svc.ports ?? []) {
      out.push({"port": p.port, "nodePort": p.nodePort})
    }
  }
  return out
}

// ---------- 点 nodePort 直开：host = 集群里任一台可用节点的 IP ----------
/**
 * 节点地址（窄投影：name + 内网/外网 IP + Ready），按集群缓存。拿不到（无权限/集群不可达）时
 * `defaultHost` 为空 → nodePort 退化成今天的纯文本，不做"点了没反应"的假链接。
 */
const addr = useNodeAddresses()
/** 被选作直连 host 的那个节点（tooltip 上写清楚"从哪台机器进"，用户排障时第一眼要看的就是它） */
const hostNode = computed(() => addr.nodes.find((n) => nodeHost(n) === addr.defaultHost) ?? null)
/** 这个 nodePort 能不能变成链接 */
function linkable(nodePort?: number | null): boolean {
  return !!nodePort && addr.canUse && !!addr.defaultHost
}

/**
 * 打开 http://<节点IP>:<nodePort>。host 取第一个 Ready 且有 IP 的节点（外网 IP 优先）——
 * NodePort 在每台节点上都生效，随便挑一台即可；挑的是 Ready 的，避免默认落到一台已经挂了的机器上。
 */
function openNodePort(nodePort?: number | null): void {
  if (!linkable(nodePort)) return
  window.open(`http://${addr.defaultHost}:${nodePort}`, '_blank', 'noopener')
}

// ---------- 跳转：编辑器（新建 / 编辑） / 详情页 ----------
function goEditor(name: string | null): void {
  router.push(name ? `/resources/workloads/editor?name=${encodeURIComponent(name)}` : '/resources/workloads/editor')
}

function goDetail(name: string): void {
  router.push(`/resources/workloads/detail?name=${encodeURIComponent(name)}`)
}

// ---------- 伸缩：基础表单仅伸缩副本数（DaemonSet 无副本概念） ----------
const scaleDialog = ref<InstanceType<typeof WorkloadScaleDialog> | null>(null)

function openScale(row: K8sWorkload): void {
  if (canWrite.value && !isOpManaged(row)) scaleDialog.value?.open(row)
}
// ---------- 暂停/恢复更新（仅 Deployment） ----------
async function togglePause(row: K8sWorkload, paused: boolean): Promise<void> {
  try {
    await workloadApi.pause(row.name, ctxParams.value, paused)
    ElMessage.success(paused ? '已暂停更新' : '已恢复更新')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// ---------- 镜像就地改（直接发版） ----------
/** 镜像列的容器行：容器名 + 镜像。podTemplate 缺失时退化成扁平的 images（只有值，不可编辑） */
function containerRows(row: K8sWorkload): { name: string | null; image: string }[] {
  const cs = row.podTemplate?.spec?.containers ?? []
  if (cs.length) return cs.map((c) => ({ name: c.name, image: c.image ?? '' }))
  return (row.images ?? []).map((img) => ({ name: null, image: img }))
}

const imgVisible = ref(false)
const imgSaving = ref(false)
const imgForm = reactive({ row: null as K8sWorkload | null, containerName: '', image: '' })

function openImageEdit(row: K8sWorkload, containerName: string, image: string): void {
  rolloutError.value = undefined
  imgForm.row = row
  imgForm.containerName = containerName
  imgForm.image = image
  imgVisible.value = true
}

const rolloutError = ref<{ name: string; message: string }>()
let rolloutId = 0
watch(ctxParams, () => { rolloutId++; rolloutError.value = undefined })

/** 提交后的观察窗口：5 次 × 2 秒（控制器建 ReplicaSet/Pod 要一拍才出 ReplicaFailure） */
const ROLLOUT_WATCH_TRIES = 5
const ROLLOUT_WATCH_INTERVAL_MS = 2000

/**
 * 发版有没有被拒（配额 / 准入）——命中返回完整原因，10 秒内没命中返回 null。
 *
 * <p>不复用 {@link refresh}：那会给整张表打上 loading（窗口 5 次 = 闪 5 下），这里只要列表数据。
 */
async function watchRolloutFailure(name: string, kind: K8sWorkload['kind'], id: number): Promise<string | null> {
  for (let i = 0; i < ROLLOUT_WATCH_TRIES; i += 1) {
    await new Promise((resolve) => setTimeout(resolve, ROLLOUT_WATCH_INTERVAL_MS))
    try {
      if (id !== rolloutId) return null
      const ws = await workloadApi.list(ctxParams.value)
      const reason = ws.find((w) => w.name === name && w.kind === kind)?.statusReason
      if (reason && /ReplicaFailure|FailedCreate/.test(reason)) {
        return reason
      }
    } catch {
      /* 观察失败不打扰用户：发版已提交，下次刷新照样能看到状态 */
    }
  }
  return null
}

/**
 * 提交镜像：只改这一个容器的 image（后端读回线上对象改完再写回，未建模字段不会因此丢），
 * 因为改的是 pod template → 控制器会滚一次新版本。
 */
async function submitImage(): Promise<void> {
  const row = imgForm.row
  const image = imgForm.image.trim()
  if (!row || !imgForm.containerName) return
  if (!image) {
    ElMessage.warning('镜像不能为空')
    return
  }
  const id = ++rolloutId
  rolloutError.value = undefined
  imgSaving.value = true
  try {
    await workloadApi.updateImage(row.name, { ...ctxParams.value, containerName: imgForm.containerName, image })
    imgVisible.value = false
    await refresh()
    ElMessage.success(`已提交 ${imgForm.containerName} → ${image}，正在滚动更新`)
    // 控制器是异步的：提交那一刻还没有 ReplicaFailure。补一次观察 ——
    // 被配额/准入拒绝时当场说清楚，别让用户对着「绿着但没生效」的列表发愣（2026-10-26 实报）
    void watchRolloutFailure(row.name, row.kind, id).then((failure) => {
      if (!failure || id !== rolloutId) return
      rolloutError.value = { name: row.name, message: failure }
      ElMessage({ type: 'error', duration: 8000, showClose: true,
        message: `新版本没有起来：${failure.split('\n')[0]}` })
    })
  } catch (e) {
    if (id === rolloutId) rolloutError.value = { name: row.name, message: admissionError(e) }
  } finally {
    imgSaving.value = false
  }
}

// ---------- 回滚（历史版本由后端按 kind 归一：Deployment→ReplicaSet、STS/DS→ControllerRevision） ----------
const rollbackVisible = ref(false)
const rollbackRow = ref<K8sWorkload | null>(null)

function openRollback(row: K8sWorkload): void {
  rollbackRow.value = row
  rollbackVisible.value = true
}

// ---------- OTel 可观测接入（行内入口，与详情页同一个弹窗） ----------
const observabilityVisible = ref(false)
const observabilityRow = ref<K8sWorkload | null>(null)
const observabilityDetail = ref<WorkloadDetail | null>(null)
const observabilityBusy = ref<string | null>(null)

const observabilityContainers = computed(() =>
  (observabilityDetail.value?.podTemplate?.spec?.containers ?? []).map((c) => c.name))
/** 已接入文件日志时，应用容器上平台卷的挂载目录（弹窗回填用） */
const observabilityLogDirectory = computed(() => {
  for (const c of observabilityDetail.value?.podTemplate?.spec?.containers ?? []) {
    const m = (c.volumeMounts ?? []).find((x) => x.name === 'platform-otel-logs')
    if (m?.mountPath) return m.mountPath
  }
  return undefined
})

/**
 * 弹窗要 pod template 的注解 / 容器 / 卷挂载，列表投影里没有 —— 先取一次详情再打开。
 * 取详情的这一两秒里「⋯」转圈，避免"点了没反应"被重复点击。
 */
async function openObservability(row: K8sWorkload): Promise<void> {
  observabilityBusy.value = row.name
  try {
    const d = await workloadApi.get(row.name, ctxParams.value)
    observabilityRow.value = row
    observabilityDetail.value = d
    observabilityVisible.value = true
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    observabilityBusy.value = null
  }
}

// ---------- 删除（跨 kind 查找） ----------
async function onDelete(row: K8sWorkload): Promise<void> {
  try {
    await ElMessageBox.confirm(`确认删除 ${kindLabel(row.kind)}「${row.name}」？其 Pod 会被一并回收。`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await workloadApi.delete(row.name, ctxParams.value)
    ElMessage.success('已删除')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// ---------- YAML 只读抽屉（替代原「查看」概览） ----------
const yamlVisible = ref(false)
const yamlRow = ref<K8sWorkload | null>(null)
const yamlText = ref('')

async function openYaml(row: K8sWorkload): Promise<void> {
  yamlRow.value = row
  yamlText.value = ''
  yamlVisible.value = true
  try {
    yamlText.value = await workloadApi.getYaml(row.name, ctxParams.value)
  } catch {
    /* 拦截器已提示 */
  }
}

// ---------- 日志（S2.1）：勾选这个工作负载的 Pod，聚合成一条带 [pod/<pod>/<容器>] 前缀的流 ----------
/** 弹窗只是个壳；`pods` 得先备好 —— 弹窗设计的取舍是「打开时先让我勾选」，所以它接的是现成的 Pod 列表 */
const logsVisible = ref(false)
const logsPods = ref<K8sPod[]>([])
/** 正在为哪一行取 Pod（唯一判据，兼作防抖：拿 Pod 要两次往返，期间重复点是同一个请求） */
const logsBusy = ref<string | null>(null)

/**
 * ⚠️ 列表 DTO 不带 `spec.selector`，所以是**两次往返**：先 get 拿 selector，再按它反查 Pod ——
 *    与详情页同一条路（`WorkloadDetailView.refresh`）。不该为了少一次请求去改列表 DTO 的契约。
 * ⚠️ 拿不到就**不开**弹窗：空弹窗会被当成"这个负载没有日志"。
 */
async function openLogs(row: K8sWorkload): Promise<void> {
  if (logsBusy.value) return
  logsBusy.value = row.name
  try {
    const d = await workloadApi.get(row.name, ctxParams.value)
    logsPods.value = (await podApi.list({
      ...ctxParams.value,
      labelSelector: podLabelSelector(d.selector, row.name),
    })) ?? []
    logsVisible.value = true
  } catch {
    /* 拦截器已提示 */
  } finally {
    logsBusy.value = null
  }
}

// ---------- 服务网格开关（B3 §11.4：行内两个显式开关，不入下拉菜单） ----------
/**
 * 三态 label 与两态开关的对应（回显）：
 * - `ambient` → 开关开，文字「纳入」
 * - `none` → 开关关，文字「排除」
 * - 无标签 → 开关关，文字「跟随」（跟随命名空间/集群默认）
 * 开=写 ambient；关=写 none（<b>显式排除</b>，不是"跟随"）——回到「跟随」要在编辑器里选，
 * 这样列表上的"关"只有一个含义，不会因为命名空间后来开了 ambient 又被悄悄纳管。
 */
// 门禁（2026-11-07）：组件旗标 ambient-mesh，未探测 = 不可用；不可用时菜单只留「排除 / 回到跟随 / 不使用」这类关闭项
const meshAvailable = computed(() => components.available('ambient-mesh'))
const meshReason = computed(() => components.unavailableReason('ambient-mesh'))
/** 工作负载写权限：编辑/伸缩/网格开关/改镜像/回滚共用同一个动词码 */
const canWrite = computed(() => perm.has(apiCodes.workloadUpdate))
const canCreate = computed(() => perm.has(pageCodes.workload.edit) && perm.has(apiCodes.workloadCreate))

/**
 * 网格菜单项是否可点：**与「编辑」同口径** —— 由 Operator/Helm 管理的对象（有 ownerReferences）不写。
 * 改它的 pod template 标签，上游下一次 reconcile 就会改回去（用户看到"开了又自己关了"），
 * 中间还可能因字段所有权打架白滚一次 Pod。
 */
function meshEditable(row: K8sWorkload): boolean {
  return canWrite.value && !isOpManaged(row)
}

/** 本命名空间的 waypoint 候选（名字 + 处理哪类流量；数量不设上限） */
const waypointOptions = ref<WaypointRef[]>([])
async function loadWaypoints(): Promise<void> {
  waypointOptions.value = []
  const { tenantId, clusterId, namespace } = state
  if (!tenantId || !clusterId || !namespace || !meshAvailable.value) return
  if (!perm.has(apiCodes.gatewayList)) return
  try {
    waypointOptions.value = ((await gatewayApi.list({ tenantId, clusterId, namespace })) ?? [])
      .filter((g: K8sGateway) => isWaypointGateway(g))
      .map((g) => toWaypointRef(g))
      .sort((a, b) => a.name.localeCompare(b.name))
  } catch {
    waypointOptions.value = [] // 未装 Gateway API（CRD 404）等：拦截器已提示，降级为空
  }
}
watch([() => state.clusterId, () => state.namespace, () => state.tenantId, meshAvailable],
  () => { void loadWaypoints() }, { immediate: true })

/** 能承接 Pod/VM 直连流量的候选（workload / all）。Pod 上的 use-waypoint 只对这个方向有效 */
const workloadWaypoints = computed(() => waypointOptions.value.filter((r) => canHandleWorkload(r.waypointFor)))
/** 有没有任何可用候选 —— 用来在"一个都不能选"时给一句说明，而不是让 L7 分组空着 */
const hasUsableWaypoint = computed(() => workloadWaypoints.value.length > 0)

function ambientLabel(row: K8sWorkload): string {
  return row.podTemplate?.labels?.[LABEL_DATAPLANE_MODE] ?? ''
}
function waypointLabel(row: K8sWorkload): string {
  return row.podTemplate?.labels?.[LABEL_USE_WAYPOINT] ?? ''
}

/** 菜单分组标题里的「当前是什么」：两态开关表达不了三态，改由标题把三态说全 */
function ambientStateText(row: K8sWorkload): string {
  const a = ambientLabel(row)
  return a === 'ambient' ? '已纳入' : a === 'none' ? '已排除（none）' : '跟随命名空间'
}
/** L7 当前态；顺带把"当前值不会生效"（类型不匹配 / 已删除）直接写在标题里 —— 这是最容易被漏看的一格 */
function l7StateText(row: K8sWorkload): string {
  const w = waypointLabel(row)
  if (!w) return '跟随命名空间'
  if (w === USE_WAYPOINT_NONE) return '不使用（none）'
  const ref = waypointOptions.value.find((r) => r.name === w)
  if (!ref) return `waypoint「${w}」· 已不存在，不会生效`
  return canHandleWorkload(ref.waypointFor)
    ? `waypoint「${w}」`
    : `waypoint「${w}」· ${ref.waypointFor} 型不处理 Pod 流量，不会生效`
}

/** 可切换到的 waypoint：只剩能处理 Pod 流量的，且排除当前值（已经是它了） */
function waypointAlternatives(row: K8sWorkload): WaypointRef[] {
  const cur = waypointLabel(row)
  return workloadWaypoints.value.filter((r) => r.name !== cur)
}

/** 发一次 mesh-toggle：两个字段各自独立三态（不传=不动、空串=移除、有值=覆写），故只带被选的那一个 */
async function meshToggle(row: K8sWorkload, body: { dataplaneMode?: string; useWaypoint?: string }, tip: string): Promise<void> {
  try {
    await workloadApi.meshToggle(row.name, { ...ctxParams.value, kind: row.kind, ...body })
    ElMessage.success(tip)
    await refresh()
  } catch { /* 拦截器已提示 */ }
}

/** 三个目标态各自的确认文案（都会改 pod template → 触发滚动更新，所以都要问一次） */
const AMBIENT_CONFIRM: Record<string, string> = {
  ambient: '纳入 ambient 网格？（写 istio.io/dataplane-mode: ambient）',
  none: '排除出 mesh？（写 istio.io/dataplane-mode: none —— 显式排除，不是"跟随"）',
  '': '删除该标签、回到跟随命名空间？（移除 istio.io/dataplane-mode）',
}

async function setAmbient(row: K8sWorkload, value: string): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `把「${row.name}」${AMBIENT_CONFIRM[value] ?? value}`,
      '提示',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' },
    )
  } catch { return }
  await meshToggle(row, { dataplaneMode: value }, '已提交，工作负载将滚动更新')
}

async function setL7(row: K8sWorkload, value: string): Promise<void> {
  const ask = value === ''
    ? `删除「${row.name}」的 use-waypoint 标签、回到跟随命名空间？`
    : value === USE_WAYPOINT_NONE
      ? `让「${row.name}」显式不使用 waypoint？（写 istio.io/use-waypoint: none，压过命名空间级设置）`
      : `让「${row.name}」的七层流量经过 waypoint「${value}」？（写 istio.io/use-waypoint: ${value}）`
  try {
    await ElMessageBox.confirm(ask, '提示', { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' })
  } catch { return }
  await meshToggle(row, { useWaypoint: value }, '已提交，工作负载将滚动更新')
}

/**
 * 该命名空间还没有 waypoint Gateway 时，不在菜单里瞎写一个名字 ——
 * 指到不存在的 waypoint，istio 会**静默放行**（L7 策略不生效却没有任何报错）。故引导去创建。
 */
async function goCreateWaypoint(): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `命名空间「${state.namespace}」还没有 waypoint Gateway。L7 策略需要一个 waypoint 才有地方执行；`
      + `没有它，istio 会直接放行流量、策略静默不生效。是否现在去创建？`,
      '先创建 waypoint Gateway',
      { type: 'warning', confirmButtonText: '去创建', cancelButtonText: '取消' },
    )
  } catch { return }
  router.push({ name: 'gateway-editor', query: { waypoint: '1' } })
}

// ---------- 行操作下拉：YAML / 编辑 / 伸缩 / 删除 / 服务网格 ----------
function onRowCommand(cmd: string, row: K8sWorkload): void {
  if (cmd.startsWith('ambient-')) {
    void setAmbient(row, cmd === 'ambient-on' ? 'ambient' : cmd === 'ambient-none' ? 'none' : '')
    return
  }
  if (cmd.startsWith('l7-')) {
    if (cmd === 'l7-create') { void goCreateWaypoint(); return }
    if (cmd === 'l7-none') { void setL7(row, USE_WAYPOINT_NONE); return }
    if (cmd === 'l7-follow') { void setL7(row, ''); return }
    void setL7(row, cmd.slice('l7-use:'.length))   // l7-use:<waypoint 名>
    return
  }
  switch (cmd) {
    case 'yaml': openYaml(row); break
    case 'logs': void openLogs(row); break
    case 'edit': if (!isOpManaged(row)) goEditor(row.name); break
    case 'scale': openScale(row); break
    case 'rollback': openRollback(row); break
    case 'observability': void openObservability(row); break
    case 'addHpa':
      if (!canCreateHpa(perm.has)) return
      // 传小写原值 kind，编辑器 canonicalKey 统一小写 + KIND_CAP 还原大写
      router.push({ name: 'hpa-editor', query: { targetKind: row.kind, targetName: row.name } })
      break
    case 'pause': togglePause(row, true); break
    case 'resume': togglePause(row, false); break
    case 'delete': onDelete(row); break
  }
}

// ---------- 上下文联动：顶栏 chip 变化或 ready false→true 时刷新（恢复的持久化选择字段不变、只有 ready 翻真，必须 watch） ----------
onMounted(() => {
  void load()
  void refresh()
})
watch(
  [() => [state.tenantId, state.clusterId, state.namespace], ready],
  () => {
    if (ready.value) void refresh()
  },
)

const contextDesc = computed(() => {
  if (!ready.value) return '请在顶栏选择租户 / 集群 / 命名空间'
  return `${currentTenant.value?.name ?? ''} · ${currentCluster.value?.clusterName ?? ''} / ${state.namespace}`
})

// 命令面板（Ctrl+K）页内功能：路由 meta.actions 的落点，条件与页面上对应按钮的禁用条件一致
usePaletteAction({
  create: { run: () => goEditor(null), ready: () => canCreate.value && ready.value },
})
</script>

<template>
  <div>
    <PageHeader title="工作负载" >
      <el-button v-if="canCreate" type="primary" :disabled="!ready" @click="goEditor(null)">创建工作负载</el-button>
    </PageHeader>

    <AdmissionFailure v-if="rolloutError && !imgVisible" :message="rolloutError.message" :scope="ctxParams"
      :context="'镜像更新 · ' + rolloutError.name" />
    <div v-if="ready" class="panel table-panel">
      <div class="field-pair">
        <div class="kind-filter">
          <el-radio-group v-model="kindFilter" >
            <el-radio-button size="small" v-for="k in KINDS" :key="k.value" :value="k.value">{{ k.label }}</el-radio-button>
          </el-radio-group>
        </div>
        <div class="toolbar-right">
          <el-checkbox v-model="onlyUnhealthy">只看不健康</el-checkbox>
          <el-input v-model="keyword" placeholder="按名称搜索…" clearable :prefix-icon="Search" class="search-input" />
          <el-button :icon="Refresh" circle :disabled="!ready" @click="refresh" />
        </div>
      </div>

      <EmptyState
        v-if="onlyUnhealthy && filtered.length === 0 && list.length > 0 && !loading"
        title="没有不健康的工作负载"
        description="该命名空间下的 Deployment / StatefulSet 副本都已就绪。取消「只看不健康」可看全部。"
      />
      <EmptyState
        v-else-if="filtered.length === 0 && !loading"
        title="该命名空间下暂无工作负载"
        :description="
          canCreate
            ? '点击右上「创建工作负载」新建 Deployment / StatefulSet / DaemonSet。'
            : '当前账号在该租户内没有创建工作负载的权限，只能查看。'
        "
      />
      <el-table v-else v-loading="loading || !ready" :data="filtered" stripe>
        <el-table-column label="类型" width="110">
          <template #default="{ row }">
            <el-tag  :effect="tagLabel(row.kind)">{{ kindLabel(row.kind) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="名称" min-width="196">
          <template #default="{ row }">
            <code class="res-name name-link" @click="goDetail(row.name)">{{ row.name }}</code>
            <AppOwnerLink v-if="appIdOf(row.labels)" :app-id="appIdOf(row.labels)" :cluster-id="state.clusterId" :tenant-id="state.tenantId" />
            <!-- 平台托管（中间件实例 / 平台组件）：标出具体是哪个实例；否则是普通 Operator/控制器属主 -->
            <ManagedOwnerTag v-if="isManaged(row)" :row="row" :cluster-id="state.clusterId" :tenant-id="state.tenantId" />
            <el-tooltip v-else-if="isOpManaged(row)" :content="opTip(row)" placement="top">
              <el-tag type="warning" size="small" effect="plain" class="op-tag">{{ opLabel(row) }}</el-tag>
            </el-tooltip>
            <el-tag v-if="row.kind === 'deployment' && row.paused" type="info" size="small" effect="plain" class="op-tag">已暂停</el-tag>
            <el-tooltip v-if="hpaNameOf(row)" :content="`已绑定 HPA「${hpaNameOf(row)}」`" placement="top">
              <el-tag type="success" size="small" effect="plain" class="op-tag">HPA</el-tag>
            </el-tooltip>
            <div v-if="row.exposedServices.length" class="expose-ports">
              <div class="expose-line">
                <span v-for="(line, i) in exposeLines(row)" :key="i">
                  {{ line.port }}:
                  <!-- 点 nodePort 直连：host = 集群里第一个 Ready 且有 IP 的节点（NodePort 每台节点都生效）。
                       拿不到节点地址（无权限/集群不可达）时保持纯文本，不做"点了没反应"的假链接。 -->
                  <el-tooltip v-if="linkable(line.nodePort)"
                              :content="`在新窗口打开 http://${addr.defaultHost}:${line.nodePort}（节点 ${hostNode?.name ?? ''}）`"
                              placement="top">
                    <span class="name-link np-link" @click="openNodePort(line.nodePort)">
                      {{ line.nodePort }}<el-icon class="np-icon"><TopRight /></el-icon>
                    </span>
                  </el-tooltip>
                  <span v-else>{{ line.nodePort }}</span>
                </span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="镜像" min-width="284">
          <template #default="{ row }">
            <div v-for="(c, i) in containerRows(row)" :key="i" class="img-row">
              <span v-if="c.name" class="img-container">{{ c.name }}</span>
              <code class="res-name img-cell">{{ c.image }}</code>
              <!-- 改这一个容器的镜像（直接发版）。op 管理的不给点：改了上游下一次 reconcile 就改回去 -->
              <el-tooltip v-if="c.name" content="改这个容器的镜像（触发滚动更新）" placement="top">
                <el-icon class="img-edit" :class="{ disabled: !canWrite || isOpManaged(row) }"
                         @click="canWrite && !isOpManaged(row) && openImageEdit(row, c.name!, c.image)">
                  <EditPen />
                </el-icon>
              </el-tooltip>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="副本" width="70">
          <template #default="{ row }">
            <el-button v-if="canWrite && !isOpManaged(row) && row.kind !== 'daemonset'" link type="primary"
                       :aria-label="'调整 ' + row.name + ' 副本数'" @click.stop="openScale(row)">{{ replicasText(row) }} ✎</el-button>
            <span v-else>{{ replicasText(row) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="138">
          <template #default="{ row }">
            <StatusBadgeTip :label="workloadStatus(row.kind, row.replicas, row.readyReplicas, row.statusReason).label" :type="workloadStatus(row.kind, row.replicas, row.readyReplicas, row.statusReason).type" :reason="row.statusReason" />
            <AdmissionFailure compact :scope="ctxParams" :message="row.statusReason" :terminating="row.terminatingReplicas" :context="row.name" />
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="160">
          <template #default="{ row }">
            <div class="age-cell">
              <div>{{ fmtDate(row.creationTime) }}</div>
              <div class="muted">{{ fmtAge(row.creationTime) }}</div>
            </div>

          </template>
        </el-table-column>
        <!-- 服务网格（B3 §11.4）：两个显式开关，放在行操作栏（与「⋯」并列），**不入**行操作下拉。
             「关」写的是 none（显式排除），不是"跟随" —— 回去跟随要在编辑器里选，这样列表上的关只有一个含义。
             三态（跟随 / 纳入 / 排除、L7 的 waypoint 名）挤在一列里放不下完整措辞，故把完整状态挂 tooltip。 -->
        <el-table-column label="操作" width="64" fixed="right">
          <template #default="{ row }">
            <el-dropdown trigger="click" @command="(cmd: string) => onRowCommand(cmd, row)">
              <el-button link type="primary" :icon="MoreFilled"
                         :loading="logsBusy === row.name || observabilityBusy === row.name" />
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="edit" :disabled="!canWrite || !perm.has(pageCodes.workload.edit) || isOpManaged(row)">编辑</el-dropdown-item>
                  <el-dropdown-item v-if="row.kind === 'deployment'" :command="row.paused ? 'resume' : 'pause'" :disabled="!canWrite || isOpManaged(row)">
                    {{ row.paused ? '恢复更新' : '暂停更新' }}
                  </el-dropdown-item>
                  <el-dropdown-item v-if="row.kind !== 'daemonset'" command="scale" :disabled="!canWrite || isOpManaged(row)">伸缩</el-dropdown-item>
                  <!-- 回滚：选一个历史版本，把它的 pod template 覆盖回工作负载本身。op 管理的不给（同上） -->
                  <el-dropdown-item command="rollback" :disabled="!canWrite || isOpManaged(row)">回滚</el-dropdown-item>
                  <el-dropdown-item v-if="row.kind !== 'daemonset' && !hpaNameOf(row) && canCreateHpa(perm.has)" command="addHpa">添加 HPA</el-dropdown-item>
                  <!-- 可观测：写 pod template 的注入注解 / OTEL_SERVICE_NAME（共享 tenant:workload:update）。
                       集群没开 OTel 采集栈时仍可进入（已开启的要能关掉），弹窗里只锁「从关到开」 -->
                  <el-dropdown-item command="observability" :disabled="!canWrite || isOpManaged(row)">
                    可观测{{ !otelAvailable ? '（仅可关闭）' : components.warning('otel-collection') ? '（降级）' : '' }}
                  </el-dropdown-item>
                  <el-dropdown-item v-if="!otelAvailable" disabled>
                    {{ otelReason }}
                  </el-dropdown-item>
                  <el-dropdown-item command="yaml">Yaml</el-dropdown-item>
                  <!-- 日志：只读动作，紧挨 Yaml 排在只读这一组。点它要先取 Pod（两次往返，见 openLogs），
                       期间「⋯」转圈 —— 否则这一两秒里"点了没反应"，人会再点一次。 -->
                  <el-dropdown-item command="logs">日志</el-dropdown-item>

                  <!-- 服务网格（B3 §11.4）：两态开关表达不了三态（跟随 / 纳入 / 排除），故用带当前态的菜单项。
                       禁用项只作分组标题，把"当前是什么"写在标题里；下面是可点的目标态（当前态不出现在列表里）。
                       「关」一律写 none（显式排除），回到跟随是单独一项 —— 两者的区别对使用者是有意义的。 -->
                  <template v-if="meshAvailable || ambientLabel(row) || waypointLabel(row)">
                    <el-dropdown-item divided disabled>ambient 流量 · {{ ambientStateText(row) }}</el-dropdown-item>
                    <el-dropdown-item v-if="!meshAvailable" disabled>{{ meshReason }}（仅可关闭）</el-dropdown-item>
                    <el-dropdown-item v-else-if="components.warning('ambient-mesh')" disabled>
                      <span style="max-width: 320px; white-space: normal; line-height: 1.5; color: var(--el-color-warning)" role="status">{{ components.warning('ambient-mesh') }}</span>
                    </el-dropdown-item>
                    <el-dropdown-item v-if="meshAvailable && ambientLabel(row) !== 'ambient'" command="ambient-on" :disabled="!meshEditable(row)">纳入 ambient</el-dropdown-item>
                    <el-dropdown-item v-if="ambientLabel(row) !== 'none'" command="ambient-none" :disabled="!meshEditable(row)">排除出 mesh（none）</el-dropdown-item>
                    <el-dropdown-item v-if="ambientLabel(row)" command="ambient-follow" :disabled="!meshEditable(row)">回到跟随命名空间</el-dropdown-item>

                    <el-dropdown-item divided disabled>L7 流量 · {{ l7StateText(row) }}</el-dropdown-item>
                    <!-- 只列能承接 Pod 流量的候选：不匹配的既不可选、也不作为条目出现（只在"一个都不能选"时给一句说明） -->
                    <el-dropdown-item
                      v-for="r in (meshAvailable ? waypointAlternatives(row) : [])" :key="r.name"
                      :command="`l7-use:${r.name}`" :disabled="!meshEditable(row)"
                    >经过 waypoint「{{ r.name }}」（{{ r.waypointFor }}）</el-dropdown-item>
                    <el-dropdown-item v-if="waypointOptions.length && !hasUsableWaypoint" disabled>本命名空间的 waypoint 都不处理 Pod 流量（waypoint-for 需为 workload 或 all）</el-dropdown-item>
                    <el-dropdown-item v-if="meshAvailable && !waypointOptions.length && !waypointLabel(row)" command="l7-create" :disabled="!meshEditable(row)">创建 waypoint Gateway…</el-dropdown-item>
                    <el-dropdown-item v-if="waypointLabel(row) && waypointLabel(row) !== USE_WAYPOINT_NONE" command="l7-none" :disabled="!meshEditable(row)">不使用 waypoint（none）</el-dropdown-item>
                    <el-dropdown-item v-if="waypointLabel(row)" command="l7-follow" :disabled="!meshEditable(row)">回到跟随命名空间</el-dropdown-item>
                  </template>
                  <el-dropdown-item v-else divided disabled>服务网格 · {{ meshReason }}</el-dropdown-item>

                  <el-dropdown-item divided style="color: var(--el-color-danger)" v-if="perm.has(apiCodes.workloadDelete)" command="delete" :disabled="isOpManaged(row)">删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <WorkloadScaleDialog :key="JSON.stringify([state.tenantId,state.clusterId,state.namespace])" ref="scaleDialog" @saved="refresh" />

    <!-- YAML 只读 -->
    <el-drawer v-model="yamlVisible" :title="`YAML · ${yamlRow?.name ?? ''}`" size="640px">
      <YamlBlock v-if="yamlText" :yaml="yamlText" />
      <div v-else class="muted">加载中…</div>
    </el-drawer>

    <!-- 改镜像（直接发版：只改这一个容器的 image） -->
    <el-dialog v-model="imgVisible" :title="`改镜像 · ${imgForm.row?.name ?? ''}`" width="760px">
      <AdmissionFailure v-if="rolloutError" :scope="ctxParams" :message="rolloutError.message" :context="rolloutError.name" />
      <el-form label-width="72px">
        <el-form-item label="容器">
          <code class="res-name">{{ imgForm.containerName }}</code>
        </el-form-item>
        <el-form-item label="镜像">
          <el-autocomplete v-model="imgForm.image"
                           :fetch-suggestions="fetchImageSuggestions"
                           placeholder="如 nginx:1.27 或 registry.example.com/app"
                           style="width: 100%"
                           @keyup.enter="submitImage">
            <!-- 候选项由 el-autocomplete 自己渲染（它按 index 建 key），
                 所以「两条连接返回同一个串」不会重复 key、也不会丢行。
                 这里只负责把 value 与来源连接名摆出来。 -->
            <template #default="{ item }">
              <div class="suggest-row">
                <span class="suggest-value">{{ item.value }}</span>
                <span class="suggest-source">{{ item.connectionName }}</span>
              </div>
            </template>
          </el-autocomplete>
        </el-form-item>
      </el-form>
      <div class="dialog-hint">
        只改这一个容器的镜像，其余字段取线上现值回写。改的是 pod template → 控制器会滚一次新版本
        （存量 Pod 逐步替换）。
      </div>
      <template #footer>
        <el-button @click="imgVisible = false">取消</el-button>
        <el-button type="primary" :loading="imgSaving" @click="submitImage">提交</el-button>
      </template>
    </el-dialog>

    <!-- 工作负载级日志：勾选若干 Pod → 一条带 [pod/<pod>/<容器>] 前缀的流（与详情页同一个弹窗）。
         `v-if="ready"`：上下文没载入时 ctxParams 三级都是 null，灌进弹窗的必要 prop 只会刷 dev 警告；
         而且没有上下文本来也没有日志可看。 -->
    <WorkloadLogsDialog
      v-if="ready"
      v-model="logsVisible"
      :pods="logsPods"
      :tenant-id="ctxParams.tenantId"
      :cluster-id="ctxParams.clusterId"
      :namespace="ctxParams.namespace"
    />

    <!-- 回滚（选历史版本） -->
    <WorkloadRollbackDialog v-model="rollbackVisible" :row="rollbackRow" :ctx="ctxParams" @done="refresh" />

    <!-- OTel 可观测接入：与详情页同一个弹窗组件（只改注入注解 / OTEL_SERVICE_NAME） -->
    <WorkloadObservabilityDialog
      v-if="observabilityVisible && observabilityRow && observabilityDetail"
      :visible="observabilityVisible"
      :workload-name="observabilityRow.name"
      :kind="observabilityRow.kind"
      :tenant-id="ctxParams.tenantId"
      :cluster-id="ctxParams.clusterId"
      :namespace="ctxParams.namespace"
      :annotations="observabilityDetail.podTemplate?.annotations"
      :containers="observabilityContainers"
      :file-log-directory="observabilityLogDirectory"
      :otel-available="otelAvailable"
      :otel-unavailable-reason="otelReason"
      :otel-warning="components.warning('otel-collection')"
      :logs-available="otelLogsAvailable"
      :logs-unavailable-reason="otelLogsReason"
      :logs-warning="components.warning('otel-logs')"
      @update:visible="observabilityVisible = $event"
      @saved="refresh"
    />
  </div>
</template>

<style scoped>
.kind-filter { min-width: 0; }
.kind-filter :deep(.el-radio-group) { row-gap: 6px; }
.row-caret {
  margin-left: 2px;
  vertical-align: -2px;
}
.res-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 14px;
  color: var(--text-1);
}
.name-link {
  cursor: pointer;
  color: var(--accent);
}
.name-link:hover {
  text-decoration: underline;
}
.op-tag {
  margin-left: 6px;
  vertical-align: middle;
}
.expose-ports {
  margin-top: 4px;
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.expose-line {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12px;
  color: var(--text-3);
  line-height: 1.4;
}
/* nodePort 直连链接：与名称同为可点样式，另带一个「新窗口」小图标 */
.np-link {
  white-space: nowrap;
}
.np-icon {
  margin-left: 2px;
  vertical-align: -2px;
  font-size: 11px;
}
.img-row {
  display: flex;
  align-items: center;
  gap: 8px;
  line-height: 1.6;
}
.img-container {
  color: var(--text-3);
  font-size: 12px;
  min-width: 64px;
}
.img-edit {
  flex: none;
  cursor: pointer;
  color: var(--accent);
  font-size: 13px;
}
.img-edit.disabled {
  cursor: not-allowed;
  color: var(--text-3);
  opacity: 0.6;
}
.dialog-hint {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--panel-hover);
  border: 1px solid var(--border);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-2);
}
.img-cell {
  display: inline-block;
  overflow-wrap: anywhere;
  font-size: 13px;
}
.muted {
  color: var(--text-3);
}
.age-cell {
  line-height: 1.5;
}
.field-pair {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.toolbar-right {
  display: flex;
  flex-wrap: wrap;
  max-width: 100%;
  align-items: center;
  gap: 8px;
}
.search-input {
  width: 240px;
  max-width: 100%;
}
@media (max-width: 540px) {
  .toolbar-right { width: 100%; }
  .toolbar-right .search-input { flex: 1 1 130px; }
}

/* 镜像补全下拉：左侧完整镜像串（长了省略号截断），右侧来源连接名 */
.suggest-row {
  display: flex;
  align-items: center;
  gap: 16px;
  min-width: 0;
}

.suggest-value {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.suggest-source {
  flex: none;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Refresh } from '@element-plus/icons-vue'
import { namespaceApi } from '@/api'
import type { K8sLimitRange, K8sLimitRangeItem, K8sNamespaceStatEntry, K8sQuotaState, K8sResourceQuota, K8sResourceQuotaUsed, NamespaceView, ResourcePair } from '@/types'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadgeTip from '@/components/StatusBadgeTip.vue'
import KvTags from '@/components/KvTags.vue'
import NamespaceMetricsPanel from '@/components/namespace/NamespaceMetricsPanel.vue'
import NamespaceGpuQuota from '@/components/namespace/NamespaceGpuQuota.vue'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { fmtDate } from '@/utils/format'
import { formatQuantity } from '@/utils/quantity'
import YamlBlock from '@/components/YamlBlock.vue'
import CountCard from '@/components/overview/CountCard.vue'
import StatusCards from '@/components/overview/StatusCards.vue'
import CapacityBullet from '@/components/overview/CapacityBullet.vue'
import InventoryStrip, { type InventoryItem } from '@/components/overview/InventoryStrip.vue'
import { podSegments, segmentsOf, workloadSegments } from '@/components/overview/labels'
import type { ScopeSummary } from '@/types/overview'

const summary = ref<ScopeSummary | null>(null)

const route = useRoute()
const router = useRouter()

// ---- 平台上下文：集群级，无租户（刻意不用 stores/context.ts 的租户优先单例）----
// 上下文只来自 URL（从命名空间列表进来时带 clusterId/name）：本页不提供集群下拉，
// 换集群请回列表重新进入——详情页的语义是「某个集群里的某个命名空间」，不是集群选择器。
const clusterId = computed(() => (route.query.clusterId as string) || '')
const permissions = usePermission()
const canManageGpu = computed(() => permissions.ready && permissions.platformRoles.length > 0 && permissions.has(apiCodes.clusterManage))
const gpuQuotaRef = ref<InstanceType<typeof NamespaceGpuQuota> | null>(null)
const name = computed(() => (route.query.name as string) || '')
/** 计数卡跳转前把顶栏切到本命名空间（列表页按顶栏取数） */
const nsScope = computed(() => ({ clusterId: clusterId.value, namespace: name.value }))
const ready = computed(() => !!clusterId.value && !!name.value)

// ---- 数据（quota / limitrange / yaml 均为懒加载 tab）----
const ns = ref<NamespaceView | null>(null)
const quota = ref<K8sResourceQuota | null>(null)
/**
 * 命名空间快照切片（/namespace/stat/get）：概览 tab 的 requests.cpu / requests.memory 两行与配额三态徽标。
 * 与租户概览面板、集群「资源明细」同源（同一份后端采样切片）——这三处这两个 key 与状态从此一致。
 * 与 quota（完整 ResourceQuota 对象）**分开**：quota 是编辑器读取面（配额 tab 逐字仍读它），stat 只是展示面。
 */
const stat = ref<K8sNamespaceStatEntry | null>(null)
const lr = ref<K8sLimitRange | null>(null)
const yamlText = ref('')
const loading = ref(false)
const tabLoading = ref(false)
const statLoading = ref(false)
const loadError = ref(false)

const activeTab = ref(route.query.tab === 'quota' || route.query.tab === 'limitrange' ? route.query.tab : 'overview')
const quotaLoaded = ref(false)
const statLoaded = ref(false)
const statError = ref(false)
const lrLoaded = ref(false)
const yamlLoaded = ref(false)
/** 受保护系统命名空间：写操作被后端拒，配额/限制范围降级为「不可修改」空态 */
const isProtected = computed(() => ns.value != null && ns.value.editable === false)

/** 概览页监控指标面板（4 图）；随「立即刷新」一起重取 */
const metricsRef = ref<InstanceType<typeof NamespaceMetricsPanel> | null>(null)

const lrItems = computed<K8sLimitRangeItem[]>(() => lr.value?.limits ?? [])
const lrMultiple = computed(() => lr.value?.multiple === true)

const MULTIPLE_QUOTA_TIP = '该命名空间存在多份 ResourceQuota，平台仅管理名为 default 的这份，建议自行收敛'
const MULTIPLE_LR_TIP = '该命名空间存在多份 LimitRange，平台仅管理名为 default 的这份，建议自行收敛'

// ---- 加载 ----
async function refresh(): Promise<void> {
  if (!ready.value) return
  const cid = clusterId.value
  const target = name.value
  loading.value = true
  try {
    const detail = await namespaceApi.get(cid, target)
    if (cid !== clusterId.value || target !== name.value) return
    ns.value = detail
    // 命名空间本体或上下文变化 → 清空并重置全部懒加载 tab
    quota.value = null
    stat.value = null
    lr.value = null
    yamlText.value = ''
    quotaLoaded.value = statLoaded.value = lrLoaded.value = yamlLoaded.value = false
    statError.value = false
    // 受保护系统命名空间：写操作端点会拒，跳过 quota/limitrange（及只需展示的 stat）加载 → 模板渲染「不可修改」空态而非永远「加载中…」
    if (isProtected.value) {
      quotaLoaded.value = true
      statLoaded.value = true
      lrLoaded.value = true
    }
    loadError.value = ns.value == null
    summary.value = null
    if (!loadError.value) {
      // 计数卡独立降级：失败只是不显示这一行
      namespaceApi.summary(cid, target)
        .then((s) => { if (cid === clusterId.value && target === name.value) summary.value = s })
        .catch(() => { /* 不影响其它段 */ })
    }
    if (!loadError.value) await loadActiveTab()
  } catch {
    if (cid === clusterId.value && target === name.value) loadError.value = true
  } finally {
    loading.value = false
  }
}

async function loadQuota(): Promise<void> {
  if (!ready.value) return
  // 受保护系统命名空间：后端会拒，直接跳过
  if (isProtected.value) { quotaLoaded.value = true; return }
  const cid = clusterId.value
  const target = name.value
  tabLoading.value = true
  try {
    const res = await namespaceApi.quotaGet(cid, target)
    if (cid === clusterId.value && target === name.value) {
      quota.value = res
      quotaLoaded.value = true
    }
  } catch {
    // 兜底：任何未来失败都降级为「读取失败」空态，而非永远「加载中…」
    quotaLoaded.value = true
  } finally {
    tabLoading.value = false
  }
}

/**
 * 命名空间快照切片（概览 tab 的 cpu/mem 两行 + 配额三态徽标）。
 * 只读端点（须 platform:allocation:list），与配额/限制范围不同 —— 受保护 ns 也开放（同监控面板），
 * 但模板在 isProtected 分支整段替换为「不可修改」，故这里对受保护 ns 直接短路，省一次无意义的调用。
 * 失败降级独立：只影响 cpu/mem 两行与徽标，**不影响** pods 行（来自 quota 完整对象）与配额 tab。
 */
async function loadStat(): Promise<void> {
  if (!ready.value) return
  if (isProtected.value) { statLoaded.value = true; return }
  const cid = clusterId.value
  const target = name.value
  statLoading.value = true
  try {
    const res = await namespaceApi.statGet(cid, target)
    if (cid === clusterId.value && target === name.value) {
      stat.value = res
      statError.value = false
      statLoaded.value = true
    }
  } catch {
    // 兜底：降级为「—」+ 可重试提示，而非永远「加载中…」
    if (cid === clusterId.value && target === name.value) {
      stat.value = null
      statError.value = true
      statLoaded.value = true
    }
  } finally {
    statLoading.value = false
  }
}

async function loadLimitRange(): Promise<void> {
  if (!ready.value) return
  // 受保护系统命名空间：后端会拒，直接跳过
  if (isProtected.value) { lrLoaded.value = true; return }
  const cid = clusterId.value
  const target = name.value
  tabLoading.value = true
  try {
    const res = await namespaceApi.limitrangeGet(cid, target)
    if (cid === clusterId.value && target === name.value) {
      lr.value = res
      lrLoaded.value = true
    }
  } catch {
    // 兜底：任何未来失败都降级为「读取失败」空态，而非永远「加载中…」
    lrLoaded.value = true
  } finally {
    tabLoading.value = false
  }
}

async function loadYaml(): Promise<void> {
  if (!ready.value) return
  const cid = clusterId.value
  const target = name.value
  tabLoading.value = true
  try {
    const text = await namespaceApi.yaml(cid, target)
    if (cid === clusterId.value && target === name.value) {
      yamlText.value = text ?? ''
      yamlLoaded.value = true
    }
  } catch {
    /* 拦截器已提示 */
  } finally {
    tabLoading.value = false
  }
}

/** 进入 / 重拉当前 tab 的数据。概览 = 快照切片（cpu/mem 两行 + 徽标）+ 配额完整对象（pods 行，R16：不丢这一行） */
function loadActiveTab(): Promise<void> {
  const tab = activeTab.value
  if (tab === 'quota' && !quotaLoaded.value) return loadQuota()
  if (tab === 'limitrange' && !lrLoaded.value) return loadLimitRange()
  if (tab === 'yaml' && !yamlLoaded.value) return loadYaml()
  if (tab === 'overview') {
    const tasks: Promise<void>[] = []
    if (!statLoaded.value) tasks.push(loadStat())
    if (!quotaLoaded.value) tasks.push(loadQuota())
    return Promise.all(tasks).then(() => undefined)
  }
  return Promise.resolve()
}

watch(activeTab, () => { void loadActiveTab() })

function goBack(): void {
  router.push('/namespaces')
}

/** 「立即刷新」：本体 + 懒加载 tab + 概览监控指标一起重取 */
function refreshAll(): void {
  void refresh()
  void metricsRef.value?.refresh()
  void gpuQuotaRef.value?.refresh()
}

function goEditor(tab: 'overview' | 'quota' | 'limitrange'): void {
  void router.push({ name: 'namespace-editor', query: { clusterId: clusterId.value, name: name.value, tab } })
}

// ---- 展示辅助 ----
/** 基础单位数值 → 展示文本（cpu=核、memory=字节、count=整数）；空值 → '—' */
function numText(v: number | null | undefined, kind: 'cpu' | 'memory' | 'count'): string {
  if (v == null) return '—'
  return formatQuantity(v, kind) || '—'
}

/** ResourcePair（cpu/memory）单维度 → 展示文本 */
function pairText(pair: ResourcePair | null | undefined, kind: 'cpu' | 'memory'): string {
  return numText(pair?.[kind], kind)
}

function phaseType(phase?: string | null): 'success' | 'warning' | 'info' {
  if (phase === 'Active') return 'success'
  if (phase === 'Terminating') return 'warning'
  return 'info'
}

// ---- 资源配额表格：6 行，顺序 = 后端 MODELED_HARD_KEYS ----
type QuotaKind = 'cpu' | 'memory' | 'count'
interface QuotaRowDef { key: keyof K8sResourceQuota & keyof K8sResourceQuotaUsed; label: string; kind: QuotaKind }
const QUOTA_ROWS: QuotaRowDef[] = [
  { key: 'pods', label: 'pods', kind: 'count' },
  { key: 'limitsCpu', label: 'limits.cpu', kind: 'cpu' },
  { key: 'limitsMemory', label: 'limits.memory', kind: 'memory' },
  { key: 'requestsCpu', label: 'requests.cpu', kind: 'cpu' },
  { key: 'requestsMemory', label: 'requests.memory', kind: 'memory' },
  { key: 'persistentVolumeClaims', label: 'persistentvolumeclaims', kind: 'count' },
]

interface QuotaRow {
  key: string
  label: string
  usedText: string
  hardText: string
  percent: number | null
  over: boolean
}

/** 使用率 = used / hard × 100（1 位小数）；hard 缺失或 ≤0 → null（显示 —） */
function usagePercent(used: number | null, hard: number | null): number | null {
  if (used == null || hard == null || hard <= 0) return null
  return Math.round((used / hard) * 1000) / 10
}

const quotaRows = computed<QuotaRow[]>(() => {
  const q = quota.value
  if (!q) return []
  const used = q.used ?? null
  return QUOTA_ROWS.map((def) => {
    const hard = q[def.key] ?? null
    const u = used?.[def.key] ?? null
    const percent = usagePercent(u, hard)
    return {
      key: def.key as string,
      label: def.label,
      usedText: numText(u, def.kind),
      hardText: numText(hard, def.kind),
      percent,
      over: percent != null && percent > 100,
    }
  })
})

/** 概览「用量摘要」只留 Pod 配额：CPU / 内存已在上方「资源与配额」子弹图里（读同一份快照切片 stat；pods 行读完整 ResourceQuota 对象） */
const overviewUsageRows = computed<QuotaRow[]>(() => quotaRows.value.filter((r) => r.key === 'pods'))

/** 本命名空间的快照切片（子弹图 / 清单条用） */
const nsStat = computed(() => stat.value?.snapshot.stat ?? null)
const nsBullets = computed(() => {
  const s = nsStat.value
  if (!s) return []
  return [
    { key: 'cpu-req', label: 'CPU requests', unit: 'core' as const, hard: s.quotaCpuHard ?? null, qUsed: s.quotaCpuUsed ?? null, sum: s.cpuRequest ?? null, sumName: 'requests' },
    { key: 'mem-req', label: '内存 requests', unit: 'byte' as const, hard: s.quotaMemHard ?? null, qUsed: s.quotaMemUsed ?? null, sum: s.memRequest ?? null, sumName: 'requests' },
    { key: 'cpu-lim', label: 'CPU limits', unit: 'core' as const, hard: s.quotaLimitCpuHard ?? null, qUsed: s.quotaLimitCpuUsed ?? null, sum: s.cpuLimit ?? null, sumName: 'limits' },
    { key: 'mem-lim', label: '内存 limits', unit: 'byte' as const, hard: s.quotaLimitMemHard ?? null, qUsed: s.quotaLimitMemUsed ?? null, sum: s.memLimit ?? null, sumName: 'limits' },
  ]
})
const nsInventory = computed<InventoryItem[]>(() => {
  const s = nsStat.value
  if (!s) return []
  const scope = nsScope.value
  return [
    { label: 'Service', value: s.svcCount, to: '/resources/services', scope },
    { label: 'PVC', value: s.pvcCount, to: '/resources/pvcs', scope },
  ]
})

/** 概览用量摘要的加载态：切片或配额任一仍在首拉中都显示转圈（已加载过就不再转）。 */
const usageLoading = computed(() => (!statLoaded.value && statLoading.value) || (!quotaLoaded.value && tabLoading.value))

/**
 * 配额三档徽标的展示映射（**与租户概览面板 TenantOverviewPanel.quotaBadge 同一套措辞/标签类型**）：
 * OK 不显示（只标异常两档）；判定读后端 quotaState，前端不自行按 hard 是否为空判定。
 */
function quotaBadge(state?: K8sQuotaState | null): { text: string; type: 'danger' | 'warning' } | null {
  if (state === 'MISSING') return { text: '⚠ 无配额', type: 'danger' }
  if (state === 'PARTIAL') return { text: '⚠ 配额未覆盖 requests', type: 'warning' }
  return null
}

// ---- 限制范围：按类型分组（行 = max/min/default/defaultRequest，列 = cpu/memory）----
const LIMIT_FIELDS: { field: keyof Omit<K8sLimitRangeItem, 'type'>; label: string }[] = [
  { field: 'max', label: 'max' },
  { field: 'min', label: 'min' },
  { field: 'defaultValue', label: 'default' },
  { field: 'defaultRequest', label: 'defaultRequest' },
]
const LIMIT_TYPES = ['Container', 'PersistentVolumeClaim']

interface LimitRow { label: string; cpu: string; memory: string }
interface LimitSection { type: string; rows: LimitRow[] }

const limitSections = computed<LimitSection[]>(() => {
  const items = lrItems.value
  // 只展示平台建模的两类（Container / PersistentVolumeClaim）；集群里其它类型（Pod/ContainerFixed 等）
  // 由 overlay 原样保留，不在结构化表格呈现（完整内容见 YAML tab）
  return LIMIT_TYPES.map((type) => {
    const item = items.find((i) => i.type === type)
    const rows: LimitRow[] = []
    for (const def of LIMIT_FIELDS) {
      const pair = item?.[def.field]
      if (pair?.cpu == null && pair?.memory == null) continue // 整行无值 → 不展示
      rows.push({ label: def.label, cpu: pairText(pair, 'cpu'), memory: pairText(pair, 'memory') })
    }
    return { type, rows }
  })
})

// ---- 上下文联动 ----
onMounted(async () => {
  if (ready.value) await refresh()
})
// 同一路由复用时清空旧对象，再按完整命名空间上下文加载。
watch([clusterId, name], () => { ns.value = null; if (ready.value) void refresh() })
</script>

<template>
  <div v-loading="loading" class="ns-page">
    <PageHeader title="命名空间详情">
      <el-tooltip content="立即刷新" placement="bottom" :show-after="100">
        <el-button :icon="Refresh" circle size="small" :disabled="!ready" @click="refreshAll" />
      </el-tooltip>
      <el-button :disabled="!ns || !ns.editable" @click="goEditor('overview')">编辑</el-button>
      <el-button @click="goBack">返回</el-button>
    </PageHeader>

    <EmptyState v-if="!ready" title="缺少上下文" description="请从命名空间列表进入本页（需要集群与命名空间）。">
      <el-button type="primary" @click="goBack">返回列表</el-button>
    </EmptyState>
    <EmptyState v-else-if="loadError" title="加载失败" description="该命名空间可能已被删除，或所选集群下不存在。">
      <el-button type="primary" @click="goBack">返回列表</el-button>
    </EmptyState>

    <div v-else-if="ns" class="ns-detail panel">
      <el-tabs v-model="activeTab" class="ov-tabs">
        <!-- 概览：基本信息（左）+ 用量摘要（右） -->
        <el-tab-pane label="概览" name="overview">
          <!-- 计数卡（/namespace/summary）：块为 null = 无该读权限，不渲染 -->
          <template v-if="summary">
            <StatusCards>
              <CountCard :scope="nsScope" title="工作负载" kind="workload" :total="summary.workloads?.total ?? null" :segments="workloadSegments(summary.workloads?.total, summary.workloads?.unhealthy)" />
              <CountCard :scope="nsScope" title="Pod" kind="pod" :total="summary.pods?.total ?? null" :segments="podSegments(summary.pods)" />
              <CountCard :scope="nsScope" v-if="summary.applications" title="应用" kind="app" :total="summary.applications.total" :segments="segmentsOf('app', summary.applications)" />
              <CountCard :scope="nsScope" v-if="summary.middleware" title="中间件" kind="middleware" :total="summary.middleware.total" :segments="segmentsOf('middleware', summary.middleware)" />
              <CountCard :scope="nsScope" v-if="summary.pipelines" title="CI（最近一次运行）" kind="pipeline" :total="summary.pipelines.total" :segments="segmentsOf('pipeline', summary.pipelines)" />
              <CountCard :scope="nsScope" v-if="summary.alerts" title="告警触发中" kind="alert" :total="summary.alerts.total" :segments="segmentsOf('alert', summary.alerts)" />
            </StatusCards>
          </template>
          <!-- 资源与配额：清单条 + 配额子弹图（已用 / limits 对配额 hard；未配配额时按 requests / limits 画并明说） -->
          <section v-if="nsStat" class="info-card ns-cap">
            <div class="ns-cap-head">
              <h3 class="info-title ns-cap-title">资源与配额</h3>
              <InventoryStrip :items="nsInventory" />
            </div>
            <div class="ns-cap-grid">
              <!-- requests 对 requests 配额、limits 对 limits 配额（两条独立的线）；左列 CPU、右列内存 -->
              <CapacityBullet
                v-for="b in nsBullets" :key="b.key"
                :label="b.label" :unit="b.unit" :scale="b.hard" scale-name="配额"
                :filled="b.hard != null ? b.qUsed : b.sum"
                :filled-name="b.hard != null ? '配额已用' : b.sumName"
                :missing-text="`未配置${b.sumName}配额`"
              />
            </div>
          </section>
          <div class="overview-grid">
            <aside class="ov-side">
              <section class="info-card">
                <h3 class="info-title">基本信息</h3>
                <div class="info-name">{{ ns.name }}</div>
                <div class="info-rows">
                  <div class="info-row">
                    <span class="k">状态</span>
                    <StatusBadgeTip :label="ns.phase ?? '未知'" :type="phaseType(ns.phase)" />
                  </div>
                  <div class="info-row"><span class="k">描述</span><span class="v">{{ ns.description || '—' }}</span></div>
                  <div class="info-row col-row"><span class="k">标签</span><KvTags title="标签" :data="ns.labels ?? {}" /></div>
                  <!-- 服务网格（B3 §11.7）：把 istio 两个保留标签单列出来读 —— 它们在「标签」行里也有，
                       但裸键值看不出"纳入/排除/跟随"这层意思；此处与命名空间编辑器同一套措辞 -->
                  <div class="info-row">
                    <span class="k">服务网格</span>
                    <span class="v">
                      <template v-if="ns.dataplaneMode === 'ambient'">
                        <el-tag size="small" type="success" effect="light">已纳入 ambient</el-tag>
                      </template>
                      <template v-else-if="ns.dataplaneMode === 'none'">
                        <el-tag size="small" type="info" effect="light">显式排除（none）</el-tag>
                      </template>
                      <span v-else class="muted">未设（不纳入网格）</span>
                      <el-tag v-if="ns.useWaypoint" size="small" effect="plain" class="mesh-tag">
                        L7 · {{ ns.useWaypoint === 'none' ? '不使用 waypoint（none）' : `waypoint: ${ns.useWaypoint}` }}
                      </el-tag>
                    </span>
                  </div>
                  <div class="info-row">
                    <span class="k">来源</span>
                    <span class="v">
                      <el-tag v-if="ns.managedBy" size="small" type="primary" effect="light">平台创建</el-tag>
                      <span v-else>集群既有</span>
                    </span>
                  </div>
                  <div class="info-row">
                    <span class="k">已分配租户</span>
                    <span class="v">
                      <el-tag v-if="ns.allocatedTenantName" size="small" type="info">{{ ns.allocatedTenantName }}</el-tag>
                      <span v-else class="muted">未分配</span>
                    </span>
                  </div>
                  <div class="info-row"><span class="k">创建时间</span><span class="v">{{ fmtDate(ns.creationTimestamp) }}</span></div>
                </div>
              </section>

              <!-- 用量摘要：与基本信息同列（左）。cpu/mem 两行 + 徽标来自快照切片（stat），pods 行来自完整配额对象（quota）—— 两者分开降级 -->
              <section v-loading="usageLoading" class="info-card ov-usage">
                <h3 class="info-title">
                  用量摘要
                  <!-- 配额三档徽标：OK 不显示（只标异常两档）；判定读后端 quotaState -->
                  <el-tag v-if="quotaBadge(stat?.quotaState)" size="small" :type="quotaBadge(stat?.quotaState)!.type" class="quota-badge">
                    {{ quotaBadge(stat?.quotaState)!.text }}
                  </el-tag>
                </h3>
                <div v-if="isProtected" class="muted ov-na">受保护的系统命名空间，不可修改</div>
                <template v-else-if="statLoaded">
                  <div v-if="statError" class="muted usage-err">
                    requests 用量读取失败（cpu / 内存显示「—」）——pods 与配额编辑不受影响。
                    <el-button link type="primary" :icon="Refresh" @click="loadStat">重试</el-button>
                  </div>
                  <div class="info-rows">
                    <div v-for="r in overviewUsageRows" :key="r.key" class="info-row">
                      <span class="k">{{ r.label }}</span>
                      <span class="v">
                        <span :class="{ over: r.over }">{{ r.usedText }}</span>
                        <span class="muted"> / </span>{{ r.hardText }}
                        <span v-if="r.percent != null" class="muted" :class="{ over: r.over }">（{{ r.percent }}%）</span>
                      </span>
                    </div>
                  </div>
                  <div v-if="quotaLoaded && !quota" class="muted usage-hint">
                    该命名空间未配置 ResourceQuota（用量不受约束）。
                    <el-button link type="primary" @click="goEditor('quota')">设置配额</el-button>
                  </div>
                </template>
                <div v-else class="muted">加载中…</div>
              </section>
            </aside>

            <main class="ov-main">
              <!-- 监控指标：跨该命名空间全部 pod 聚合（只读，受保护 ns 同样开放） -->
              <NamespaceMetricsPanel ref="metricsRef" :cluster-id="clusterId" :namespace="name" />
            </main>
          </div>
        </el-tab-pane>

        <!-- 资源配额 -->
        <el-tab-pane label="资源配额" name="quota">
          <div v-loading="tabLoading" class="tab-body">
            <EmptyState v-if="isProtected" title="不可修改" description="受保护的系统命名空间，不可设置配额。" />
            <template v-else-if="quota">
              <el-alert v-if="quota?.multiple === true" :title="MULTIPLE_QUOTA_TIP" type="warning" :closable="false" show-icon class="mb-3" />
              <div class="list-head">
                <h3 class="info-title">资源配额（default）</h3>
                <el-button size="small" @click="goEditor('quota')">编辑配额</el-button>
              </div>
              <div class="obj-meta muted">
                resourceVersion <code class="mono">{{ quota?.resourceVersion ?? '—' }}</code>
                <span class="dot">·</span>
                创建于 {{ fmtDate(quota.creationTime) }}
              </div>
              <el-table :data="quotaRows" stripe size="small">
                <el-table-column label="约束项" min-width="180">
                  <template #default="{ row }"><code class="mono">{{ row.label }}</code></template>
                </el-table-column>
                <el-table-column label="已用" min-width="120">
                  <template #default="{ row }"><span :class="{ over: row.over }">{{ row.usedText }}</span></template>
                </el-table-column>
                <el-table-column label="上限" min-width="120">
                  <template #default="{ row }">{{ row.hardText }}</template>
                </el-table-column>
                <el-table-column label="使用率" min-width="110">
                  <template #default="{ row }">
                    <span :class="{ over: row.over }">{{ row.percent == null ? '—' : `${row.percent}%` }}</span>
                  </template>
                </el-table-column>
              </el-table>
            </template>
            <EmptyState v-else-if="quotaLoaded" title="未配置" description="该命名空间没有平台管理的 ResourceQuota（对象名 default）。">
              <el-button type="primary" @click="goEditor('quota')">设置配额</el-button>
            </EmptyState>
            <div v-else class="muted">加载中…</div>
          </div>
          <NamespaceGpuQuota v-if="activeTab === 'quota' && canManageGpu && !isProtected"
            ref="gpuQuotaRef" embedded :key="clusterId + '/' + name" :cluster-id="clusterId" :namespace="name" />
        </el-tab-pane>

        <!-- 限制范围 -->
        <el-tab-pane label="限制范围" name="limitrange">
          <div v-loading="tabLoading" class="tab-body">
            <EmptyState v-if="isProtected" title="不可修改" description="受保护的系统命名空间，不可设置限制范围。" />
            <template v-else>
              <el-alert v-if="lrMultiple" :title="MULTIPLE_LR_TIP" type="warning" :closable="false" show-icon class="mb-3" />
              <template v-if="lrLoaded && lr">
              <div class="list-head">
                <h3 class="info-title">限制范围（default）</h3>
                <el-button size="small" @click="goEditor('limitrange')">编辑限制范围</el-button>
              </div>
              <div class="obj-meta muted">
                resourceVersion <code class="mono">{{ lr?.resourceVersion ?? '—' }}</code>
                <span class="dot">·</span>
                创建于 {{ fmtDate(lr?.creationTime) }}
              </div>
              <section v-for="sec in limitSections" :key="sec.type" class="lr-section">
                <h4 class="lr-title">{{ sec.type }}</h4>
                <el-table v-if="sec.rows.length" :data="sec.rows" stripe size="small">
                  <el-table-column label="约束" min-width="200">
                    <template #default="{ row }"><code class="mono">{{ row.label }}</code></template>
                  </el-table-column>
                  <el-table-column label="cpu" min-width="140">
                    <template #default="{ row }">{{ row.cpu }}</template>
                  </el-table-column>
                  <el-table-column label="memory" min-width="140">
                    <template #default="{ row }">{{ row.memory }}</template>
                  </el-table-column>
                </el-table>
                <div v-else class="muted empty-line">未设置</div>
              </section>
            </template>
            <EmptyState v-else-if="lrLoaded" title="未配置" description="该命名空间没有平台管理的 LimitRange（对象名 default）。">
              <el-button type="primary" @click="goEditor('limitrange')">设置限制范围</el-button>
            </EmptyState>
            <div v-else class="muted">加载中…</div>
            </template>
          </div>
        </el-tab-pane>

        <!-- YAML -->
        <el-tab-pane label="YAML" name="yaml">
          <div v-loading="tabLoading">
            <YamlBlock v-if="yamlLoaded && yamlText" :yaml="yamlText" />
            <div v-else class="muted">加载中…</div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </div>

    <div v-else class="loading-tip">加载中…</div>
  </div>
</template>

<style scoped>
/* el-tabs 内容区默认 overflow: hidden：概览状态卡悬浮时上移 1px + 阴影，顶边和两侧会被裁掉。面板是 v-show 切换，放开不影响隐藏 */
.ov-tabs > :deep(.el-tabs__content) {
  overflow: visible;
}
.ns-page { height: 100%; display: flex; flex-direction: column; overflow: hidden; }
.ns-detail {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 8px 16px 16px;
}
.panel { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; }

/* 概览 tab：基本信息（左，窄）+ 用量摘要（右）；小分辨率上下堆叠 */
.ns-cap { margin-bottom: 16px; }
.ns-cap-head { display: flex; align-items: baseline; gap: 16px; flex-wrap: wrap; margin-bottom: 14px; }
.info-title.ns-cap-title { margin: 0; }
.ns-cap-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 28px; }
@media (max-width: 900px) { .ns-cap-grid { grid-template-columns: minmax(0, 1fr); } }
.overview-grid {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.ov-side, .ov-main { min-width: 0; }
.ov-usage { margin-top: 16px; }
@media (max-width: 960px) {
  .overview-grid { grid-template-columns: 1fr; }
}
.info-card { padding: 16px; background: var(--panel); border: 1px solid var(--border); border-radius: 10px; }
.info-title { margin: 0 0 12px; font-size: 13px; font-weight: 700; letter-spacing: .04em; color: var(--text-2); }
.info-name { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 16px; font-weight: 600; color: var(--text-1); word-break: break-all; margin-bottom: 14px; }
.info-rows { display: flex; flex-direction: column; gap: 12px; }
.info-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 13px; }
.info-row.col-row { flex-direction: column; align-items: flex-start; gap: 6px; }
.info-row .k { color: var(--text-3); flex-shrink: 0; }
.info-row .v { color: var(--text-1); text-align: right; word-break: break-all; }
.col-row .v { text-align: left; width: 100%; }
.mono { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 12.5px; }
.mesh-tag { margin-left: 6px; }
.muted { color: var(--text-3); }
/* 超量（>100%）标红 */
.over { color: var(--danger); font-weight: 600; }

.tab-body { padding: 4px 0; }
.mb-3 { margin-bottom: 12px; }
.list-head { display: flex; align-items: baseline; justify-content: space-between; margin-bottom: 10px; }
.list-head .info-title { margin: 0; }
.obj-meta { font-size: 12px; margin: -4px 0 10px; }
.obj-meta .dot { margin: 0 6px; }
.lr-section { margin-bottom: 18px; }
.lr-title { margin: 0 0 8px; font-size: 12.5px; font-weight: 700; color: var(--text-2); }
.empty-line { font-size: 13px; }

.loading-tip { padding: 48px; text-align: center; font-size: 13px; color: var(--text-3); }
.ov-na { padding: 24px 0; font-size: 13px; }
.quota-badge { margin-left: 6px; vertical-align: middle; }
.usage-err { font-size: 12.5px; margin-bottom: 8px; }
.usage-hint { font-size: 12.5px; margin-top: 10px; }
</style>

<script setup lang="ts">
/**
 * 告警列表页（S2.2，块 3）。
 *
 * - 告警按集群和命名空间读取平台库；租户身份由后端按 token 收窄。
 * - 游标分页：告警表持续追加，offset 翻页会漏读/重读 → 用「上一页最后一条的 (startsAt, id)」。
 *   游标语义下没有「上一页」：首查替换、加载更多追加。
 * - labels / annotations 是 **JSON 串**，展示前要 parse —— 脏数据不能让整页崩（try/catch + 原文兜底）。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { alertApi, middlewareApi, type AlertHandlingEntry } from '@/api'
import { pageCodes } from '@/pageCodes'
import { apiCodes } from '@/apiCodes'
import type { AlertQuery, PlatformAlertEvent } from '@/types'
import { usePermission } from '@/stores/permission'
import { useResourceContext } from '@/stores/context'
import PageHeader from '@/components/PageHeader.vue'
import MonitoringAvailability from '@/components/MonitoringAvailability.vue'
import EmptyState from '@/components/EmptyState.vue'
import { fmtDate } from '@/utils/format'

const { state, ready, currentCluster, load, locate } = useResourceContext()
const router = useRouter()
const perm = usePermission()

/**
 * 按钮门控（接口才是权威判定，这里只是别让用户点到注定 403 的按钮）：
 * - 自检会往真实命名空间写两条测试告警 → 仅 `platform:alert:test`（内置 admin）；
 * - 删除用 `platform:alert:read` → 租户角色没有该码，整列对租户隐藏。
 * 列表本身租户能看（`tenant:alert:list`），数据由后端按分配表收窄。
 */
const canSelfTest = computed(() => perm.has(apiCodes.alertTest))
const canDelete = computed(() => perm.has(apiCodes.alertRead))
/** 「全部命名空间」开关的可见性 = 平台侧告警读码（管理员）。租户永远只看当前命名空间。 */
const canSeeAll = computed(() => perm.has(apiCodes.alertRead))

const PAGE_SIZE = 50

const rows = ref<PlatformAlertEvent[]>([])
const loading = ref(false)
/** 上一页是否满页；不满说明已到底（游标语义下没有「总数」可问） */
const hasMore = ref(false)

/** 总览「告警触发中」卡带过来的初始筛选（`?status=firing&severity=critical`）；之后由页面上的筛选控件接管 */
const route = useRoute()
const initialQuery = (k: string): string => (typeof route.query[k] === 'string' ? (route.query[k] as string) : '')
// 系统命名空间可能没有租户分配，平台视图可直接打开它的告警列表。
const explicitScope = computed(() => {
  const clusterId = initialQuery('clusterId')
  const namespace = initialQuery('namespace')
  return canSeeAll.value && !perm.currentTenant && clusterId && namespace ? { clusterId, namespace } : null
})
const queryClusterId = computed(() => explicitScope.value?.clusterId ?? state.clusterId)
const queryNamespace = computed(() => explicitScope.value?.namespace ?? state.namespace)
const listReady = computed(() => !!explicitScope.value || ready.value)

function clearExplicitScope(): void {
  const { clusterId: _clusterId, namespace: _namespace, ...query } = route.query
  void router.replace({ query })
}

const filters = reactive({
  /**
   * ⚠️ 存**字符串**不存 Date：后端的 Date 反序列化用的是全局 `yyyy-MM-dd HH:mm:ss`
   * （JsonMapperConfig），发 ISO（`toISOString()` 那种带 T 和 Z 的）会解析失败，
   * 症状是「筛选后永远是空列表」。`value-format` 让日期选择器直接吐这个格式。
   */
  range: null as [string, string] | null,
  status: initialQuery('status'),
  severity: initialQuery('severity'),
  alertname: '',
  showWatchdog: false,
  /**
   * 全部命名空间（**仅管理员**）。默认关 —— 告警页跟导航栏的命名空间走；
   * 跨命名空间的多是集群配置 / 节点类告警（kube-system、monitor 等），不是业务告警，
   * 所以这个开关只给 `platform:alert:read` 的人。
   */
  allNamespaces: false,
})

const STATUS_OPTIONS = [
  { value: 'firing', label: 'firing（未恢复）' },
  { value: 'resolved', label: 'resolved（已恢复）' },
]

const SEVERITY_OPTIONS = ['critical', 'warning', 'info'].map((v) => ({ value: v, label: v }))

/**
 * 去掉空串与空值再发请求。
 *
 * ⚠️ 不是洁癖：`el-input` / `el-select` 的 clearable 清空后给的是**空串 `''`**，
 * 而后端过滤条件是 `if (xxx != null)` —— 空串不为 null，于是变成 `and status = ''`，**静默 0 行**。
 * 注意 `showWatchdog: false` 必须保留（false 有意义，不能当空值丢掉）。
 */
function pruned(q: Record<string, unknown>): AlertQuery {
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(q)) {
    if (v === '' || v === null || v === undefined) continue
    out[k] = v
  }
  return out as unknown as AlertQuery
}

function buildQuery(extra?: Partial<AlertQuery>): AlertQuery {
  return pruned({
    clusterId: queryClusterId.value,
    limit: PAGE_SIZE,
    showWatchdog: filters.showWatchdog,
    from: filters.range ? filters.range[0] : null,
    to: filters.range ? filters.range[1] : null,
    status: filters.status,
    severity: filters.severity,
    // 指定空间优先，其余跟随顶栏；平台管理员也可按当前集群查询全部命名空间。
    namespace: filters.allNamespaces && canSeeAll.value ? null : queryNamespace.value,
    alertname: filters.alertname,
    ...extra,
  })
}

let listRequestId = 0
async function refresh(): Promise<void> {
  const requestId = ++listRequestId
  if (!listReady.value) {
    rows.value = []
    hasMore.value = false
    loading.value = false
    return
  }
  loading.value = true
  try {
    const result = await alertApi.list(buildQuery())
    if (requestId !== listRequestId) return
    rows.value = result
    hasMore.value = rows.value.length === PAGE_SIZE
  } catch {
    if (requestId === listRequestId) {
      rows.value = []
      hasMore.value = false
    }
  } finally {
    if (requestId === listRequestId) loading.value = false
  }
}

async function loadMore(): Promise<void> {
  const last = rows.value[rows.value.length - 1]
  if (!last) return
  const requestId = listRequestId
  loading.value = true
  try {
    const next = await alertApi.list(buildQuery({ cursorStartsAt: last.startsAt, cursorId: last.id }))
    if (requestId !== listRequestId) return
    rows.value = [...rows.value, ...next]
    hasMore.value = next.length === PAGE_SIZE
  } catch {
    /* 拦截器已提示 */
  } finally {
    if (requestId === listRequestId) loading.value = false
  }
}

// ---------- 自检 ----------
const selfTesting = ref(false)
async function onSelfTest(): Promise<void> {
  if (!ready.value || !state.clusterId) return
  selfTesting.value = true
  try {
    const r = await alertApi.selfTest(state.clusterId)
    if (r.status === 200 && !r.error) {
      ElMessage.success(`自检完成：HTTP ${r.status}，落库 ${r.rowCount} 行`)
    } else {
      ElMessage.warning(
        `自检返回 HTTP ${r.status}，落库 ${r.rowCount} 行${r.error ? `：${r.error}` : ''}`,
      )
    }
    await refresh()
  } catch {
    /* 拦截器已提示 */
  } finally {
    selfTesting.value = false
  }
}

// ---------- 删除（清测试数据） ----------
async function onDelete(row: PlatformAlertEvent): Promise<void> {
  try {
    await ElMessageBox.confirm(`确认删除告警记录「${row.alertname}」？这只是清平台库里的展示数据。`, '提示', {
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    await alertApi.remove(row.id)
    ElMessage.success('已删除')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// ---------- 详情抽屉 ----------
const drawerVisible = ref(false)
const detail = ref<PlatformAlertEvent | null>(null)

const handling = ref<AlertHandlingEntry[]>([])
const note = ref('')
let handlingVersion = 0
async function openDetail(row: PlatformAlertEvent) {
  const version = ++handlingVersion
  detail.value = row
  drawerVisible.value = true
  handling.value = []
  note.value = ''
  const entries = await alertApi.handling(row.id)
  if (handlingVersion === version) handling.value = entries
}

async function handle(action: 'CLAIM' | 'NOTE') {
  if (!detail.value) return
  const id = detail.value.id
  const version = ++handlingVersion
  const entries = await alertApi.handle(id, action, note.value.trim())
  if (handlingVersion === version) { handling.value = entries; note.value = '' }
}

/** labels / annotations 是 JSON 串；解析失败返回 null（页面显示原文，不崩）。 */
function safeParse(json?: string | null): Record<string, string> | null {
  if (!json) return null
  try {
    const v = JSON.parse(json)
    return v && typeof v === 'object' ? (v as Record<string, string>) : null
  } catch {
    return null
  }
}

const detailLabels = computed(() => safeParse(detail.value?.labels))
const detailAnnotations = computed(() => safeParse(detail.value?.annotations))
const target = computed(() => {
  const labels = detailLabels.value ?? {}
  const kind = (labels.platform_target_kind || '').toLowerCase()
  const name = labels.platform_target_name || ''
  if (kind) return { kind, name }
  if (labels.node) return { kind: 'node', name: labels.node }
  if (labels.resourcequota) return { kind: 'namespace', name: detail.value?.namespace }
  if (labels.persistentvolumeclaim) return { kind:'pvc', name:labels.persistentvolumeclaim }
  for (const resource of ['deployment','statefulset','daemonset']) {
    if (labels[resource]) return { kind:resource, name:labels[resource] }
  }
  return { kind: '', name: '' }
})
function logs() {
  const row = detail.value
  if (!row?.namespace || !locate(row.clusterId, row.namespace)) return ElMessage.warning('当前身份无法定位该命名空间')
  const stamp = /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/.test(row.startsAt)
    ? row.startsAt.replace(' ', 'T') + '+08:00' : row.startsAt
  const start = new Date(stamp).getTime()
  if (!Number.isFinite(start)) return ElMessage.warning('告警缺少有效触发时间')
  void router.push({ name: 'observability-logs', query: {
    [target.value.kind === 'pod' ? 'pod' : 'workload']: target.value.name,
    from: String(start - 600000), to: String(Math.min(Date.now(), start + 600000)),
    clusterId: row.clusterId, namespace: row.namespace,
  } })
}
async function resourcePage(name: string, query: Record<string,string>) {
  const row = detail.value
  if (!row?.namespace || !locate(row.clusterId, row.namespace)) return ElMessage.warning('当前身份无法定位该命名空间')
  if (name === 'middleware-detail') {
    const matches = (await middlewareApi.instanceList(row.clusterId,undefined,state.tenantId ?? undefined,row.namespace))
      .filter(instance => instance.id === target.value.name || instance.name === target.value.name)
    if (matches.length !== 1) return ElMessage.info('未找到可唯一定位的中间件实例')
    await router.push({name,params:{id:matches[0]!.id}})
  } else await router.push({name,query})
}

/** Record → 表格行（模板里不写 Object.entries，避免 vue-tsc 对 null 收窄的分歧）。 */
function kvRows(m: Record<string, string> | null): { k: string; v: string }[] {
  return m ? Object.entries(m).map(([k, v]) => ({ k, v: String(v) })) : []
}

// ---------- 展示辅助 ----------
function severityType(s?: string | null): 'danger' | 'warning' | 'info' | 'success' {
  if (s === 'critical') return 'danger'
  if (s === 'warning') return 'warning'
  if (s === 'info') return 'info'
  return 'success'
}

/** 多个候选时给悬停看全量 */
function sourceTitle(row: PlatformAlertEvent): string {
  const src = row.sources ?? []
  if (!src.length) return '规则可能已改名或删除（历史告警），或当前身份读不到该命名空间的 PrometheusRule'
  return src.map((x) => `${x.cr} / ${x.group}`).join('; ')
}

/** 命名空间为空 = 规则没经平台下发，归属不明；悬停说明它是"不属于任何租户"。 */
const noNamespaceTip = '这条告警没有命名空间标签 —— 规则多半是 kubectl 直连建的，不属于任何租户；管理员仍能在这里看到它。'

// ---------- 上下文联动 ----------
onMounted(() => {
  void load()
})
watch(
  [queryClusterId, queryNamespace, listReady, () => route.query.status, () => route.query.severity],
  (next, previous) => {
    if (next[3] !== previous?.[3]) filters.status = initialQuery('status')
    if (next[4] !== previous?.[4]) filters.severity = initialQuery('severity')
    if (explicitScope.value) filters.allNamespaces = false
    rows.value = []
    hasMore.value = false
    void refresh()
  },
  { immediate: true },
)

const clusterDesc = computed(() => {
  if (!listReady.value) return '请在顶栏选择集群'
  const ns = filters.allNamespaces && canSeeAll.value ? '全部命名空间' : queryNamespace.value
  const cluster = explicitScope.value?.clusterId ?? currentCluster.value?.clusterName ?? queryClusterId.value
  return `${cluster} / ${ns}`
})
</script>

<template>
  <div>
    <PageHeader title="告警" :description="clusterDesc">
      <el-button v-if="canSelfTest && !explicitScope" :loading="selfTesting" :disabled="!listReady" @click="onSelfTest">自检</el-button>
      <el-button :disabled="!listReady" @click="refresh">刷新</el-button>
    </PageHeader>

    <EmptyState
      v-if="!listReady"
      title="尚未选择集群"
      description="告警是平台库里的数据，按集群查询 —— 请在顶栏选择集群。"
    />

    <template v-else>
      <MonitoringAvailability :cluster-id="queryClusterId" feature="servicemonitor" />
      <div class="panel filter-panel">
        <div class="filter-row">
          <el-date-picker
            v-model="filters.range"
            type="datetimerange"
            value-format="YYYY-MM-DD HH:mm:ss"
            start-placeholder="开始时间 ≥"
            end-placeholder="开始时间 <"
            style="width: 380px"
          />
          <el-select v-model="filters.status" placeholder="状态" clearable style="width: 160px">
            <el-option v-for="o in STATUS_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <el-select v-model="filters.severity" placeholder="严重度" clearable style="width: 120px">
            <el-option v-for="o in SEVERITY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <el-input v-model="filters.alertname" placeholder="告警名（模糊）" clearable style="width: 180px" />
          <el-button @click="refresh">查询</el-button>
        </div>
        <div class="filter-row">
          <el-tag v-if="explicitScope" closable @close="clearExplicitScope">指定命名空间 · {{ explicitScope.namespace }}</el-tag>
          <template v-else-if="canSeeAll">
            <span class="muted">全部命名空间</span>
            <el-switch v-model="filters.allNamespaces" @change="refresh" />
            <span class="muted tip">跨命名空间的多是集群配置 / 节点类告警，不是业务告警。</span>
            <span class="sep">|</span>
          </template>
          <span class="muted">显示心跳告警</span>
          <el-switch v-model="filters.showWatchdog" @change="refresh" />
          <span class="muted tip">默认隐藏 Watchdog —— 它是「一切正常」的心跳，会淹没真实告警。</span>
        </div>
      </div>

      <EmptyState
        v-if="rows.length === 0 && !loading"
        title="没有匹配的告警"
        description="集群侧 Alertmanager 还没推到平台？可以点右上角「自检」验一下平台这一侧的链路。"
      />

      <div v-else class="panel table-panel">
        <el-table v-loading="loading" :data="rows" stripe>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag v-if="row.status === 'firing'" size="small" type="danger" effect="plain">firing</el-tag>
              <el-tag v-else size="small" type="info" effect="plain">resolved</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="告警名" min-width="220">
            <template #default="{ row }"><code class="res-name name-link" @click="openDetail(row)">{{ row.alertname }}</code></template>
          </el-table-column>
          <el-table-column label="来源" min-width="220">
            <template #default="{ row }">
              <span v-if="row.sources && row.sources.length" :title="sourceTitle(row)">
                <code class="res-name">{{ row.sources![0]!.cr }}</code>
                <span class="muted"> / {{ row.sources![0]!.group }}</span>
                <el-tag v-if="row.sources.length > 1" size="small" type="info" effect="plain" class="src-more">+{{ row.sources.length - 1 }}</el-tag>
              </span>
              <span v-else class="muted" :title="sourceTitle(row)">—</span>
            </template>
          </el-table-column>
          <el-table-column label="通知方式" width="160">
            <template #default="{ row }">
              <span v-if="row.notifyChannelName">{{ row.notifyChannelName }}</span>
              <span v-else class="muted" title="规则没有绑定通知方式，按默认渠道发送">—（默认）</span>
            </template>
          </el-table-column>
          <el-table-column label="投递" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.deliveryStatus === 'SENT'" size="small" type="success" effect="plain">已发送</el-tag>
              <el-tag v-else-if="row.deliveryStatus === 'FAILED'" size="small" type="danger" effect="plain" :title="row.deliveryError">失败</el-tag>
              <el-tag v-else-if="row.deliveryStatus === 'PENDING'" size="small" type="info" effect="plain">发送中</el-tag>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="严重度" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.severity" size="small" :type="severityType(row.severity)" effect="plain">{{ row.severity }}</el-tag>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="命名空间" width="180">
            <template #default="{ row }">
              <span v-if="row.namespace">{{ row.namespace }}</span>
              <span v-else class="muted" :title="noNamespaceTip">—</span>
            </template>
          </el-table-column>
          <el-table-column label="开始时间" width="170">
            <template #default="{ row }">{{ fmtDate(row.startsAt) }}</template>
          </el-table-column>
          <el-table-column label="结束时间" width="170">
            <template #default="{ row }">
              <span v-if="row.endsAt">{{ fmtDate(row.endsAt) }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="canDelete" label="操作" width="120" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openDetail(row)">详情</el-button>
              <el-button link type="danger" @click="onDelete(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="hasMore" class="more-row">
          <el-button :loading="loading" @click="loadMore">加载更多</el-button>
        </div>
      </div>
    </template>

    <!-- 详情 -->
    <el-drawer v-model="drawerVisible" :title="`告警 · ${detail?.alertname ?? ''}`" size="min(640px, 100vw)">
      <el-descriptions :column="1" border>
        <el-descriptions-item label="状态">
          <el-tag v-if="detail?.status === 'firing'" size="small" type="danger" effect="plain">firing</el-tag>
          <el-tag v-else size="small" type="info" effect="plain">resolved</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="严重度">{{ detail?.severity ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="集群">{{ detail?.clusterName ?? detail?.clusterId ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="租户">{{ detail?.tenantName ?? '—（命名空间未分配给任何租户）' }}</el-descriptions-item>
        <el-descriptions-item label="命名空间">{{ detail?.namespace ?? '—' }}</el-descriptions-item>
        <el-descriptions-item label="来源">
          <template v-if="detail?.sources?.length">
            <div v-for="sv in detail.sources" :key="`${sv.cr}/${sv.group}`">
              <el-button v-if="detail.namespace && perm.has(pageCodes.prometheusRule.list)" link @click="resourcePage('prometheusrule-detail',{name:sv.cr})">{{ sv.cr }}</el-button>
              <code v-else class="res-name">{{ sv.cr }}</code><span class="muted"> / {{ sv.group }}</span>
            </div>
          </template>
          <span v-else class="muted" :title="detail ? sourceTitle(detail) : ''">—</span>
        </el-descriptions-item>
        <el-descriptions-item label="通知方式">
          <span v-if="detail?.notifyChannelName">{{ detail.notifyChannelName }}</span>
          <span v-else class="muted">—（默认渠道）</span>
        </el-descriptions-item>
        <el-descriptions-item label="投递">
          <el-tag v-if="detail?.deliveryStatus === 'SENT'" size="small" type="success" effect="plain">已发送</el-tag>
          <el-tag v-else-if="detail?.deliveryStatus === 'FAILED'" size="small" type="danger" effect="plain">失败</el-tag>
          <el-tag v-else-if="detail?.deliveryStatus === 'PENDING'" size="small" type="info" effect="plain">发送中</el-tag>
          <span v-else class="muted">—</span>
          <div v-if="detail?.deliveryError" class="muted">{{ detail.deliveryError }}</div>
        </el-descriptions-item>
        <el-descriptions-item label="开始时间">{{ fmtDate(detail?.startsAt) }}</el-descriptions-item>
        <el-descriptions-item label="结束时间">{{ detail?.endsAt ? fmtDate(detail.endsAt) : '—' }}</el-descriptions-item>
        <el-descriptions-item label="收到时间">{{ fmtDate(detail?.receivedAt) }}</el-descriptions-item>
        <el-descriptions-item label="fingerprint">
          <code class="res-name">{{ detail?.fingerprint ?? '—' }}</code>
        </el-descriptions-item>
      </el-descriptions>

      <div v-if="detail" class="alert-resource-actions">
        <el-button v-if="target.kind === 'pod' && target.name && perm.has(pageCodes.pod.detail)" @click="resourcePage('pod-detail',{name:target.name})">Pod 详情</el-button>
        <el-button v-if="['workload','deployment','statefulset','daemonset'].includes(target.kind) && target.name && perm.has(pageCodes.workload.detail)" @click="resourcePage('workload-detail',{name:target.name,kind:target.kind})">工作负载详情</el-button>
        <el-button v-if="['pvc','persistentvolumeclaim'].includes(target.kind) && target.name && perm.has(pageCodes.pvc.list)" @click="resourcePage('pvcs',{open:target.name})">查看卷状态</el-button>
        <el-button v-if="target.kind === 'middleware' && target.name && perm.has(pageCodes.app)" @click="resourcePage('middleware-detail',{})">实例详情</el-button>
        <el-button v-if="['pod','workload','deployment','statefulset','daemonset'].includes(target.kind) && target.name && perm.has(pageCodes.observability.logs)" @click="logs">查看事发日志</el-button>
        <router-link v-if="target.kind === 'node' && target.name && perm.has(pageCodes.node.detail)" :to="{ name: 'node-detail', query: { clusterId: detail.clusterId, name: target.name } }">节点详情</router-link>
        <router-link v-if="target.kind === 'namespace' && perm.has(pageCodes.namespace.detail)" :to="{ name: 'namespace-detail', query: { clusterId: detail.clusterId, name: detail.namespace } }">查看空间配额</router-link>
        <el-button v-if="target.kind === 'namespace' && perm.currentTenant && perm.has('tenant:overview:view')" @click="resourcePage('overview',{})">租户空间用量</el-button>
        <router-link v-if="(target.kind === 'cluster' || !detail.namespace) && perm.has(pageCodes.cluster)" :to="{ name: 'cluster-detail', query: { clusterId: detail.clusterId } }">集群概览</router-link>
      </div>

      <section v-if="detail" class="alert-handling" aria-labelledby="alert-handling-title">
        <header class="alert-handling-header">
          <h4 id="alert-handling-title">处理记录</h4>
          <el-button
            v-if="perm.has('tenant:alert:handle') && !handling.some(entry => entry.kind === 'CLAIM')"
            @click="handle('CLAIM')"
          >认领告警</el-button>
        </header>
        <ul v-if="handling.length" class="alert-handling-list">
          <li v-for="(entry, index) in handling" :key="index">
            <div class="alert-handling-meta">
              <strong>{{ entry.actor }}</strong>
              <span>{{ entry.kind === 'CLAIM' ? '已认领' : '追加了备注' }}</span>
              <time>{{ fmtDate(entry.createdAt) }}</time>
            </div>
            <p v-if="entry.kind === 'NOTE'" class="alert-handling-note">{{ entry.note }}</p>
          </li>
        </ul>
        <p v-else class="alert-handling-empty">暂无处理记录</p>

        <div v-if="perm.has('tenant:alert:handle')" class="alert-note-editor">
          <label for="alert-note-input">处理备注</label>
          <el-input id="alert-note-input" v-model="note" type="textarea" :rows="3" maxlength="1000" placeholder="记录排查进展或处理结果" />
          <el-button type="primary" :disabled="!note.trim()" @click="handle('NOTE')">添加备注</el-button>
        </div>
      </section>

      <div class="section-title">标签 labels</div>
      <el-table v-if="detailLabels" :data="kvRows(detailLabels)" size="small" stripe>
        <el-table-column prop="k" label="键" width="220" />
        <el-table-column prop="v" label="值" />
      </el-table>
      <pre v-else-if="detail?.labels" class="raw">{{ detail.labels }}</pre>
      <div v-else class="muted">—</div>

      <div class="section-title">注解 annotations</div>
      <el-table v-if="detailAnnotations" :data="kvRows(detailAnnotations)" size="small" stripe>
        <el-table-column prop="k" label="键" width="220" />
        <el-table-column prop="v" label="值" />
      </el-table>
      <pre v-else-if="detail?.annotations" class="raw">{{ detail.annotations }}</pre>
      <div v-else class="muted">—</div>
    </el-drawer>
  </div>
</template>

<style scoped>
.filter-panel {
  padding: 12px 16px;
  margin-bottom: 12px;
}
.filter-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.filter-row + .filter-row {
  margin-top: 10px;
}
.tip {
  font-size: 12px;
}
.sep {
  color: var(--text-3);
  margin: 0 4px;
}
.src-more {
  margin-left: 6px;
}
.res-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 13px;
  color: var(--text-1);
}
.muted {
  color: var(--text-3);
}
.alert-resource-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}
.alert-resource-actions:not(:empty) {
  margin-top: 16px;
}
.alert-resource-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.alert-handling {
  display: grid;
  gap: 12px;
  margin-block: 24px;
  padding-block: 16px;
  border-block: 1px solid var(--el-border-color-light);
}
.alert-handling-header,
.alert-handling-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}
.alert-handling-header {
  justify-content: space-between;
}
.alert-handling-header h4,
.alert-handling-empty,
.alert-handling-list,
.alert-handling-note {
  margin: 0;
}
.alert-handling-header h4 {
  font-size: 14px;
  font-weight: 600;
}
.alert-handling-meta,
.alert-handling-empty {
  font-size: 13px;
  color: var(--text-2);
  overflow-wrap: anywhere;
}
.alert-handling-list {
  display: grid;
  gap: 12px;
  padding: 0;
  list-style: none;
}
.alert-handling-note {
  margin-top: 4px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.alert-note-editor {
  display: grid;
  gap: 8px;
}
.alert-note-editor > .el-button {
  justify-self: end;
}
.section-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-2);
  margin: 14px 0 8px;
}
.more-row {
  display: flex;
  justify-content: center;
  padding: 12px 0;
}
.raw {
  background: var(--el-fill-color-light);
  padding: 8px;
  border-radius: 4px;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
}
.name-link {
  cursor: pointer;
  color: var(--accent);
}
.name-link:hover {
  text-decoration: underline;
}
</style>

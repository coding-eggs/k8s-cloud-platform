<script setup lang="ts">
import ManagedOwnerTag from '@/components/ManagedOwnerTag.vue'
import { isManaged, managedReason } from '@/utils/managedResource'
import { computed, onMounted, ref, watch } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { serviceApi, workloadApi } from '@/api'
import type { K8sService } from '@/types'
import { useResourceContext } from '@/stores/context'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { pageCodes } from '@/pageCodes'
import { useMeshStatus } from '@/composables/useMeshStatus'
import { meshLabelState } from '@/utils/waypoint'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import { fmtDate } from '@/utils/format'
import {MoreFilled, Search} from "@element-plus/icons-vue";
import YamlBlock from '@/components/YamlBlock.vue'
import AppOwnerLink from '@/components/app-release/AppOwnerLink.vue'
import { appIdOf } from '@/components/app-release/appOwner'

const { state, ready, currentTenant, currentCluster, load } = useResourceContext()
const router = useRouter()
const route = useRoute()
const perm = usePermission()
/** 「创建 Service」= 进入编辑器页，门禁与路由 requiresPerm 同源（只读角色没有它 → 按钮不渲染） */
const canCreate = computed(() => perm.has(pageCodes.service.edit) && perm.has(apiCodes.serviceCreate))
/** 从工作负载详情跳来（?open=）时，首次加载后自动打开对应抽屉 */
let autoOpened = false

const loading = ref(false)
const list = ref<K8sService[]>([])
/** 名称模糊搜索（前端过滤） */
const keyword = ref('')
const filtered = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return list.value
  return list.value.filter((r) => (r.name ?? '').toLowerCase().includes(kw))
})

const ctxParams = computed(() => ({
  tenantId: state.tenantId!,
  clusterId: state.clusterId!,
  namespace: state.namespace!,
}))

async function refresh(): Promise<void> {
  if (!ready.value) return
  loading.value = true
  try {
    list.value = await serviceApi.list(ctxParams.value)
    // 首次加载后，若带 ?open= 则自动打开对应详情抽屉，并清掉该参数（避免后续刷新重复触发）
    if (!autoOpened && route.query.open) {
      autoOpened = true
      const target = list.value.find((s) => s.name === route.query.open)
      if (target) await openDetail(target)
      const q = { ...route.query }
      delete q.open
      await router.replace({query: q})
    }
  } finally {
    loading.value = false
  }
}

// ---------- 跳转编辑器（新建 / 编辑独立页） ----------
function goEditor(name: string | null): void {
  router.push(name ? `/resources/services/editor?name=${encodeURIComponent(name)}` : '/resources/services/editor')
}

// ---------- 删除 ----------
async function onDelete(row: K8sService): Promise<void> {
  try {
    await ElMessageBox.confirm(`确认删除 Service「${row.name}」？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await serviceApi.delete(row.name, ctxParams.value)
    ElMessage.success('已删除')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// ---------- 详情抽屉（概览 / YAML 只读） ----------
const drawerVisible = ref(false)
const detail = ref<K8sService | null>(null)
const yamlText = ref('')
const detailTab = ref('info')

async function openDetail(row: K8sService): Promise<void> {
  detail.value = row
  yamlText.value = ''
  detailTab.value = 'info'
  drawerVisible.value = true
}

watch(detailTab, async (tab) => {
  if (tab === 'yaml' && detail.value && !yamlText.value) {
    try {
      yamlText.value = await serviceApi.getYaml(detail.value.name, ctxParams.value)
    } catch {
      /* 拦截器已提示 */
    }
  }
})

function portSummary(row: K8sService): string {
  return (row.ports ?? [])
    .map((p) => `${p.port}→${p.targetPort}${p.nodePort ? `:${p.nodePort}` : ''} ${p.protocol ?? 'TCP'}`)
    .join('，') || '—'
}

/** Cluster IP 展示：None=headless（无虚拟 IP）；空=— */
function clusterIpDisplay(row: K8sService | null): string {
  if (!row) return '—'
  if (row.clusterIp === 'None') return 'headless（无虚拟 IP）'
  return row.clusterIp ?? '—'
}

/** Service 类型 → tag 颜色 */
function typeTag(type?: string | null): 'primary' | 'success' | 'warning' | 'info' | 'danger' {
  switch (type) {
    case 'NodePort': return 'warning'
    case 'LoadBalancer': return 'success'
    case 'ExternalName': return 'danger'
    default: return 'info' // ClusterIP / 其它
  }
}

/** 字符串列表展示：空=—，否则中文逗号连接 */
function joinList(arr?: string[] | null): string {
  if (!arr || arr.length === 0) return '—'
  return arr.join('，')
}

/** selector → "k=v" chips；无选择器返回空数组 */
function selectorChips(row: K8sService | null): string[] {
  const sel = row?.selector
  if (!sel) return []
  return Object.entries(sel).map(([k, v]) => `${k}=${v}`)
}

/** 会话保持展示：ClientIP 时附超时秒数 */
function sessionAffinityDisplay(row: K8sService | null): string {
  const a = row?.sessionAffinity || 'None'
  if (a === 'ClientIP') return `ClientIP（${row?.sessionAffinityTimeoutSeconds ?? 10800}s）`
  return a
}

/** 布尔展示：null/undefined 视为否 */
function yesNo(v?: boolean | null): string {
  return v ? '是' : '否'
}

// ---------- 服务网格（S2.4.5） ----------
/**
 * Service 级 `istio.io/use-waypoint` 的三态。
 * ⚠️ 命名空间级的值**租户读不到**（/namespace/get 是平台侧权限），所以「没设」只能说成
 * "跟随命名空间"，不能替它显示一个猜来的值。
 */
const meshOf = (row: K8sService | null) => meshLabelState(row?.labels)
/** 集群 ambient 状态由同一组件旗标提供。 */
const meshStatus = useMeshStatus(computed(() => state.clusterId ?? null))
const ambientEnabled = computed(() => meshStatus.istioAmbient.value)
const ambientWarning = meshStatus.ambientWarning

/** 网格列/抽屉里的 waypoint 展示文案 */
function meshText(row: K8sService | null): string {
  const s = meshOf(row)
  if (s.kind === 'waypoint') return s.name
  if (s.kind === 'none') return '不使用（none）'
  return '跟随命名空间'
}

/** 模板里做条件渲染用（避免在模板里对 union 反复求值） */
function meshKind(row: K8sService | null): 'waypoint' | 'none' | 'inherit' {
  return meshOf(row).kind
}

/**
 * 「在拓扑里看」：拓扑的节点是**工作负载**，而这里是 Service ——
 * 先用 Service 的 selector 反查匹配的工作负载，再把它们的 id 带过去。
 * 没有 selector（headless / ExternalName / 端点外部管理）就没法定位，直接去全图。
 */
const focusing = ref(false)
async function openInTopology(row: K8sService | null): Promise<void> {
  if (!row) return
  const sel = row.selector ?? {}
  const ids: string[] = []
  if (Object.keys(sel).length) {
    focusing.value = true
    try {
      const labelSelector = Object.entries(sel).map(([k, v]) => `${k}=${v}`).join(',')
      const workloads = await workloadApi.list({ ...ctxParams.value, labelSelector })
      for (const w of workloads) {
        if (w.name) ids.push(`${state.namespace}/${w.name}`)
      }
    } catch {
      /* 拦截器已提示；退化到全图 */
    } finally {
      focusing.value = false
    }
  }
  await router.push({ path: '/mesh/topology', query: ids.length ? { focus: ids.join(',') } : {} })
}

// ---------- 上下文联动：顶栏 chip 变化时刷新 ----------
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
    <PageHeader title="Service" >
      <el-button @click="refresh" :disabled="!ready">刷新</el-button>
      <el-button v-if="canCreate" type="primary" :disabled="!ready" @click="goEditor(null)">创建 Service</el-button>
    </PageHeader>

    <el-alert v-if="ready && ambientWarning" :title="ambientWarning" type="warning" :closable="false" show-icon />
    <EmptyState
      v-if="ready && list.length === 0 && !loading"
      title="该命名空间下暂无 Service"
      :description="
        canCreate
          ? '点击右上「创建 Service」新建，或到顶栏切换上下文查看其他命名空间。'
          : '当前账号在该租户内没有创建 Service 的权限，只能查看。'
      "
    />

    <div v-else class="panel table-panel">
      <div class="search-bar">
        <el-input v-model="keyword" placeholder="按名称搜索…" clearable :prefix-icon="Search" class="search-input" />
      </div>
      <el-table v-loading="loading || !ready" :data="filtered" stripe>
        <el-table-column label="名称" width="300">
          <template #default="{ row }">
            <code class="res-name name-link"  @click="openDetail(row)">{{ row.name }}</code><ManagedOwnerTag :row="row" :cluster-id="state.clusterId" :tenant-id="state.tenantId" />
            <AppOwnerLink v-if="appIdOf(row.labels)" :app-id="appIdOf(row.labels)" :cluster-id="state.clusterId" :tenant-id="state.tenantId" />
          </template>
        </el-table-column>
        <el-table-column label="类型" width="150">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="typeTag(row.type)">{{ row.type || 'ClusterIP' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Cluster IP" width="200">
          <template #default="{ row }">
            <el-tag v-if="row.type === 'ExternalName'" size="small" type="info" effect="plain">{{ row.externalName || '—' }}</el-tag>
            <el-tag v-else-if="row.clusterIp === 'None'" size="small" type="info" effect="plain">headless</el-tag>
            <span v-else class="muted">{{ clusterIpDisplay(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="网格" width="190">
          <template #default="{ row }">
            <el-tag v-if="meshKind(row) === 'waypoint'" size="small" :type="ambientEnabled && !ambientWarning ? 'success' : 'warning'" effect="plain">
              waypoint: {{ meshText(row) }}
            </el-tag>
            <el-tag v-else-if="meshKind(row) === 'none'" size="small" type="info" effect="plain">L7 未启用</el-tag>
            <span v-else class="muted">跟随命名空间</span>
          </template>
        </el-table-column>
        <el-table-column label="端口" min-width="200">
          <template #default="{ row }"><span class="port-text">{{ portSummary(row) }}</span></template>
        </el-table-column>
        <el-table-column label="创建时间" width="170">
          <template #default="{ row }">{{ fmtDate(row.creationTime) }}</template>
        </el-table-column>
        <el-table-column width="64" fixed="right">
          <template #default="{ row }">
            <el-dropdown trigger="click">
              <el-button link type="primary" :icon="MoreFilled" />
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="isManaged(row)" disabled>{{ managedReason(row) }}</el-dropdown-item>
                  <el-dropdown-item :disabled="!perm.has(apiCodes.serviceUpdate) || !perm.has(pageCodes.service.edit) || isManaged(row)" @click="goEditor(row.name)">编辑</el-dropdown-item>
                  <el-dropdown-item v-if="perm.has(apiCodes.serviceDelete)" divided :disabled="isManaged(row)" style="color: var(--el-color-danger)" @click="onDelete(row)">删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 详情 -->
    <el-drawer v-model="drawerVisible" :title="`Service · ${detail?.name ?? ''}`" size="640px">
      <el-tabs v-model="detailTab">
        <el-tab-pane label="概览" name="info">
          <el-descriptions :column="1" border>
            <el-descriptions-item label="类型">{{ detail?.type || 'ClusterIP' }}</el-descriptions-item>
            <el-descriptions-item v-if="detail?.type === 'ExternalName'" label="externalName">{{ detail?.externalName || '—' }}</el-descriptions-item>
            <el-descriptions-item v-else label="Cluster IP">{{ clusterIpDisplay(detail) }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ fmtDate(detail?.creationTime) }}</el-descriptions-item>
          </el-descriptions>

          <!-- selector + 网络 / 流量（非 ExternalName） -->
          <template v-if="detail?.type !== 'ExternalName'">
            <div class="section-title">selector</div>
            <div v-if="selectorChips(detail).length" class="sel-chips">
              <el-tag v-for="c in selectorChips(detail)" :key="c" size="small" effect="plain" class="sel-chip">{{ c }}</el-tag>
            </div>
            <div v-else class="muted">—（端点由外部管理）</div>

            <el-descriptions :column="1" border class="sub-desc">
              <el-descriptions-item label="externalIPs">{{ joinList(detail?.externalIps) }}</el-descriptions-item>
              <el-descriptions-item v-if="detail?.ipFamilies?.length" label="ipFamilies / 策略">{{ joinList(detail?.ipFamilies) }} · {{ detail?.ipFamilyPolicy || 'SingleStack' }}</el-descriptions-item>
              <el-descriptions-item label="internalTrafficPolicy">{{ detail?.internalTrafficPolicy || 'Cluster' }}</el-descriptions-item>
              <el-descriptions-item v-if="detail?.type === 'NodePort' || detail?.type === 'LoadBalancer'" label="externalTrafficPolicy">{{ detail?.externalTrafficPolicy || 'Cluster' }}</el-descriptions-item>
              <el-descriptions-item label="sessionAffinity">{{ sessionAffinityDisplay(detail) }}</el-descriptions-item>
              <el-descriptions-item label="publishNotReadyAddresses">{{ yesNo(detail?.publishNotReadyAddresses) }}</el-descriptions-item>
            </el-descriptions>

            <!-- LoadBalancer 专属 -->
            <template v-if="detail?.type === 'LoadBalancer'">
              <div class="section-title">LoadBalancer</div>
              <el-descriptions :column="1" border class="sub-desc">
                <el-descriptions-item label="自动分配 NodePort">{{ yesNo(detail?.allocateLoadBalancerNodePorts ?? true) }}</el-descriptions-item>
                <el-descriptions-item v-if="detail?.healthCheckNodePort != null" label="healthCheckNodePort">{{ detail?.healthCheckNodePort }}</el-descriptions-item>
                <el-descriptions-item v-if="detail?.loadBalancerClass" label="loadBalancerClass">{{ detail?.loadBalancerClass }}</el-descriptions-item>
                <el-descriptions-item v-if="detail?.loadBalancerSourceRanges?.length" label="LB 源 IP 限制">{{ joinList(detail?.loadBalancerSourceRanges) }}</el-descriptions-item>
              </el-descriptions>
            </template>
          </template>

          <div class="section-title">服务网格</div>
          <el-descriptions :column="1" border class="sub-desc">
            <el-descriptions-item label="本服务 waypoint">{{ meshText(detail) }}</el-descriptions-item>
            <el-descriptions-item label="继承优先级">Pod &gt; Service &gt; Namespace</el-descriptions-item>
            <el-descriptions-item label="集群 ambient">
              {{ ambientEnabled ? (ambientWarning ? '部分可用' : '已启用') : meshStatus.ambientNotice.value }}
            </el-descriptions-item>
          </el-descriptions>
          <p class="mesh-tip">
            没设本服务标签时，L7 走哪个 waypoint 由命名空间级设置决定（平台侧维护）——
            这里读不到那个值，所以只如实显示"跟随命名空间"。
          </p>
          <el-button size="small" :loading="focusing" @click="openInTopology(detail)">在拓扑里看</el-button>

          <div class="section-title">端口</div>
          <el-table :data="detail?.ports ?? []" stripe size="small">
            <el-table-column prop="name" label="名称" width="100">
              <template #default="{ row }">{{ row.name ?? '—' }}</template>
            </el-table-column>
            <el-table-column prop="port" label="Port" width="80" />
            <el-table-column prop="targetPort" label="TargetPort" width="110" />
            <el-table-column prop="nodePort" label="NodePort" width="90">
              <template #default="{ row }">{{ row.nodePort ?? '—' }}</template>
            </el-table-column>
            <el-table-column prop="protocol" label="协议" width="70">
              <template #default="{ row }">{{ row.protocol ?? 'TCP' }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
        <el-tab-pane label="YAML（只读）" name="yaml">
          <YamlBlock v-if="yamlText" :yaml="yamlText" />
          <div v-else class="muted">加载中…</div>
        </el-tab-pane>
      </el-tabs>
    </el-drawer>
  </div>
</template>

<style scoped>
.search-bar {
  margin-bottom: 10px;
}
.search-input {
  width: 260px;
}
.res-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 13px;
  color: var(--text-1);
}
.port-text {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12.5px;
  color: var(--text-2);
}
.muted {
  color: var(--text-3);
}
.section-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-2);
  margin: 14px 0 8px;
}
.sub-desc {
  margin-top: 8px;
}
.sel-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.sel-chip {
  font-family: Consolas, 'JetBrains Mono', monospace;
}
.mesh-tip {
  margin: 8px 0 10px;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-3);
}
.name-link {
  cursor: pointer;
  color: var(--accent);
}
.name-link:hover {
  text-decoration: underline;
}
</style>

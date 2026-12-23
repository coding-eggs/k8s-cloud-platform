<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, MoreFilled } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import CalicoListNotice from './CalicoListNotice.vue'
import EmptyState from '@/components/EmptyState.vue'
import { clusterApi, calicoApi } from '@/api'
import { useClusterCapability } from '@/composables/useClusterCapability'
import type { K8sCluster, K8sIpool, PoolIpamSummary } from '@/types'
import { fmtDate } from '@/utils/format'

const router = useRouter()

// ---- 集群选择（Calico 集群级，无租户/命名空间维度）----
const clusters = ref<K8sCluster[]>([])
const clusterId = ref('')
async function loadClusters(): Promise<void> {
  clusters.value = await clusterApi.list()
  const first = clusters.value.find((c) => c.enabled === 1) ?? clusters.value[0]
  if (first && !clusterId.value) clusterId.value = first.clusterId
}

// ---- capability 门禁：hasCalico（create）/ hasCalicoCrd（IPAM 派生，含利用率列）----
const capClusterId = computed(() => clusterId.value || null)
const { hasCalico, hasCalicoCrd, ipamNotice, canRefresh, refresh: refreshCap } = useClusterCapability(capClusterId)

// ---- 池列表 + 利用率（每池一次 summary：M 锚定 + 后端 45s TTL 缓存，单池失败降级「—」）----
const loading = ref(false)
const pools = ref<K8sIpool[]>([])
const utilMap = ref<Map<string, PoolIpamSummary>>(new Map())

let listRequest = 0
async function load(): Promise<void> {
  const id = clusterId.value
  const request = ++listRequest
  if (!id) { loading.value = false; return }
  loading.value = true
  try {
    const rows = await calicoApi.ippool.list({ clusterId: id })
    if (request === listRequest) pools.value = rows
  } finally {
    if (request === listRequest) loading.value = false
  }
}

watch(clusterId, () => {
  pools.value = []
  return load()
}, { flush: 'sync' })
onMounted(loadClusters)

// IPAM 能力独立于地址池列表。切换集群或刷新能力时清掉旧利用率，丢弃在途汇总。
watch([pools, hasCalicoCrd], async ([rows, available], _, onCleanup) => {
  utilMap.value = new Map()
  const id = clusterId.value
  if (!id || !available || !rows.length) return
  let active = true
  onCleanup(() => { active = false })
  const entries = await Promise.all(rows.map(async p => {
    try { return [p.name, await calicoApi.ipam.summary(id, p.name)] as const }
    catch { return [p.name, null] as const }
  }))
  if (!active) return
  for (const [name, summary] of entries) if (summary) utilMap.value.set(name, summary)
})

// ---- 展示辅助 ----
function nodeSelectorText(p: K8sIpool): string {
  return p.nodeSelector && p.nodeSelector.length ? p.nodeSelector.join(' ; ') : '—'
}
function utilizationOf(p: K8sIpool): string {
  const s = utilMap.value.get(p.name)
  if (!s || !s.capacity || s.capacity <= 0) return '—'
  return (((s.allocated ?? 0) / s.capacity) * 100).toFixed(1) + '%'
}
function fmtNum(n?: number | null): string {
  if (n == null) return '—'
  if (n >= 1e15) return n.toExponential(2) // IPv6 饱和值按量级展示
  return n.toLocaleString()
}

// ---- 行操作 ----
function onDetail(row: K8sIpool): void {
  router.push({ path: '/ops/ippools/detail', query: { clusterId: clusterId.value, name: row.name } })
}
function onEdit(row: K8sIpool): void {
  router.push({ path: '/ops/ippools/editor', query: { clusterId: clusterId.value, name: row.name } })
}
/** 直接为该池创建保留 IP（编辑器带 ?pool= 预选所属池） */
function onReserve(row: K8sIpool): void {
  router.push({ path: '/ops/ipreservations/editor', query: { clusterId: clusterId.value, pool: row.name } })
}
function onCreate(): void {
  if (!clusterId.value) return
  router.push({ path: '/ops/ippools/editor', query: { clusterId: clusterId.value } })
}

const deleting = ref('')
async function onDelete(row: K8sIpool): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除地址池「${row.name}」？若池内仍有已分配 IP，将被拒绝（请先释放/迁移）。`,
      '删除地址池',
      { type: 'warning' },
    )
  } catch { return }
  deleting.value = row.name
  try {
    await calicoApi.ippool.delete(row.name, clusterId.value)
    ElMessage.success('已删除')
    await load()
  } catch { /* 拦截器提示（含后端删除守卫拒绝） */ } finally {
    deleting.value = ''
  }
}

// 命令面板（Ctrl+K）页内功能：路由 meta.actions 的落点，条件与页面上对应按钮的禁用条件一致
usePaletteAction({
  create: { run: onCreate, ready: () => hasCalico.value },
})
</script>

<template>
  <div>
    <PageHeader title="地址池" description="Calico IPPool（集群级 CRD）+ IPAM 派生块视图">
      <el-select v-model="clusterId" placeholder="选择集群" style="width: 220px">
        <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" />
      </el-select>
      <el-button :icon="Refresh" circle @click="load" />
      <el-button type="primary" :icon="Plus" :disabled="!hasCalico" @click="onCreate">创建地址池</el-button>
    </PageHeader>

    <CalicoListNotice v-if="clusterId" :notice="ipamNotice" :blocked="!hasCalico"
                      :can-refresh="canRefresh" @refresh="refreshCap" />

    <el-table v-loading="loading" :data="pools" stripe class="pool-table">
      <el-table-column label="名称" min-width="180">
        <template #default="{ row }">
          <el-link type="primary" @click="onDetail(row)">{{ row.name }}</el-link>
        </template>
      </el-table-column>
      <el-table-column label="CIDR" min-width="160">
        <template #default="{ row }"><code class="mono">{{ row.cidr ?? '—' }}</code></template>
      </el-table-column>
      <el-table-column label="块大小" width="90">
        <template #default="{ row }">{{ row.blockSize ?? '默认' }}</template>
      </el-table-column>
      <el-table-column label="NAT 出网" width="100">
        <template #default="{ row }"><el-tag size="small" :type="row.natOutgoing ? 'success' : 'info'">{{ row.natOutgoing ? '是' : '否' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="禁用" width="80">
        <template #default="{ row }"><el-tag v-if="row.disabled" size="small" type="danger">是</el-tag><span v-else class="muted">否</span></template>
      </el-table-column>
      <el-table-column label="节点选择器" min-width="200" show-overflow-tooltip>
        <template #default="{ row }"><span class="muted">{{ nodeSelectorText(row) }}</span></template>
      </el-table-column>
      <el-table-column label="已分配 / 容量" min-width="180">
        <template #default="{ row }">
          <span v-if="utilMap.has(row.name)">
            {{ fmtNum(utilMap.get(row.name)?.allocated) }} / {{ fmtNum(utilMap.get(row.name)?.capacity) }}
            <el-tag size="small" type="info" class="ml-1">{{ utilizationOf(row) }}</el-tag>
          </span>
          <span v-else class="muted">—</span>
        </template>
      </el-table-column>
      <el-table-column label="创建时间" min-width="160">
        <template #default="{ row }">{{ fmtDate(row.creationTime) }}</template>
      </el-table-column>
      <el-table-column width="64" fixed="right">
        <template #default="{ row }">
          <el-dropdown trigger="click">
            <el-button link type="primary" :icon="MoreFilled" />
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="onDetail(row)">查看</el-dropdown-item>
                <el-dropdown-item :disabled="!hasCalico" @click="onEdit(row)">编辑</el-dropdown-item>
                <el-dropdown-item :disabled="!hasCalico" @click="onReserve(row)">保留 IP</el-dropdown-item>
                <el-dropdown-item divided style="color: var(--el-color-danger)" :loading="deleting === row.name" @click="onDelete(row)">删除</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
      </el-table-column>
    </el-table>

    <EmptyState v-if="!loading && !pools.length" title="暂无地址池" description="该集群下没有 IPPool。" />
  </div>
</template>

<style scoped>
.pool-table { margin-top: 4px; }
.mono { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 12.5px; }
.muted { color: var(--text-3); }
.ml-1 { margin-left: 6px; }
</style>

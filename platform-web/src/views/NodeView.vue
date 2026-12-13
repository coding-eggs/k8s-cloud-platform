<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import GpuValidationPanel from '@/components/cluster/GpuValidationPanel.vue'
import NodeDrainDialog from '@/components/node/NodeDrainDialog.vue'
import PageHeader from '@/components/PageHeader.vue'
import WorkerExpansionDialog from '@/components/cluster/WorkerExpansionDialog.vue'
import { nodeApi } from '@/api'
import { nodeMetrics } from '@/api/metrics'
import { useClusterListSelection } from '@/composables/useClusterListSelection'
import { useQueryFilter } from '@/composables/useQueryFilter'
import { gpuState } from '@/utils/gpu'
import type { GpuSpec, K8sNode, NodeCurrentMetric } from '@/types'
import { fmtDate } from '@/utils/format'
import { humanizeBytes, parseCpuCores, parseMemBytes } from '@/utils/metrics'
import {MoreFilled, Refresh} from "@element-plus/icons-vue";

const router = useRouter()

// ---- 集群选择（节点为集群级，无租户/命名空间上下文）----
const { clusters, clusterId } = useClusterListSelection()

// ---- 节点列表 + Pod 聚合 + 当前用量 ----
const loading = ref(false)
const nodes = ref<K8sNode[]>([])
const specs = ref<GpuSpec[]>([])
const statusFilter = useQueryFilter('status')
const onlyNotReady = computed({
  get: () => statusFilter.value === 'not-ready',
  set: (enabled: boolean) => { statusFilter.value = enabled ? 'not-ready' : '' },
})
const shownNodes = computed(() => onlyNotReady.value ? nodes.value.filter(node => node.status !== 'True') : nodes.value)
const currents = ref<Map<string, NodeCurrentMetric>>(new Map())
let loadSequence = 0

async function load(): Promise<void> {
  const targetClusterId = clusterId.value
  const request = ++loadSequence
  if (!targetClusterId) {
    loading.value = false
    return
  }
  loading.value = true
  try {
    const inventory = await nodeApi.inventory(targetClusterId)
    const list = inventory.nodes
    if (request !== loadSequence) return
    nodes.value = list
    specs.value = inventory.specs
    // Pod 聚合（按 nodeName）
    // 当前用量：instance = <internalIp>:9100
    const instances: string[] = []
    for (const n of list) {
      if (n.internalIp) instances.push(n.internalIp + ':9100')
    }
    currents.value = new Map()
    if (instances.length) {
      const cur = await nodeMetrics.current(targetClusterId, instances)
      if (request === loadSequence) currents.value = new Map(Object.entries(cur))
    }
  } finally {
    if (request === loadSequence) loading.value = false
  }
}

watch(clusterId, () => {
  nodes.value = []
  specs.value = []
  currents.value = new Map()
  drainVisible.value = false
  void load()
})

// ---- 展示辅助 ----
function instanceOf(n: K8sNode): string | null {
  return n.internalIp ? n.internalIp + ':9100' : null
}


function cpuText(n: K8sNode): string {
  const alloc = parseCpuCores(n.cpuAllocatable)
  const req = (n?.cpuRequestMillicores ?? 0) / 1000
  const allocS = alloc != null ? alloc.toFixed(1) : '-'
  return `${req.toFixed(1)} / ${allocS}`
}

function memText(n: K8sNode): string {
  const alloc = parseMemBytes(n.memoryAllocatable)
  const req = n?.memRequestBytes ?? 0
  return `${humanizeBytes(req)}/${alloc != null ? humanizeBytes(alloc) : '-'}`
}

function podCountText(n: K8sNode): string {
  const actual = n?.podCount ?? 0
  const limit = n.podsLimit ?? '-'
  return `${actual} / ${limit}`
}

function roleText(n: K8sNode): string {
  return n.roles && n.roles.length ? n.roles.join(', ') : 'worker'
}

// ---- 行操作 ----
async function onDetail(row: K8sNode): Promise<void> {
  await router.push({path: '/nodes/detail', query: {clusterId: clusterId.value, name: row.name}})
}

const cordonBusy = ref('')
async function onCordon(row: K8sNode): Promise<void> {
  const targetClusterId = clusterId.value
  const toCordon = !row.unschedulable
  try {
    await ElMessageBox.confirm(
      toCordon ? `确认将节点「${row.name}」标记为不可调度？（已有 Pod 不受影响，新 Pod 不再调度到此）` : `确认恢复节点「${row.name}」可调度？`,
      '提示',
      { type: 'warning' },
    )
  } catch {
    return
  }
  if (targetClusterId !== clusterId.value) return
  cordonBusy.value = row.name
  try {
    if (toCordon) await nodeApi.cordon(targetClusterId, row.name)
    else await nodeApi.uncordon(targetClusterId, row.name)
    ElMessage.success(toCordon ? '已标记不可调度' : '已恢复可调度')
    await load()
  } catch {
    /* 拦截器提示 */
  } finally {
    cordonBusy.value = ''
  }
}

const drainVisible = ref(false)
const drainTarget = ref<K8sNode | null>(null)
function openDrain(row: K8sNode) {
  drainTarget.value = row
  drainVisible.value = true
}
</script>

<template>
  <div>
    <PageHeader title="节点管理" description="集群级节点（Kubernetes Node）：状态 / 用量 / Cordon / Drain">
      <el-select v-model="clusterId" placeholder="选择集群" style="width: 220px">
        <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" :disabled="c.enabled !== 1" />
      </el-select>
      <el-switch v-model="onlyNotReady" active-text="仅看 NotReady" />
      <WorkerExpansionDialog :key="clusterId" :cluster-id="clusterId" />
      <el-button :icon="Refresh" circle  @click="load" />
    </PageHeader>

    <el-table v-loading="loading" :data="shownNodes" :empty-text="onlyNotReady && nodes.length ? '此集群没有 NotReady 节点' : '暂无节点'" stripe>
      <el-table-column label="名称" width="180">
        <template #default="{ row }">
          <el-link type="primary" @click="onDetail(row)">{{ row.name }}</el-link>
        </template>
      </el-table-column>
      <el-table-column label="状态" min-width="100">
        <template #default="{ row }">
          <el-tag :type="row.status === 'True' ? 'success' : 'danger'" size="small">
            {{ row.status === 'True' ? 'Ready' : 'NotReady' }}
          </el-tag>
          <el-tag v-if="row.unschedulable" type="warning" size="small" class="ml-1">SchedulingDisabled</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="角色" min-width="120">
        <template #default="{ row }">{{ roleText(row) }}</template>
      </el-table-column>
      <el-table-column prop="kubeletVersion" label="版本" min-width="120" />
      <el-table-column label="CPU（req/alloc）" min-width="180">
        <template #default="{ row }">{{ cpuText(row) }}</template>
      </el-table-column>
      <el-table-column label="内存（req/alloc）" min-width="200">
        <template #default="{ row }">{{ memText(row) }}</template>
      </el-table-column>
      <el-table-column label="GPU / 预估剩余" min-width="175" v-if="nodes.some(n => n.gpu)">
        <template #default="{ row }">
          <template v-if="row.gpu">
            <div>{{ row.gpu.product || gpuState(row.gpu.discovery) }}</div>
            <template v-if="row.gpu.mode === 'WHOLE'">
              <div v-for="(r, key) in (row.gpu.resources as NonNullable<K8sNode['gpu']>['resources'])" :key="key">
                {{ row.gpu.nominalGb ?? '—' }} GB · 剩余 {{ r.remaining ?? '—' }} 张
              </div>
            </template>
            <small v-else-if="row.gpu.discovery === 'REPORTED'">{{ gpuState(row.gpu.mode) }}</small>
          </template>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column prop="internalIp" label="IP" min-width="140" />
      <el-table-column label="Pod 数（实际/上限）" min-width="150">
        <template #default="{ row }">{{ podCountText(row) }}</template>
      </el-table-column>
      <el-table-column label="加入时间" min-width="160">
        <template #default="{ row }">{{ fmtDate(row.creationTime) }}</template>
      </el-table-column>


      <el-table-column width="64" fixed="right">
        <template #default="{ row }">
          <el-dropdown trigger="click">
            <el-button link type="primary" :icon="MoreFilled" />
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="onCordon(row)">
                  <el-button link :type="row.unschedulable ? 'success' : 'warning'" :loading="cordonBusy === row.name">
                  {{ row.unschedulable ? 'Uncordon' : 'Cordon' }}
                </el-button></el-dropdown-item>
                <el-dropdown-item divided style="color: var(--el-color-danger)" @click="openDrain(row)">
                  <el-button link type="danger">Drain</el-button>
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
      </el-table-column>
    </el-table>

    <section v-if="specs.length" class="gpu-catalog">
      <h3>整卡规格目录</h3>
      <el-table :data="specs" row-key="id" stripe>
        <el-table-column prop="product" label="具体型号" min-width="170" />
        <el-table-column label="单卡显存"><template #default="{ row }">{{ row.nominalGb }} GB</template></el-table-column>
        <el-table-column label="可调度总量 / 预估剩余"><template #default="{ row }">{{ row.allocatable ?? '—' }} / {{ row.remaining ?? '—' }} 张</template></el-table-column>
        <el-table-column label="供给节点"><template #default="{ row }">{{ row.supply.map((s: GpuSpec['supply'][number]) => s.node).join('、') }}</template></el-table-column>
        <el-table-column label="配额能力"><template #default="{ row }">{{ row.quotaMode === 'NATIVE_KEY' ? '独立资源键' : row.supply.every((s: GpuSpec['supply'][number]) => s.resourceKey === 'nvidia.com/gpu') ? '通用键 · 分规格配额见命名空间' : '仅支持总量配额' }}</template></el-table-column>
      </el-table>
    </section>

    <GpuValidationPanel v-if="clusterId" :cluster-id="clusterId" />

    <NodeDrainDialog v-if="drainVisible && drainTarget && clusterId" :key="clusterId + '/' + drainTarget.name"
      :cluster-id="clusterId" :name="drainTarget.name" @close="drainVisible = false" @drained="load" />
  </div>
</template>

<style scoped>
.ml-1 { margin-left: 6px; }
.gpu-catalog { margin-top: 16px; }
.gpu-catalog h3 { margin: 0 0 8px; }
</style>

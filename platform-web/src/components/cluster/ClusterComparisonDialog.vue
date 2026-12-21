<script setup lang="ts">
import { computed, ref } from 'vue'
import { clusterApi } from '@/api'
import type { K8sCluster, K8sComponentStatus } from '@/types'
import { compareClusters } from '@/utils/clusterComparison'
import { fmtDate } from '@/utils/format'

const props = defineProps<{ clusters: K8sCluster[] }>()
const visible = defineModel<boolean>({ required: true })
const selected = ref<string[]>([])
const compared = ref<K8sCluster[]>([])
const components = ref<Record<string, K8sComponentStatus[]>>({})
const messages = ref<Record<string, string>>({})
const loading = ref(false)
const filter = ref<'all' | 'different' | 'unknown'>('all')
const rows = computed(() => compareClusters(compared.value, components.value))
const shown = computed(() => rows.value.filter(row => filter.value === 'all'
  || (filter.value === 'different' ? row.different : row.incomplete)))

function open() {
  if (loading.value) return
  selected.value = selected.value.filter(id => props.clusters.some(c => c.clusterId === id))
  if (selected.value.length < 2) selected.value = props.clusters.slice(0, 2).map(c => c.clusterId)
  if (selected.value.length > 1) void compare()
}

async function compare() {
  if (loading.value || selected.value.length < 2) return
  loading.value = true
  const targets = props.clusters.filter(c => selected.value.includes(c.clusterId))
  compared.value = targets
  components.value = {}
  messages.value = {}
  const queue = [...targets]
  async function readNext() {
    let cluster
    while ((cluster = queue.shift())) {
      const id = cluster.clusterId
      if (!cluster.enabled || cluster.status === 'DISCONNECTED' || cluster.status === 'ERROR') {
        messages.value[id] = cluster.enabled ? '连接异常，组件未知' : '已停用，组件未知'
        continue
      }
      try {
        components.value[id] = await clusterApi.components(id)
      } catch {
        messages.value[id] = '组件读取失败，可重新对比'
      }
    }
  }
  try {
    await Promise.all([readNext(), readNext()])
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="集群版本与配置对比" width="min(1140px, 96vw)" top="5vh" @open="open">
    <div class="compare-controls">
      <el-select v-model="selected" multiple filterable :multiple-limit="4" :disabled="loading"
                 aria-label="待对比集群" placeholder="选择 2 至 4 个集群">
        <el-option v-for="cluster in clusters" :key="cluster.clusterId" :value="cluster.clusterId"
                   :label="cluster.clusterName" />
      </el-select>
      <el-button type="primary" :loading="loading" :disabled="selected.length < 2" @click="compare">对比</el-button>
      <el-radio-group v-model="filter" size="small" aria-label="筛选对比项">
        <el-radio-button value="all">全部</el-radio-button>
        <el-radio-button value="different">有差异</el-radio-button>
        <el-radio-button value="unknown">含未知</el-radio-button>
      </el-radio-group>
    </div>
    <el-table v-if="compared.length > 1" v-loading="loading" :data="shown" row-key="key" stripe
              max-height="65vh" empty-text="没有符合筛选条件的对比项">
      <el-table-column label="对比项" fixed min-width="190">
        <template #default="{ row }">
          <div>{{ row.label }}</div>
          <small>{{ row.source }}</small>
        </template>
      </el-table-column>
      <el-table-column v-for="(cluster, index) in compared" :key="cluster.clusterId" min-width="165" show-overflow-tooltip>
        <template #header>
          <router-link :to="{ path: '/clusters/detail', query: { clusterId: cluster.clusterId } }">
            {{ cluster.clusterName }}
          </router-link>
          <small>{{ cluster.lastHeartbeatTime ? '最近心跳 ' + fmtDate(cluster.lastHeartbeatTime) : '暂无心跳记录' }}</small>
          <small v-if="messages[cluster.clusterId]" class="probe-error">{{ messages[cluster.clusterId] }}</small>
        </template>
        <template #default="{ row }">
          <el-tooltip v-if="row.tips" :content="row.tips[index]">
            <span>{{ row.values[index] ?? '未知' }}</span>
          </el-tooltip>
          <template v-else>{{ row.values[index] ?? '未知' }}</template>
        </template>
      </el-table-column>
      <el-table-column label="结果" width="122">
        <template #default="{ row }">
          <el-tag v-if="row.different" type="warning" size="small">有差异</el-tag>
          <el-tag v-if="row.incomplete" type="info" size="small">含未知</el-tag>
          <span v-if="!row.different && !row.incomplete">{{ row.comparable ? '一致' : '无可比项' }}</span>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else description="至少选择两个已登记集群进行对比" />
  </el-dialog>
</template>

<style scoped>
.compare-controls { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-bottom: 16px; }
.compare-controls .el-select { flex: 1 1 260px; }
small { display: block; color: var(--text-3); font-weight: normal; line-height: 1.45; }
.probe-error { color: var(--el-color-warning-dark-2); }
.el-tag + .el-tag { margin-left: 3px; }
a { color: var(--accent); }
</style>

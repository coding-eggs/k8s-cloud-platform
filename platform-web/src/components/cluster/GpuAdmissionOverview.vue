<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import { clusterApi } from '@/api'
import type { K8sCluster } from '@/types'
import { admissionStatus, mapClusters, type GpuEntry, type GpuHook } from '@/utils/gpuAdmissionOverview'

const visible = defineModel<boolean>({ required: true })
const props = defineProps<{ clusters: K8sCluster[]; canSync: boolean }>()
const router = useRouter()
const entry = ref<GpuEntry | null>(null)
const filter = ref('')
const loading = ref(false)
const syncing = ref('')
const feedback = ref('')
const failure = ref(false)
type Item = { cluster: K8sCluster; hook: GpuHook; error?: string; time?: string }
const groups = ref<Record<string, Item[]>>({})
const rows = computed(() => props.clusters.flatMap(c => groups.value[c.clusterId] ?? [])
  .map(item => ({ ...item, status: admissionStatus(entry.value, item.hook) }))
  .filter(item => !filter.value || filter.value === item.status))
let disposed = false
onBeforeUnmount(() => { disposed = true })

async function inspect(cluster: K8sCluster) {
  if (disposed) return
  const id = cluster.clusterId
  let hooks: GpuHook[] = []
  let error: string | undefined
  try {
    const result = await clusterApi.gpuInspection(id)
    error = result.error
    hooks = result.hooks
  } catch {
    error = '请求失败或超时，请检查集群连接及权限'
  }
  const time = new Date().toLocaleTimeString()
  if (error || !hooks.length) hooks = [{ state: error ? 'FAILED' : 'NONE' }]
  groups.value[id] = hooks.map(hook => ({ cluster, hook, error, time }))
}

async function refresh(only?: K8sCluster) {
  if (loading.value || disposed) return
  loading.value = true
  const scope = only ? [only] : props.clusters
  for (const cluster of scope) groups.value[cluster.clusterId] = [{ cluster, hook: { state: 'LOADING' } }]
  try {
    entry.value = await clusterApi.gpuEntry().catch(() => null)
    await mapClusters(scope, inspect)
  } finally {
    loading.value = false
  }
}

function details({ cluster, hook }: Item) {
  const { name, configuration, uid } = hook
  if (!name || !configuration || !uid) return
  void router.push({ name: 'cluster-detail', query: {
    clusterId: cluster.clusterId, extension: 'Validating', resource: name, configuration, uid,
  } })
}

async function sync(cluster: K8sCluster) {
  if (!props.canSync || !entry.value?.port || syncing.value) return
  const id = cluster.clusterId
  const changes = groups.value[id]?.filter(r => admissionStatus(entry.value,r.hook) === '端口错误')
    .map(r => (r.hook.namespace ?? '—') + ' · ' + r.hook.port + ' → ' + entry.value?.port)
  if (!changes?.length) return
  try {
    await ElMessageBox.confirm(changes.join('，') + '。执行时将重新查询当前发布端口，仅同步此集群。',
      '同步 ' + cluster.clusterName + ' 的 GPU 准入地址', { confirmButtonText: '重新同步', cancelButtonText: '取消' })
  } catch { return }
  syncing.value = id
  feedback.value = ''
  try {
    const result = await clusterApi.syncGpuAdmission(id)
    failure.value = !!result.failed.length
    const messages = []
    if (result.verified.length) messages.push('回读与探针通过 · ' + result.verified.join('、'))
    if (failure.value) messages.push('未完成 · ' + result.failed.join('、'))
    feedback.value = cluster.clusterName + ' · ' + (messages.join('。') || '无需更改，请核对当前状态')
  } catch {
    failure.value = true
    feedback.value = cluster.clusterName + ' · 同步未确认，请刷新后重试'
  } finally {
    await refresh(cluster)
    syncing.value = ''
  }
}
onMounted(() => refresh())
</script>

<template>
  <el-drawer v-model="visible" title="GPU 准入" size="min(1100px, 96vw)" append-to-body>
    <div class="toolbar">
      <strong v-if="entry?.host && entry.port">当前入口　https://{{ entry.host }}:{{ entry.port }}</strong>
      <span v-else>{{ loading ? '正在查询 HTTPS 入口' : '无法确认当前 HTTPS 端口，已暂停手动同步' }}</span>
      <el-select v-model="filter" placeholder="全部状态" clearable style="width: 150px">
        <el-option v-for="status in ['端口错误', '查询失败', '规则缺失', '规则异常', '域名错误']" :key="status" :value="status" />
      </el-select>
      <el-button :loading="loading" :disabled="!!syncing" @click="feedback = ''; refresh()">刷新</el-button>
    </div>
    <el-alert v-if="feedback" :type="failure ? 'warning' : 'info'" :title="feedback" @close="feedback = ''" />
    <el-table :data="rows" empty-text="暂无符合条件的集群" stripe>
      <el-table-column label="集群" min-width="135">
        <template #default="{ row }">{{ row.cluster.clusterName }}<div class="note">{{ row.time }}</div></template>
      </el-table-column>
      <el-table-column label="GPU 准入 Webhook" min-width="245">
        <template #default="{ row }">
          <div v-if="row.hook.namespace">{{ row.hook.namespace }}</div>
          <a v-if="row.hook.uid && row.hook.name" href="#" class="hook" @click.prevent="details(row)">{{ row.hook.name }}</a>
          <span v-else>{{ row.error || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="实际回调地址" min-width="170">
        <template #default="{ row }">{{ row.hook.host ? row.hook.host + ':' + row.hook.port : '—' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="125">
        <template #default="{ row }">
          <el-tag :type="row.status === '端口正常' ? 'success' : ['端口错误','查询失败','规则缺失','规则异常','域名错误','登记缺失'].includes(row.status) ? 'danger' : 'info'">{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="126">
        <template #default="{ row }">
          <el-button v-if="row.status === '查询失败'" link type="primary" :disabled="loading || !!syncing" @click="refresh(row.cluster)">重试</el-button>
          <el-button v-else-if="row.status === '端口错误' && canSync" link type="primary" :loading="syncing === row.cluster.clusterId"
            :disabled="loading || !!syncing" @click="sync(row.cluster)">重新同步地址</el-button>
        </template>
      </el-table-column>
    </el-table>
    <p class="note">端口正常仅表示地址中的端口正确。集群离线期间可能仍在使用旧地址，请在复用旧端口前核实。</p>
  </el-drawer>
</template>

<style scoped>
.toolbar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.toolbar > :first-child { margin-right: auto; }
.hook { color: var(--el-color-primary); overflow-wrap: anywhere; }
.note { color: var(--text-3); font-size: 12px; }
</style>

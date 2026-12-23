<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { K8sEditableField, K8sNode, K8sStorageClass } from '@/types'

const props = defineProps<{
  fields: K8sEditableField[]
  values: Record<string, any>
  classes: K8sStorageClass[]
  loadNodes?: () => Promise<K8sNode[]>
  locked: boolean
}>()

const nodes = ref<K8sNode[]>([])
const loading = ref(false)
const failed = ref(false)
async function refresh() {
  loading.value = true
  failed.value = false
  try {
    nodes.value = await props.loadNodes?.() ?? []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
onMounted(refresh)

const options = computed(() => nodes.value.map(node => {
  const host = node.labels?.['kubernetes.io/hostname']
  let reason = ''
  if (!host) reason = '缺少 hostname 标签'
  else if (nodes.value.filter(n => n.labels?.['kubernetes.io/hostname'] === host).length !== 1) reason = 'hostname 重复'
  else if (node.labels?.['kubernetes.io/os'] !== 'linux') reason = '需要 Linux'
  else if (node.unschedulable || node.status !== 'True') reason = '不可调度'
  else if (node.taints?.some(t => t.effect === 'NoSchedule' || t.effect === 'NoExecute')) reason = '有调度污点'
  const label = host && host !== node.name ? node.name + ' (' + host + ')' : node.name
  return { host, name: node.name, label: reason ? label + ' · ' + reason : label, reason }
}))

const defaultClass = computed(() => props.classes.find(sc => sc.isDefault))
const rows = computed(() => props.fields.filter(f => f.type === 'node').flatMap(node => {
  const group = props.fields.filter(f => f.group === node.group)
  const storage = group.find(f => f.type === 'storageClass')
  const size = group.find(f => f.type === 'size')
  if (!storage || !size) return []
  const selected = props.values[storage.key]
  const sc = selected ? props.classes.find(sc => sc.name === selected) : defaultClass.value
  const driver = sc?.provisioner ?? ''
  return [{
    name: node.group, storage, size, node,
    local: driver.includes('local-path') || driver === 'kubernetes.io/no-provisioner',
    nfs: driver.includes('nfs') && ['Prometheus', 'Thanos Receive'].includes(node.group ?? ''),
  }]
}))
</script>

<template>
  <div class="volumes">
    <table>
      <thead><tr><th>组件</th><th>存储类</th><th>容量</th><th>部署节点</th></tr></thead>
      <tbody>
        <tr v-for="row in rows" :key="row.node.key">
          <th>{{ row.name }}</th>
          <td>
            <el-select v-model="values[row.storage.key]" clearable filterable :disabled="locked"
                       :aria-label="row.storage.label" :placeholder="locked ? '安装时的默认存储类' : defaultClass?.name || '集群默认'">
              <el-option v-for="sc in classes" :key="sc.name" :value="sc.name" :disabled="!!sc.unavailableReason">
                {{ sc.name }} {{ sc.unavailableReason || sc.warning }}
              </el-option>
            </el-select>
          </td>
          <td><el-input v-model="values[row.size.key]" :aria-label="row.size.label" :disabled="locked" placeholder="如 50Gi" /></td>
          <td>
            <el-select v-model="values[row.node.key]" clearable filterable :disabled="locked" :loading="loading"
                       :aria-label="row.node.label" placeholder="自动调度" value-on-clear="">
              <el-option v-for="opt in options" :key="opt.name" :value="opt.host ?? opt.name"
                         :label="opt.label" :disabled="!!opt.reason" />
            </el-select>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
  <div class="notes">
    <div v-if="failed">节点列表加载失败。<el-button link type="primary" @click="refresh">重试</el-button></div>
    <div v-if="locked">这里显示安装配置。扩容请查看 PVC，变更存储类或固定节点前需迁移数据。</div>
    <div v-else>容量需带单位，如 50Gi。留空时使用集群默认存储类，由调度器选择节点。</div>
    <div v-if="rows.some(r => r.local)">本地卷会绑定首次调度的节点。该节点离线时，使用此卷的 Pod 需等待节点恢复。</div>
    <div v-if="rows.some(r => r.nfs)" class="warning">
      {{ rows.filter(r => r.nfs).map(r => r.name).join('、') }} 使用 NFS 可能损坏时序数据，建议选择本地或块存储。
    </div>
  </div>
</template>

<style scoped>
.volumes { overflow-x: auto; }
table { width: 100%; min-width: 640px; table-layout: fixed; border-collapse: collapse; font-size: 14px; }
th, td { text-align: left; padding: 7px 10px; border-bottom: 1px solid var(--el-border-color-lighter); }
th { font-weight: 500; color: var(--el-text-color-regular); }
thead { background: var(--el-fill-color-light); }
th:nth-child(3) { width: 16%; }
.notes { margin: 12px 10px 18px; line-height: 1.7; font-size: 13px; color: var(--el-text-color-secondary); }
.warning { color: var(--el-color-warning); }
</style>

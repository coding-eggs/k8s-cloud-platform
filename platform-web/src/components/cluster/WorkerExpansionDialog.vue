<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '@/api/http'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import { buildZip } from '@/utils/clusterInstall/zip'
import { makeWorkerPlan, validateWorkers, type WorkerHost, type WorkerStatus } from '@/utils/clusterInstall/workers'
import inventoryScript from '@/utils/clusterInstall/worker_inventory.py?raw'

const props = defineProps<{ clusterId: string }>()
const perm = usePermission()
const open = ref(false)
const busy = ref(false)
const loading = ref(false)
const loadError = ref('')
const history = ref<WorkerStatus[]>([])
const blank = (): WorkerHost => ({ name: '', ip: '', sshUser: 'root', sshPort: 22 })
const hosts = ref([blank()])
const phases = { WAITING: '等待注册', REGISTERED: '已注册，未就绪', READY: 'Ready', TIMEOUT: '等待超时', CANCELLED: '已结束跟踪' }
const jobs = computed(() => {
  const groups = new Map<string, WorkerStatus[]>()
  for (const item of history.value) {
    const group = groups.get(item.jobId)
    if (group) group.push(item)
    else groups.set(item.jobId, [item])
  }
  return Array.from(groups.values())
})
let generation = 0
let refreshTimer: ReturnType<typeof setTimeout> | undefined

function closed() {
  generation++
  clearTimeout(refreshTimer)
  loading.value = false
}
onBeforeUnmount(closed)
async function load() {
  const seq = ++generation
  clearTimeout(refreshTimer)
  loading.value = true
  try {
    const rows = await http.get<never, WorkerStatus[]>('/nodes/expansion/list', { params: { clusterId: props.clusterId } })
    if (seq !== generation || !open.value) return
    history.value = rows
    loadError.value = ''
    if (rows.some(row => row.phase === 'WAITING' || row.phase === 'REGISTERED')) {
      refreshTimer = setTimeout(() => { void load() }, 15000)
    }
  } catch {
    if (seq === generation) loadError.value = '读取跟踪记录失败，请刷新重试。'
  } finally {
    if (seq === generation) loading.value = false
  }
}
function download(rows: WorkerStatus[]) {
  const first = rows[0]
  if (!first) return
  const files = makeWorkerPlan(first.clusterId, first.clusterUid, rows.map(r => r.host), inventoryScript)
  const url = URL.createObjectURL(buildZip(files))
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = 'worker-expansion-' + first.jobId + '.zip'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
let active = true
onBeforeUnmount(() => { active = false })
async function register() {
  if (busy.value) return
  const issues = validateWorkers(hosts.value)
  if (issues.length) { ElMessage.warning(issues[0]); return }
  busy.value = true
  try {
    const rows = await http.post<never, WorkerStatus[]>('/nodes/expansion/create', {
      clusterId: props.clusterId, workers: hosts.value,
    })
    if (!active) return
    download(rows)
    hosts.value = [blank()]
    ElMessage.success('已登记工作节点，请在原 Kubespray 控制机执行扩容包。')
    if (open.value) await load()
  } catch { /* 请求拦截器显示原因 */ }
  finally { busy.value = false }
}
async function action(jobId: string, operation: 'recheck' | 'cancel') {
  if (busy.value) return
  if (operation === 'cancel') {
    try { await ElMessageBox.confirm('结束本批尚未就绪节点的跟踪并释放登记名称和地址？', '结束跟踪') }
    catch { return }
  }
  if (!active) return
  busy.value = true
  try {
    await http.post('/nodes/expansion/' + operation, { clusterId: props.clusterId, jobId })
    if (active && open.value) await load()
  } catch { /* 请求拦截器显示原因 */ }
  finally { busy.value = false }
}
</script>
<template>
  <el-button v-if="perm.has(apiCodes.clusterManage)" type="primary" :disabled="!clusterId" @click="open = true">
    添加工作节点
  </el-button>
  <el-dialog v-model="open" title="添加工作节点" width="min(920px, 95vw)" @open="load" @close="closed">
    <p>目标集群 {{ clusterId }}。请准备原 Kubespray checkout 及 YAML 或 INI inventory，平台将按节点名称和 InternalIP 跟踪就绪状态。</p>
    <p>扩容脚本通过 SSH 识别 WSL，并在节点首次注册时添加标签。WSL 沿用 Windows 显卡驱动，请在 WSL 内配置 Toolkit 和容器运行时。</p>
    <el-table :data="hosts">
      <el-table-column label="预期节点名称" min-width="145">
        <template #default="{ row }"><el-input v-model.trim="row.name" aria-label="预期节点名称" placeholder="worker-03" /></template>
      </el-table-column>
      <el-table-column label="节点 IPv4" min-width="145">
        <template #default="{ row }"><el-input v-model.trim="row.ip" aria-label="节点 IPv4" placeholder="10.0.0.3" /></template>
      </el-table-column>
      <el-table-column label="SSH 用户" min-width="100">
        <template #default="{ row }"><el-input v-model.trim="row.sshUser" aria-label="SSH 用户" /></template>
      </el-table-column>
      <el-table-column label="SSH 端口" width="150">
        <template #default="{ row }"><el-input-number v-model="row.sshPort" aria-label="SSH 端口" :min="1" :max="65535" :controls="false" style="width: 100%" /></template>
      </el-table-column>
      <el-table-column width="62"><template #default="{ $index }"><el-button link :disabled="hosts.length < 2 || busy" @click="hosts.splice($index, 1)">移除</el-button></template></el-table-column>
    </el-table>
    <div class="actions">
      <el-button :disabled="busy || hosts.length >= 100" @click="hosts.push(blank())">增加一行</el-button>
      <el-button type="primary" :loading="busy" @click="register">登记并下载扩容包</el-button>
    </div>
    <div class="history-heading"><h3>扩容记录</h3><el-button link :loading="loading" @click="load">刷新记录</el-button></div>
    <el-alert v-if="loadError" :title="loadError" type="warning" :closable="false" />
    <p v-else-if="!jobs.length && !loading">此集群暂无登记记录。</p>
    <section v-for="group in jobs" :key="group[0]!.jobId" class="job">
      <div class="history-heading">
        <strong>{{ new Date(group[0]!.startedAt).toLocaleString() }}</strong>
        <div>
          <el-button link @click="download(group)">下载扩容包</el-button>
          <el-button v-if="group.some(r => r.phase === 'TIMEOUT' || (!!r.error && ['WAITING','REGISTERED'].includes(r.phase)))" link :disabled="busy" @click="action(group[0]!.jobId, 'recheck')">重新检查</el-button>
          <el-button v-if="group.some(r => !['READY','CANCELLED'].includes(r.phase))" link :disabled="busy" @click="action(group[0]!.jobId, 'cancel')">结束跟踪</el-button>
        </div>
      </div>
      <small>上次检查 {{ new Date(group[0]!.checkedAt).toLocaleString() }}</small>
      <el-alert v-if="group[0]!.error" :title="group[0]!.error || ''" type="warning" :closable="false" />
      <el-table :data="group" size="small">
        <el-table-column prop="host.name" label="节点名称" />
        <el-table-column prop="host.ip" label="InternalIP" />
        <el-table-column label="状态"><template #default="{ row }: { row: WorkerStatus }">{{ phases[row.phase] }}</template></el-table-column>
      </el-table>
    </section>
  </el-dialog>
</template>
<style scoped>
.actions, .history-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.actions, .job { margin-top: 12px; }
.actions { margin-bottom: 24px; }
.job { border-top: 1px solid var(--el-border-color-light); padding-top: 12px; }
p, small { color: var(--el-text-color-secondary); }
</style>

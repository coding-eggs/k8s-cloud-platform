<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { clusterApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type { GpuValidation, GpuValidationStatus } from '@/types'
import GpuValidationEvidence from './GpuValidationEvidence.vue'
import { gpuSupportLabel, gpuValidationLabel, validationMessage, validationScope } from '@/utils/gpu'
import { fmtDate } from '@/utils/format'

const props = defineProps<{ clusterId: string; nodeName?: string }>()
const permissions = usePermission()
const canManage = computed(() => permissions.ready && permissions.has(apiCodes.clusterManage))
const rows = ref<GpuValidation[]>([])
const pool = ref('')
const pools = computed(() => [...new Set(rows.value.map(r => r.pool).filter((p): p is string => !!p))].sort())
const shown = computed(() => rows.value.filter(r =>
  (!props.nodeName || r.nodes.includes(props.nodeName)) && (!pool.value || r.pool === pool.value)))
const loading = ref(false)
const loadError = ref(false)
const retesting = ref<string[]>([])
const historyGroup = ref<GpuValidation | null>(null)
const historyRows = ref<GpuValidation[]>([])
const historyStatus = ref<'loading' | 'loaded' | 'error'>('loading')
const logId = ref('')
const logText = ref('')
const logStatus = ref<'loading' | 'loaded' | 'error'>('loading')
const tones = {
  PENDING: 'info', WAITING: 'warning', RUNNING: 'primary',
  PASSED: 'success', FAILED: 'danger', BLOCKED: 'warning',
} as const
function active(status: GpuValidationStatus) {
  return status === 'PENDING' || status === 'WAITING' || status === 'RUNNING'
}

let generation = 0
let listRequest = 0
let logRequest = 0
let historyRequest = 0
let timer: ReturnType<typeof setTimeout> | undefined
async function refresh() {
  clearTimeout(timer)
  if (!props.clusterId) return
  const request = ++listRequest
  loading.value = true
  try {
    const result = await clusterApi.gpuValidations(props.clusterId)
    if (request !== listRequest) return
    rows.value = result
    loadError.value = false
    if (pool.value && !pools.value.includes(pool.value)) pool.value = ''
    if (rows.value.some(r => active(r.status) && (!props.nodeName || r.nodes.includes(props.nodeName)))) {
      timer = setTimeout(refresh, 15000)
    }
  } catch {
    if (request === listRequest) loadError.value = true
  } finally {
    if (request === listRequest) loading.value = false
  }
}

async function retest(row: GpuValidation) {
  if (!canManage.value || active(row.status) || retesting.value.includes(row.groupKey)) return
  const context = generation
  retesting.value.push(row.groupKey)
  try {
    await clusterApi.retestGpu(props.clusterId, row.groupKey)
    if (generation !== context) return
    ElMessage.success('已提交新的 CUDA 验收任务')
    await refresh()
  } catch {
    // API 拦截器显示服务端原因
  } finally {
    if (generation === context) retesting.value = retesting.value.filter(k => k !== row.groupKey)
  }
}

function closeHistory() {
  historyRequest++
  historyGroup.value = null
  historyRows.value = []
  closeLog()
}
async function openHistory(row: GpuValidation) {
  const request = ++historyRequest
  historyGroup.value = row
  historyRows.value = []
  historyStatus.value = 'loading'
  try {
    const history = await clusterApi.gpuValidations(props.clusterId, row.groupKey)
    if (request !== historyRequest) return
    historyRows.value = history
    historyStatus.value = 'loaded'
  } catch {
    if (request === historyRequest) historyStatus.value = 'error'
  }
}

function closeLog() {
  logRequest++
  logId.value = ''
  logText.value = ''
}
async function openLog(id: string) {
  if (!canManage.value) return
  const request = ++logRequest
  logId.value = id
  logText.value = ''
  logStatus.value = 'loading'
  try {
    const text = await clusterApi.gpuValidationLog(props.clusterId, id)
    if (request !== logRequest || !canManage.value) return
    logText.value = text
    logStatus.value = 'loaded'
  } catch {
    if (request === logRequest) logStatus.value = 'error'
  }
}

function reset() {
  generation++
  listRequest++
  clearTimeout(timer)
  closeHistory()
  rows.value = []
  retesting.value = []
  pool.value = ''
  loading.value = loadError.value = false
}
watch(() => [props.clusterId, props.nodeName], () => { reset(); void refresh() }, { immediate: true })
watch(canManage, allowed => { if (!allowed) closeLog() })
onBeforeUnmount(reset)
</script>

<template>
  <section class="validation" aria-label="CUDA 验收">
    <header>
      <h3>CUDA 验收</h3>
      <el-select v-if="!nodeName && pools.length > 1" v-model="pool" clearable placeholder="全部节点池" aria-label="筛选节点池" size="small" class="pool-filter">
        <el-option v-for="p in pools" :key="p" :label="p" :value="p" />
      </el-select>
      <el-button size="small" :loading="loading" @click="refresh">刷新</el-button>
    </header>
    <p v-if="loadError" class="status-line" role="alert">读取验收记录失败，请刷新重试。</p>
    <p v-else-if="!shown.length" class="status-line" role="status">
      {{ loading ? '正在读取验收记录…' : nodeName ? '此节点暂无可验收的整卡 GPU。' : '此集群暂无可验收的整卡 GPU。' }}
    </p>
    <div v-else class="table-scroll">
      <table>
        <thead><tr><th scope="col">GPU 型号 / 单卡显存</th><th scope="col">NVIDIA 官方支持</th><th scope="col">平台实测</th><th scope="col">测试节点 / 完成时间</th></tr></thead>
        <tbody>
          <template v-for="row in shown" :key="row.groupKey">
            <tr>
              <td>
                <strong>{{ row.product || row.specId || '型号未知' }}<template v-if="row.baseline?.nominalGb"> · {{ row.baseline.nominalGb }} GB</template></strong>
                <small v-if="row.pool">节点池 {{ row.pool }}</small>
              </td>
              <td>{{ gpuSupportLabel(row.officialStatus) }}
                <small v-if="row.officialSource"><a v-if="/^https:\/\/docs\.nvidia\.com\//i.test(row.officialSource)" :href="row.officialSource" target="_blank" rel="noopener noreferrer">查看 NVIDIA 支持列表</a><template v-else>{{ row.officialSource }}</template></small>
              </td>
              <td><el-tag size="small" :type="tones[row.status] || 'info'">{{ gpuValidationLabel(row.status) }}</el-tag>
                <small>{{ validationScope(row) }}</small>
              </td>
              <td>{{ row.representative || (row.nodes.length === 1 ? row.nodes[0] : '尚未选定') }}
                <small v-if="row.finishedAt">{{ fmtDate(row.finishedAt) }}</small>
              </td>
            </tr>
            <tr class="evidence"><td colspan="4">
              <p v-if="row.message && row.message !== gpuValidationLabel(row.status)">{{ validationMessage(row) }}</p>
              <details><summary>验收详情<span v-if="row.attempt"> · 第 {{ row.attempt }} 次</span></summary>
                <GpuValidationEvidence :row="row" />
                <div class="actions">
                  <el-button v-if="row.id" size="small" @click="openHistory(row)">验收历史</el-button>
                  <el-button v-if="canManage && !active(row.status)" size="small" :loading="retesting.includes(row.groupKey)" @click="retest(row)">重新验收</el-button>
                  <el-button v-if="canManage && row.id" size="small" @click="openLog(row.id)">完整日志</el-button>
                </div>
              </details>
            </td></tr>
          </template>
        </tbody>
      </table>
    </div>
    <el-dialog :model-value="!!historyGroup" title="CUDA 验收历史" width="min(760px, 94vw)" append-to-body @update:model-value="closeHistory">
      <template v-if="historyGroup">
        <p>{{ historyGroup.product || historyGroup.specId }} · {{ validationScope(historyGroup) }}</p>
        <p v-if="historyStatus === 'loading'" role="status">正在读取历次验收…</p>
        <p v-else-if="historyStatus === 'error'" role="alert">验收历史读取失败。<el-button link type="primary" @click="openHistory(historyGroup)">重试</el-button></p>
        <p v-else-if="!historyRows.length">暂无验收历史。</p>
        <article v-for="attempt in historyRows" :key="attempt.id" class="history-attempt">
          <header>
            <strong>第 {{ attempt.attempt ?? '—' }} 次</strong>
            <el-tag size="small" :type="tones[attempt.status] || 'info'">{{ gpuValidationLabel(attempt.status) }}</el-tag>
            <el-button v-if="canManage && attempt.id" link type="primary" @click="openLog(attempt.id)">完整日志</el-button>
          </header>
          <p>测试节点 {{ attempt.representative || '尚未选定' }} · {{ attempt.finishedAt ? fmtDate(attempt.finishedAt) : '尚未完成' }}</p>
          <p v-if="attempt.message">{{ validationMessage(attempt) }}</p>
          <details><summary>测试环境与计算结果</summary><GpuValidationEvidence :row="attempt" /></details>
        </article>
      </template>
    </el-dialog>
    <el-dialog :model-value="!!logId && canManage" title="CUDA 验收日志" width="min(760px, 94vw)" append-to-body @update:model-value="closeLog">
      <p v-if="logStatus === 'loading'" role="status">正在读取日志…</p>
      <p v-else-if="logStatus === 'error'" role="alert">日志读取失败。<el-button link type="primary" @click="openLog(logId)">重试</el-button></p>
      <pre v-else>{{ logText || '暂无已归档日志。' }}</pre>
    </el-dialog>
  </section>
</template>

<style scoped>
.validation { min-width: 0; margin-block: 16px; font-size: 13px; color: var(--text-2); }
.validation header, .history-attempt header, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.validation h3 { margin: 0 auto 0 0; font-size: 15px; }
.pool-filter { width: 180px; }
.status-line { margin: 10px 0; }
.table-scroll { margin-top: 8px; overflow-x: auto; }
.validation table { width: 100%; min-width: 560px; border-collapse: collapse; text-align: left; }
.validation th, .validation td { vertical-align: top; padding: 8px 10px; overflow-wrap: anywhere; }
.validation th { border-bottom: 1px solid var(--border); }
.validation small { display: block; margin-top: 3px; font-size: 12px; color: var(--text-2); }
.evidence td { padding-top: 0; border-bottom: 1px solid var(--border); }
.evidence p { margin: 0 0 6px; white-space: pre-wrap; }
.validation summary, .validation a { color: var(--el-color-primary); cursor: pointer; }
.history-attempt { padding-block: 12px; border-top: 1px solid var(--border); }
.history-attempt p { margin: 6px 0; overflow-wrap: anywhere; }
.history-attempt summary { color: var(--el-color-primary); cursor: pointer; }
pre { max-height: 55vh; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>

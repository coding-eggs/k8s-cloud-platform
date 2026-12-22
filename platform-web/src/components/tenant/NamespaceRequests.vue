<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRouter } from 'vue-router'
import http from '@/api/http'
import { tenantApi } from '@/api'
import { canRetryAllocation, canRetryRecovery, canDestroyNamespace, namespaceStates as states } from '@/utils/namespaceRecovery'
import { usePermission } from '@/stores/permission'
import { useResourceContext } from '@/stores/context'
import type { NamespaceAllocation, K8sClusterOption, K8sNamespaceResourceStat } from '@/types'

import { canRequest, gpuRequestError } from '@/utils/gpuQuota'
import { gpuOptions, reviewGpu, gpuMode, gpuState, type GpuOptions, type GpuDraft, type GpuSnapshot } from '@/api/namespaceGpu'

interface QuotaItem {
  key: QuotaKey
  baseline?: number | null
  targetValue: number
  approvedValue?: number | null
}
interface RequestRow {
  clusterName?: string; reviewer?: string; reviewedAt?: string; createdAt?: string; executor?: string
  executionError?: string; previousExpiresAt?: number; sourceRequestId?: string
  id: string; tenantId: string; tenantName?: string; namespace: string; purpose: string; status: string; kind: string; applicant: string
  gpuItems?: GpuSnapshot[]
  quotaItems?: QuotaItem[]; quotaKey?: QuotaKey; targetValue?: number; baseline?: number; approvedValue?: number; reason?: string
  allocationId?: string; clusterId?: string; expiresAt?: number
}
import NamespaceRecoveryDialog from './NamespaceRecoveryDialog.vue'
import ExpansionUsagePanel from './ExpansionUsagePanel.vue'
import { getExpansionUsage } from '@/api/expansionUsage'
import { latestUsage } from '@/utils/expansionUsage'
const recoveryDialog = ref<InstanceType<typeof NamespaceRecoveryDialog>>()
const props = defineProps<{ tenantId?: string; admin: boolean; reviewQueue?: boolean; recoveryQueue?: boolean }>()
const perm = usePermission()
const ctx = useResourceContext()
const router = useRouter()
const rows = ref<RequestRow[]>([])
type AllocationRow = NamespaceAllocation & { tenantName?: string; clusterName?: string }
const allocations = ref<AllocationRow[]>([])
const clusters = ref<Pick<K8sClusterOption, 'clusterId' | 'clusterName'>[]>([])
const stat = ref<K8sNamespaceResourceStat>()
const kindNames: Record<string,string> = { OPEN:'开通空间', EXPAND:'配额扩容', RENEW:'续期' }
const quotaFields = {
  pods: { label: 'Pod 数量', unit: '个', factor: 1, hard: 'quotaPodsHard', used: 'quotaPodsUsed' },
  persistentVolumeClaims: { label: 'PVC 数量', unit: '个', factor: 1, hard: 'quotaPvcHard', used: 'quotaPvcUsed' },
  requestsCpu: { label: 'CPU 请求', unit: 'm', factor: 0.001, hard: 'quotaCpuHard', used: 'quotaCpuUsed' },
  requestsMemory: { label: '内存请求', unit: 'Mi', factor: 2 ** 20, hard: 'quotaMemHard', used: 'quotaMemUsed' },
  limitsCpu: { label: 'CPU 限制', unit: 'm', factor: 0.001, hard: 'quotaLimitCpuHard', used: 'quotaLimitCpuUsed' },
  limitsMemory: { label: '内存限制', unit: 'Mi', factor: 2 ** 20, hard: 'quotaLimitMemHard', used: 'quotaLimitMemUsed' },
} as const
type QuotaKey = keyof typeof quotaFields
const quotaKeys = Object.keys(quotaFields) as QuotaKey[]
const expansionKeys: QuotaKey[] = ['requestsCpu', 'limitsCpu', 'requestsMemory', 'limitsMemory', 'pods', 'persistentVolumeClaims']
const form = reactive({ sourceRequestId: undefined as string | undefined, id: '', kind: 'OPEN', clusterId: '', namespace: '', allocationId: '', purpose: '', expiresAt: null as Date | null })
const allocation = computed(() => allocations.value.find(row => row.id === form.allocationId))
function quotaDisabled(key: QuotaKey) {
  return form.kind === 'EXPAND' && stat.value?.[quotaFields[key].hard] == null
}
const targets = ref<Partial<Record<QuotaKey, number>>>({})
const expansionRows = computed(() => expansionKeys.map(key => {
  const field = quotaFields[key]
  const used = stat.value?.[field.used]
  const hard = stat.value?.[field.hard]
  const value = targets.value[key]
  const ratio = hard != null && hard > 0 && used != null ? used / hard : null
  return { key, field, used, hard, ratio, delta: hard != null && value != null ? value - inDisplayUnit(key, hard) : null }
}))
const loadingQuota = ref(false)
const loadingClusters = ref(false)
const clusterError = ref(false)
const reviewStat = ref<K8sNamespaceResourceStat>()
const quotaSampledAt = ref<number>()
const reviewSampledAt = ref<number>()
const currentError = ref('')
const reviewError = ref('')
const loadCurrent = latestUsage<Awaited<ReturnType<typeof getExpansionUsage>>>()
const loadReviewCurrent = latestUsage<Awaited<ReturnType<typeof getExpansionUsage>>>()

function fetchCurrent(review: boolean, id: string) {
  const error = review ? reviewError : currentError
  const stillSelected = review
    ? () => reviewing.value && active.value?.id === id
    : () => editing.value && form.kind === 'EXPAND' && form.allocationId === id
  error.value = ''
  if (!review) loadingQuota.value = true
  return (review ? loadReviewCurrent : loadCurrent)(() => getExpansionUsage({ id, review }, 'CURRENT'), data => {
    if (!stillSelected()) return
    if (review) {
      reviewStat.value = data.current
      reviewSampledAt.value = data.sampledAt
    } else {
      stat.value = data.current
      quotaSampledAt.value = data.sampledAt
      loadingQuota.value = false
    }
  }, reason => {
    if (!stillSelected()) return
    error.value = reason instanceof Error ? reason.message : '当前配额读取失败'
    if (!review) loadingQuota.value = false
  })
}
async function loadClusterChoices() {
  const id = form.id
  clusters.value = []
  clusterError.value = false
  loadingClusters.value = true
  try {
    const choices = await http.post<never, typeof clusters.value>('/namespace-requests/clusters')
    if (id === form.id) {
      clusters.value = choices
      if (!choices.some(c => c.clusterId === form.clusterId)) form.clusterId = ''
    }
  } catch { if (id === form.id) clusterError.value = true }
  finally { if (id === form.id) loadingClusters.value = false }
}

function toBase(key: QuotaKey, value: number): number {
  return quotaFields[key].unit === 'm' ? value / 1000 : value * quotaFields[key].factor
}
function inDisplayUnit(key: QuotaKey, value: number): number {
  return quotaFields[key].unit === 'm' ? Number((value * 1000).toFixed(6)) : value / quotaFields[key].factor
}
function formatQuota(key: QuotaKey, value?: number | null): string {
  return value == null ? '—' : `${inDisplayUnit(key, value).toLocaleString('zh-CN', { maximumFractionDigits: 6 })} ${quotaFields[key].unit}`
}
function itemsOf(row?: RequestRow): QuotaItem[] {
  if (row?.quotaItems) return row.quotaItems
  return row?.quotaKey && row.targetValue != null
    ? [{ key: row.quotaKey, baseline: row.baseline, targetValue: row.targetValue, approvedValue: row.approvedValue }]
    : []
}
const requestedItems = computed(() => {
  if (form.kind === 'RENEW') return []
  return quotaKeys.flatMap(key => {
    const value = targets.value[key]
    if (value == null || quotaDisabled(key)) return []
    return [{
      key,
      targetValue: toBase(key, value),
      baseline: form.kind === 'EXPAND' ? stat.value?.[quotaFields[key].hard] : null,
    }]
  })
})
const gpuDrafts = ref<GpuDraft[]>([])
const choices = ref<GpuOptions>()
const gpuError = ref('')
const gpuBusy = ref(false)
let gpuTicket = 0
function option(id: string) { return choices.value?.rows.find(row => row.specId === id) }
async function loadGpu() {
  const ticket = ++gpuTicket
  choices.value = undefined
  gpuError.value = ''
  gpuBusy.value = false
  if (!editing.value || form.kind === 'RENEW' || !(form.kind === 'OPEN' ? form.clusterId : form.allocationId)) return
  gpuBusy.value = true
  try {
    const result = await gpuOptions(form.kind === 'OPEN' ? { clusterId: form.clusterId } : { allocationId: form.allocationId })
    if (ticket === gpuTicket) choices.value = result
  } catch (error) {
    if (ticket === gpuTicket) gpuError.value = error instanceof Error ? error.message : '读取 GPU 规格失败'
  } finally {
    if (ticket === gpuTicket) gpuBusy.value = false
  }
}
const invalidRequest = computed(() => {
  if (gpuDrafts.value.some((row,i,rows) => gpuRequestError(option(row.specId), row.targetValue)
    || rows.findIndex(r => r.specId === row.specId) !== i)) return true
  if (form.kind === 'EXPAND' && !requestedItems.value.length && !gpuDrafts.value.length) return true
  return requestedItems.value.some(item => !Number.isSafeInteger(targets.value[item.key]) || item.targetValue <= 0
    || (form.kind === 'EXPAND' && (item.baseline == null || item.targetValue <= item.baseline)))
})
const editing = ref(false)
const active = ref<RequestRow>()
const reviewing = ref(false)
watch(() => [editing.value, form.id, form.clusterId, form.allocationId], () => { void loadGpu() })
const liveReview = ref<GpuOptions>()
const reviewGpuError = ref('')
let reviewTicket = 0
const balances = ref<GpuOptions>()
const balanceName = ref('')
const balanceError = ref('')
const balanceOpen = ref(false)
let balanceTicket = 0
async function showBalances(row: NamespaceAllocation) {
  const ticket = ++balanceTicket
  balanceOpen.value = true
  balanceName.value = row.namespace
  balances.value = undefined
  balanceError.value = ''
  try {
    const result = await gpuOptions({allocationId:row.id})
    if (ticket === balanceTicket) balances.value = result
  } catch (e) {
    if (ticket === balanceTicket) balanceError.value = e instanceof Error ? e.message : '读取 GPU 配额失败'
  }
}
const approving = ref(true)
const statusNames: Record<string, string> = { PENDING: '待审批', PROVISIONING: '已批准，执行中', EXEC_FAILED: '已批准，执行失败', EXEC_CLOSED: '已结束执行', APPROVED: '已批准，执行完成', REJECTED: '已驳回', WITHDRAWN: '已撤回' }
const isRetry = computed(() => ['PROVISIONING', 'EXEC_FAILED'].includes(active.value?.status ?? ''))
const reviewRows = computed(() => (active.value?.gpuItems ?? []).map(item => {
  const current = liveReview.value?.rows.find(row => row.specId === item.specId)
  const error = liveReview.value ? gpuRequestError(current, item.targetValue, isRetry.value) : ''
  return { item, current, error }
}))
const invalidGpuReview = computed(() => reviewRows.value.length > 0
  && (!liveReview.value || reviewRows.value.some(row => row.error)))
const reviewAction = computed(() => !approving.value ? (isRetry.value ? '结束执行' : '驳回') : isRetry.value ? '重试执行' : '批准')
const decision = reactive({ reason: '' })
const pending = ref(false)
const date = (ms?: number) => ms ? new Date(ms).toLocaleString() : '长期'
const queueScope = ref<'pending' | 'all'>('pending')
const queueLoading = ref(false)
const queueError = ref(false)
let queueRequest = 0
const retrying = ref('')
async function retryTask(row: AllocationRow, allocation = false) {
  if (retrying.value) return
  retrying.value = row.id
  try {
    if (allocation) await http.post('/tenant/namespace/retry', { id: row.id })
    else await http.post('/namespace-requests/retry', { allocationId: row.id, lifecycle: row.lifecycle })
    ElMessage.success(allocation ? '已重新完成分配' : '已重试当前步骤，请查看最新状态')
  } finally {
    retrying.value = ''
    await refresh()
  }
}

async function refresh() {
  if (props.reviewQueue || props.recoveryQueue) {
    const id = ++queueRequest
    queueLoading.value = true
    queueError.value = false
    try {
      if (props.recoveryQueue) {
        const result = await http.post<never, AllocationRow[]>('/namespace-requests/recovery-list')
        if (id === queueRequest) allocations.value = result
        return
      }
      const result = await http.post<never, RequestRow[]>('/namespace-requests/list', null,
        { params: { pendingOnly: queueScope.value === 'pending' } })
      if (id === queueRequest) rows.value = result
    } catch {
      if (id === queueRequest) { rows.value = []; allocations.value = []; queueError.value = true }
    } finally {
      if (id === queueRequest) queueLoading.value = false
    }
    return
  }
  if (!props.tenantId) return
  const data = await Promise.all([
    props.admin ? http.post<never,RequestRow[]>('/namespace-requests/list',null,{params:{tenantId:props.tenantId}})
      : http.post<never,RequestRow[]>('/namespace-requests/mine'),
    tenantApi.namespaceList({tenantId:props.tenantId}),
  ])
  rows.value = data[0]
  allocations.value = data[1]
}
let refreshTimer: number | undefined
onMounted(() => {
  void refresh()
  refreshTimer = window.setInterval(() => {
    if (document.hidden || queueLoading.value) return
    if (props.recoveryQueue || rows.value.some(r => r.status === 'PROVISIONING') || allocations.value.some(row => ['STOPPING','DELETING','RESTORING'].includes(row.lifecycle ?? ''))) void refresh()
  }, 10000)
})
onUnmounted(() => window.clearInterval(refreshTimer))
async function edit(kind: string, row?: NamespaceAllocation, source?: RequestRow) {
  const id = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('')
  Object.assign(form, { id, kind, sourceRequestId: source?.id, clusterId: row?.clusterId ?? source?.clusterId ?? '', namespace:row?.namespace ?? source?.namespace ?? '', allocationId:row?.id ?? '',
    purpose:source?.purpose ?? '', expiresAt:source?.expiresAt ? new Date(source.expiresAt) : null })
  gpuDrafts.value = (source?.gpuItems ?? []).map(({specId,targetValue}) => ({specId,targetValue}))
  targets.value = Object.fromEntries(itemsOf(source).map(item => [item.key, inDisplayUnit(item.key, item.targetValue)]))
  loadingQuota.value = false
  stat.value = undefined
  quotaSampledAt.value = undefined
  currentError.value = ''
  editing.value = true
  if (kind === 'OPEN') await loadClusterChoices()
  if (kind === 'EXPAND' && row) await fetchCurrent(false, row.id)
}
async function submit() {
  if (pending.value || invalidRequest.value || (form.kind === 'OPEN' && !form.clusterId)) return
  pending.value = true
  try {
    await http.post('/namespace-requests/submit', {
      ...form, expiresAt: form.expiresAt?.getTime(), quotaItems: requestedItems.value,
      gpuItems: gpuDrafts.value.map(row => ({ ...row, baseline: option(row.specId)?.hard ?? null })),
    })
    editing.value = false
    await refresh()
  } finally { pending.value = false }
}
async function review(row: RequestRow, approve: boolean) {
  approving.value = approve
  active.value = row
  decision.reason = ''
  reviewStat.value = undefined
  reviewSampledAt.value = undefined
  reviewError.value = ''
  reviewing.value = true
  const ticket = ++reviewTicket
  liveReview.value = undefined
  reviewGpuError.value = ''
  if (row.gpuItems?.length) {
    void reviewGpu(row.id).then(v => { if (ticket === reviewTicket) liveReview.value = v })
      .catch(e => { if (ticket === reviewTicket) reviewGpuError.value = e instanceof Error ? e.message : '读取 GPU 配额失败' })
  }
  if (row.kind === 'EXPAND') await fetchCurrent(true, row.id)
}
function resubmit(row: RequestRow) {
  const allocation = allocations.value.find(a => a.id === row.allocationId)
  if (row.kind !== 'OPEN' && !allocation) { ElMessage.warning('原空间分配已不存在'); return }
  void edit(row.kind, allocation, row)
}
async function withdraw(row: RequestRow) {
  if (pending.value) return
  try { await ElMessageBox.confirm('撤回后，这份申请将停止审批。', '撤回申请') } catch { return }
  pending.value = true
  try {
    const result = await http.post<never, RequestRow>('/namespace-requests/withdraw', null, { params: { id: row.id } })
    ElMessage.info(statusNames[result.status])
    await refresh()
  } finally { pending.value = false }
}
async function saveReview() {
  const approve = approving.value
  if (pending.value || !active.value || (approve ? invalidGpuReview.value : !decision.reason.trim())) return
  pending.value = true
  try {
    const result = await http.post<never, RequestRow>('/namespace-requests/review', {
      id: active.value.id, approve, reason: decision.reason.trim(), retry: isRetry.value,
    })
    const message = [result.reviewer, statusNames[result.status], result.executionError].filter(Boolean).join(' · ')
    if (result.status === 'PROVISIONING') ElMessage.info(message)
    else if (result.status === 'EXEC_FAILED' || (approve ? result.status !== 'APPROVED' : !['REJECTED','EXEC_CLOSED'].includes(result.status))) ElMessage.warning(message)
    else ElMessage.success(message)
    reviewing.value = false
    await refresh()
  } finally { pending.value = false }
}
async function enter(row: NamespaceAllocation) {
  ctx.state.loaded = false
  await ctx.load()
  if (ctx.locate(row.clusterId,row.namespace)) await router.push('/resources/workloads')
  else await ElMessageBox.alert('当前身份无法进入此空间')
}
</script>
<template>
  <section v-if="!reviewQueue" class="space-section">
    <header class="space-section__header">
      <h3>{{ recoveryQueue ? '待回收空间' : '已分配命名空间' }}</h3>
      <div class="space-section__actions">
        <el-button v-if="!admin" type="primary" @click="edit('OPEN')">申请命名空间</el-button>
        <el-button @click="refresh">刷新</el-button>
      </div>
    </header>
    <el-table v-loading="queueLoading && allocations.length === 0" :data="allocations"
        :empty-text="queueError ? '加载失败，请刷新重试' : recoveryQueue ? '暂无待回收空间' : '尚未分配命名空间'">
      <el-table-column v-if="recoveryQueue" label="租户"><template #default="{row}">{{ row.tenantName || row.tenantId }}</template></el-table-column>
      <el-table-column prop="namespace" label="命名空间" /><el-table-column label="集群"><template #default="{row}">{{ row.clusterName || row.clusterId }}</template></el-table-column>
      <el-table-column label="有效期"><template #default="{row}">{{ date(row.expiresAt) }}</template></el-table-column>
      <el-table-column label="状态" min-width="185"><template #default="{row}">
        {{ row.lifecycle === 'ACTIVE' && canRetryRecovery(row) ? '已到期，等待撤销访问' : states[row.lifecycle] || row.lifecycle }}
        <div v-if="row.lifecycleError" class="task-reason">{{ row.lifecycleError }}</div>
        <div v-if="row.requested && row.lifecycle === 'ALLOCATION_FAILED'">请在原命名空间申请中重试</div>
      </template></el-table-column>
      <el-table-column v-if="recoveryQueue" label="最近执行" min-width="155">
        <template #default="{row}">{{ row.lifecycleAttemptAt ? date(row.lifecycleAttemptAt) : '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" min-width="225"><template #default="{row}">
        <template v-if="!admin">
          <el-button v-if="perm.has('tenant:namespace:request')" link @click="showBalances(row)">GPU 配额</el-button>
          <el-button v-if="row.lifecycle === 'ACTIVE'" link @click="enter(row)">进入</el-button>
          <el-button v-if="row.lifecycle === 'ACTIVE'" link @click="edit('EXPAND',row)">申请配额扩容</el-button>
          <el-button v-if="row.expiresAt && ['ACTIVE','EXPIRED','STOPPED'].includes(row.lifecycle)" link @click="edit('RENEW',row)">申请续期</el-button>
        </template>
        <template v-else>
          <el-button v-if="recoveryQueue && canRetryRecovery(row) && perm.has('platform:namespace:reclaim')"
            size="small" :loading="retrying === row.id" @click="retryTask(row)">立即重试</el-button>
          <el-button v-if="recoveryQueue && canRetryAllocation(row) && perm.has('platform:allocation:manage')"
            size="small" :loading="retrying === row.id" @click="retryTask(row, true)">重试分配</el-button>
          <el-button v-if="['ACTIVE','EXPIRED'].includes(row.lifecycle) && perm.has('platform:namespace:reclaim')" type="primary" size="small" @click="recoveryDialog?.open(row, 'stop')">停止业务</el-button>
          <el-button v-if="canDestroyNamespace(perm, row.lifecycle)" plain size="small" type="danger" @click="recoveryDialog?.open(row, 'delete')">删除命名空间</el-button>
          <el-button v-if="row.lifecycle === 'STOPPED' && (!row.expiresAt || row.expiresAt > Date.now()) && perm.has('platform:namespace:reclaim')"
            size="small" @click="recoveryDialog?.open(row,'restore')">恢复空间</el-button>
        </template>
      </template></el-table-column>
    </el-table>
  </section>

  <section v-if="!recoveryQueue" class="space-section space-section--requests">
    <header class="space-section__header">
      <h3>{{ reviewQueue ? '租户申请审批' : admin ? '租户申请' : '我的申请' }}</h3>
      <div v-if="reviewQueue" class="space-section__actions">
        <el-radio-group v-model="queueScope" aria-label="申请状态" @change="refresh">
          <el-radio-button value="pending">待处理</el-radio-button>
          <el-radio-button value="all">全部申请</el-radio-button>
        </el-radio-group>
        <el-button @click="refresh">刷新</el-button>
      </div>
    </header>
    <el-table v-loading="queueLoading" :data="rows" :empty-text="queueError ? '申请加载失败，请刷新重试' : reviewQueue && queueScope === 'pending' ? '暂无待处理申请' : '暂无申请'">
      <el-table-column v-if="reviewQueue" label="租户"><template #default="{row}">{{ row.tenantName || row.tenantId }}</template></el-table-column>
      <el-table-column label="目标集群"><template #default="{row}">{{ row.clusterName || row.clusterId || '未指定' }}</template></el-table-column>
      <el-table-column label="提交时间" min-width="155"><template #default="{row}">{{ row.createdAt ? new Date(row.createdAt).toLocaleString() : '—' }}</template></el-table-column>
      <el-table-column label="类型"><template #default="{row}">{{ kindNames[row.kind] }}</template></el-table-column>
      <el-table-column prop="namespace" label="空间" /><el-table-column prop="applicant" label="申请人" />
      <el-table-column prop="purpose" label="用途"/><el-table-column label="结果"><template #default="{row}">
        {{ statusNames[row.status] || row.status }}
        <div v-if="row.reviewer">{{ row.reviewer }} {{ row.reviewedAt ? new Date(row.reviewedAt).toLocaleString() : '' }}</div>
        <div v-if="row.reason">{{ row.reason }}</div>
        <div v-if="row.executionError">{{ row.executor }} · {{ row.executionError }}</div>
        <ul v-if="row.gpuItems?.length" class="quota-summary"><li v-for="item in row.gpuItems" :key="item.specId">
          {{ item.product }} · {{ item.nominalGb }} GB：{{ item.baseline ?? 0 }} → {{ item.targetValue }} 张
        </li></ul>
        <ul v-if="itemsOf(row).length" class="quota-summary">
          <li v-for="item in itemsOf(row)" :key="item.key">
            {{ quotaFields[item.key].label }} {{ formatQuota(item.key, item.approvedValue ?? item.targetValue) }}
            <span v-if="item.approvedValue != null && item.approvedValue !== item.targetValue">
              （申请 {{ formatQuota(item.key, item.targetValue) }}）
            </span>
          </li>
        </ul>
      </template></el-table-column>
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{row}">
          <template v-if="admin && row.status === 'PENDING'">
            <el-button type="primary" size="small" @click="review(row, true)">批准</el-button>
            <el-button type="danger" plain size="small" @click="review(row, false)">驳回</el-button>
          </template>
          <el-button v-else-if="admin && ['PROVISIONING','EXEC_FAILED'].includes(row.status)" type="primary" size="small" @click="review(row, true)">重试执行</el-button>
          <el-button v-if="admin && row.status === 'EXEC_FAILED' && row.gpuItems?.length" type="warning" plain size="small" @click="review(row,false)">结束执行</el-button>
          <el-button v-if="!admin && row.status === 'PENDING'" size="small" :disabled="pending" @click="withdraw(row)">撤回</el-button>
          <el-button v-else-if="!admin && ['REJECTED','EXEC_CLOSED'].includes(row.status)" type="primary" plain size="small" @click="resubmit(row)">修改后重新申请</el-button>
        </template>
      </el-table-column>
    </el-table>
  </section>
  <el-dialog v-model="balanceOpen" :title="balanceName + ' · GPU 配额'" width="min(720px, 96vw)" append-to-body>
    <el-alert v-if="balanceError" :title="balanceError" type="error" :closable="false"/>
    <template v-else-if="balances">
      <p>{{ gpuState[balances.state] ?? balances.state }}</p>
      <el-table :data="balances.rows.filter(r => r.hard != null || r.used != null)" empty-text="此命名空间尚未设置 GPU 配额">
        <el-table-column label="型号 / 单卡显存"><template #default="{row}">{{ row.product ?? row.specId }} · {{ row.nominalGb ?? '—' }} GB</template></el-table-column>
        <el-table-column label="规格状态"><template #default="{row}">{{ gpuMode[row.mode] }}</template></el-table-column>
        <el-table-column label="集群可分配（张）" width="140">
          <template #default="{row}">{{ row.allocatable ?? '未知' }}
            <div v-if="row.allocatable != null && row.hard > row.allocatable" class="quota-warning">原配额已超出当前总量</div>
          </template>
        </el-table-column>
        <el-table-column label="上限 / 已用 / 剩余（张）"><template #default="{row}">{{ row.hard ?? '—' }} / {{ row.used ?? '—' }} / {{ row.remaining ?? '—' }}</template></el-table-column>
      </el-table>
    </template>
    <p v-else>正在读取 GPU 配额…</p>
  </el-dialog>
  <el-dialog v-model="editing" :title="form.kind === 'EXPAND' ? '申请配额扩容' : kindNames[form.kind]"
    :class="{ 'quota-expansion-dialog': form.kind === 'EXPAND' }"
    :width="form.kind === 'EXPAND' ? 'min(1040px, calc(100vw - 24px))' : 'min(640px, calc(100vw - 32px))'"
    :top="form.kind === 'EXPAND' ? '4vh' : undefined" append-to-body>
    <el-form label-position="top">
      <el-form-item v-if="form.kind === 'OPEN'" label="目标集群" required>
        <el-select v-model="form.clusterId" @change="gpuDrafts = []" placeholder="选择目标集群" :loading="loadingClusters" no-data-text="暂无可用集群" filterable>
          <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" />
        </el-select>
      </el-form-item>
      <el-alert v-if="form.kind === 'OPEN' && clusterError" type="error" :closable="false">集群列表加载失败 <el-button link @click="loadClusterChoices">重试</el-button></el-alert>
      <dl v-if="form.kind === 'EXPAND'" class="allocation-context">
        <div><dt>命名空间</dt><dd>{{ form.namespace }}</dd></div>
        <div><dt>集群</dt><dd>{{ allocation?.clusterName || form.clusterId }}</dd></div>
      </dl>
      <template v-else>
        <el-form-item label="命名空间名称"><el-input v-model="form.namespace" :disabled="form.kind !== 'OPEN'" /></el-form-item>
        <el-form-item label="申请原因"><el-input v-model="form.purpose" type="textarea" maxlength="1000" /></el-form-item>
      </template>
      <el-form-item v-if="form.kind !== 'EXPAND'" label="使用截止时间"><el-date-picker v-model="form.expiresAt" type="datetime" :placeholder="form.kind === 'OPEN' ? '留空申请长期使用' : '选择新的截止时间'"/></el-form-item>
      <fieldset v-if="form.kind === 'OPEN'" class="quota-section">
        <legend>资源配额</legend>
        <p class="quota-help">按需填写，留空表示不申请该项上限。</p>
        <div class="quota-grid">
          <el-form-item v-for="key in quotaKeys" :key="key" :label="quotaFields[key].label">
            <div class="quota-input">
              <el-input-number v-model="targets[key]" :min="1" :precision="0" :controls="false"
                :aria-label="quotaFields[key].label + '（' + quotaFields[key].unit + '）'"
                placeholder="选填" />
              <span class="quota-unit">{{ quotaFields[key].unit }}</span>
            </div>
          </el-form-item>
        </div>
      </fieldset>
      <fieldset v-if="form.kind !== 'RENEW' && (form.clusterId || form.allocationId)" class="quota-section">
        <legend>GPU 整卡配额</legend>
        <p v-if="gpuBusy">正在读取规格…</p>
        <p v-else-if="gpuError" role="status">{{ gpuError }} <el-button link @click="loadGpu">重试</el-button></p>
        <p v-else-if="!choices?.rows.length">当前集群未发现 GPU 整卡规格，请联系管理员检查节点和 DRA 驱动是否已上报设备。</p>
        <p v-else-if="!choices.rows.some(canRequest)">暂无可新增或扩容的 GPU 规格。请查看各规格的配额上限和集群可分配总量，或联系管理员检查设备状态。</p>
        <p v-else>每种规格最多可申请该规格的集群可分配总量，配额不预留显卡。{{ form.kind === 'EXPAND' ? '例如已有 1 张，想再增加 1 张，请填 2。' : '请填写该规格允许同时申请的总张数。' }}</p>
        <div v-for="(draft,i) in gpuDrafts" :key="i" class="gpu-request-row">
          <el-form-item label="GPU 型号 / 单卡显存">
            <el-select v-model="draft.specId" filterable :disabled="!choices?.rows.some(canRequest)" placeholder="选择规格">
              <el-option v-for="row in choices?.rows" :key="row.specId" :value="row.specId"
                :label="(row.product ?? row.specId) + ' · ' + (row.nominalGb ?? '—') + ' GB · ' + (row.mode === 'DRA' ? '集群可分配 ' + (row.allocatable ?? '—') + ' 张' : gpuMode[row.mode])"
                :disabled="!canRequest(row) || gpuDrafts.some((d,j) => j !== i && d.specId === row.specId)" />
            </el-select>
          </el-form-item>
          <el-form-item label="申请上限（张）"><el-input-number v-model="draft.targetValue" :disabled="!canRequest(option(draft.specId))" :min="1" :step="1" :controls="false" /></el-form-item>
          <el-button link @click="gpuDrafts.splice(i,1)">移除</el-button>
          <small v-if="option(draft.specId)">集群可分配 {{ option(draft.specId)?.allocatable ?? '—' }} 张 · 当前上限 {{ option(draft.specId)?.hard ?? 0 }} 张 · 已用 {{ option(draft.specId)?.used ?? '—' }} 张</small>
          <small v-if="draft.specId && draft.targetValue != null && choices && gpuRequestError(option(draft.specId), draft.targetValue)"
            class="quota-error" role="alert">{{ gpuRequestError(option(draft.specId), draft.targetValue) }}</small>
        </div>
        <el-button v-if="choices?.rows.some(row => canRequest(row) && !gpuDrafts.some(d => d.specId === row.specId))"
          @click="gpuDrafts.push({specId:''})">添加 GPU 规格</el-button>
      </fieldset>
      <template v-if="editing && form.kind === 'EXPAND'">
        <div class="quota-heading"><h3>调整配额</h3>
          <small v-if="quotaSampledAt">采集于 {{ new Date(quotaSampledAt).toLocaleString() }}</small>
        </div>
        <p class="quota-instruction">只填写需要扩容的资源，申请后上限须高于当前上限。</p>
        <p v-if="currentError" class="quota-error" role="status">当前配额不可用 · {{ currentError }} <el-button link @click="fetchCurrent(false, form.allocationId)">重试</el-button></p>
        <div v-loading="loadingQuota" class="expansion-grid" aria-label="配额调整">
          <div class="expansion-row expansion-head" aria-hidden="true">
            <span>资源</span><span>已用配额</span><span>当前上限</span><span>申请后上限</span><span>本次增加</span>
          </div>
          <div v-for="{ key, field, used, hard, ratio, delta } in expansionRows" :key="key" class="expansion-row"
            :class="{ 'row-edited': delta != null }" role="group" :aria-label="field.label">
            <strong class="resource-label">{{ field.label }}</strong>
            <div><small class="mobile-label">已用配额</small>
              <span :class="{ 'quota-full': ratio != null && ratio >= 1 }">{{ formatQuota(key, used) }}</span>
              <div v-if="ratio != null" class="quota-meter" aria-hidden="true"><i :class="{ full: ratio >= 1 }" :style="{ width: Math.min(100, ratio * 100) + '%' }" /></div>
            </div>
            <div><small class="mobile-label">当前上限</small>{{ stat && hard == null ? '未设上限' : formatQuota(key, hard) }}</div>
            <div><small class="mobile-label">申请后上限</small>
              <span v-if="stat && hard == null" class="unchanged">无需扩容</span>
              <div v-else class="target-input">
                <el-input-number :key="quotaDisabled(key) ? 'disabled' : 'enabled'" v-model="targets[key]" :min="1" :precision="0" :controls="false"
                  :disabled="quotaDisabled(key)" :aria-label="field.label + '（' + field.unit + '）'" placeholder="填写总量" />
                <span>{{ field.unit }}</span>
              </div>
            </div>
            <div><small class="mobile-label">本次增加</small>
              <strong v-if="delta != null && delta > 0" class="increase">+{{ formatQuota(key, toBase(key, delta)) }}</strong>
              <span v-else-if="delta != null" class="quota-error">须高于当前上限</span>
              <span v-else class="unchanged">—</span>
            </div>
          </div>
        </div>
        <el-form-item class="expansion-purpose" label="申请原因" required>
          <el-input v-model="form.purpose" type="textarea" :rows="2" maxlength="1000" placeholder="说明业务变化及扩容原因" />
        </el-form-item>
        <details :key="form.id" class="usage-details">
          <summary>近七天运行用量</summary>
          <ExpansionUsagePanel :target="{ id: form.allocationId, review: false }"
            :items="requestedItems" :current="stat" :sampled-at="quotaSampledAt" />
        </details>
      </template>
    </el-form>
    <template #footer>
      <span v-if="form.kind === 'EXPAND'" class="selection-count" aria-live="polite">已填写 {{ requestedItems.length + gpuDrafts.filter(row => row.specId && row.targetValue != null).length }} 项</span>
      <el-button type="primary" :loading="pending"
        :disabled="(form.kind === 'OPEN' && !form.clusterId) || !form.namespace || !form.purpose.trim() || (form.kind === 'RENEW' && !form.expiresAt) || invalidRequest"
        @click="submit">提交申请</el-button>
    </template>
  </el-dialog>
  <el-dialog v-model="reviewing" :title="reviewAction + ' · ' + active?.namespace" width="min(640px, calc(100vw - 32px))" append-to-body>
    <template v-if="active"><p v-if="reviewQueue">租户 · {{ active.tenantName || active.tenantId }}</p><p>{{ kindNames[active.kind] }} · {{ active.namespace }} · {{ active.purpose }}</p>
      <p v-if="active.kind !== 'EXPAND'"><template v-if="active.kind === 'RENEW' && active.previousExpiresAt">原截止时间 {{ date(active.previousExpiresAt) }} → </template>申请截止时间 {{ date(active.expiresAt) }}</p>
      <p>目标集群 · {{ active.clusterName || active.clusterId || '旧申请未指定集群，需驳回后重新申请' }}</p>
      <fieldset v-if="active.gpuItems?.length" class="quota-section">
        <legend>GPU 配额申请</legend>
        <p v-for="{ item, current, error } in reviewRows" :key="item.specId">{{ item.product }} · {{ item.nominalGb }} GB ·
          配额上限 {{ item.baseline ?? 0 }} → {{ item.targetValue }} 张
          <span v-if="current"> · 集群可分配 {{ current.allocatable ?? '—' }} 张</span>
          <span v-if="liveReview?.namespaceUid && current"> · 当前上限 {{ current.hard ?? 0 }} 张 · 已用 {{ current.used ?? '—' }} 张</span>
          <span v-if="error" class="quota-error" role="alert"> · {{ error }}</span>
        </p>
        <p v-if="reviewGpuError" role="status">{{ reviewGpuError }}</p>
        <p v-else-if="!liveReview" role="status">正在核对集群可分配总量…</p>
      </fieldset>
      <fieldset v-if="itemsOf(active).length" class="quota-section review-quotas">
        <legend>申请配额</legend>
        <ul>
          <li v-for="item in itemsOf(active)" :key="item.key">
            {{ quotaFields[item.key].label }} ·
            <template v-if="item.baseline != null">{{ formatQuota(item.key, item.baseline) }} → </template>
            {{ formatQuota(item.key, item.targetValue) }}
            <span v-if="active.kind === 'EXPAND'"> · 当前用量 {{ formatQuota(item.key, reviewStat?.[quotaFields[item.key].used]) }} / 当前上限 {{ formatQuota(item.key, reviewStat?.[quotaFields[item.key].hard]) }}</span>
          </li>
        </ul>
      </fieldset>
      <template v-if="reviewing && active.kind === 'EXPAND'">
        <p v-if="reviewError" role="status">当前配额不可用 · {{ reviewError }} <el-button link @click="fetchCurrent(true, active.id)">重试</el-button></p>
        <ExpansionUsagePanel :key="active.id" :target="{ id: active.id, review: true }"
          :items="itemsOf(active)" :current="reviewStat" :sampled-at="reviewSampledAt" />
      </template>
      <el-alert v-if="isRetry && !approving" type="warning" :closable="false">已创建的命名空间和已生效的配额会保留，可在命名空间详情核对。结束后可重新申请。</el-alert>
      <el-form v-if="!isRetry || !approving" label-position="top" @submit.prevent>
        <el-form-item :label="approving ? '审批意见（选填）' : isRetry ? '结束原因' : '驳回原因'" :required="!approving">
          <el-input v-model="decision.reason" type="textarea" :rows="3" maxlength="1000" show-word-limit
            :placeholder="approving ? '填写审批意见' : '请说明驳回原因，供申请人查看'" />
        </el-form-item>
      </el-form>
    </template>
    <template #footer>
      <el-button :disabled="pending" @click="reviewing = false">取消</el-button>
      <el-button :type="approving ? 'primary' : 'danger'" :loading="pending"
        :disabled="approving ? invalidGpuReview || (active?.kind === 'OPEN' && !active.clusterId) : !decision.reason.trim()"
        @click="saveReview">{{ '确认' + reviewAction }}</el-button>
    </template>
  </el-dialog>
  <NamespaceRecoveryDialog ref="recoveryDialog" @saved="refresh" />
</template>
<style scoped>
.task-reason { overflow-wrap: anywhere; color: var(--el-color-warning); font-size: 12px; }
.space-section {
  min-width: 0;
  padding-inline: 4px;
}
.space-section--requests {
  margin-top: 24px;
  padding-block: 20px 12px;
  border-top: 1px solid var(--border);
}
.space-section__header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 16px;
  margin-bottom: 12px;
}
.space-section__header h3 {
  margin: 0;
  color: var(--text-1);
  font-size: 16px;
  font-weight: 600;
  line-height: 24px;
}
.space-section__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.space-section__actions :deep(.el-button + .el-button) { margin-left: 0; }
.quota-section {
  min-width: 0;
  margin: 0;
  padding: 8px 16px 12px;
  border: 1px solid var(--el-border-color-light);
  border-radius: var(--el-border-radius-base);
}
.quota-section legend { padding-inline: 4px; font-weight: 600; }
.quota-help { margin: 0 0 4px; color: var(--text-2); font-size: 12px; }
.quota-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 16px; }
.quota-grid :deep(.el-form-item) { margin: 0; }
.quota-input { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; width: 100%; }
.quota-input :deep(.el-input-number) { flex: 1; min-width: 0; }
.quota-unit { min-width: 16px; color: var(--text-2); }
.gpu-request-row { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 12px; }
.gpu-request-row .el-form-item { margin: 0; }
.gpu-request-row .el-select { width: 230px; }
.gpu-request-row small { flex-basis: 100%; color: var(--text-2); }
.gpu-request-row .quota-error, .quota-error { color: var(--el-color-danger); }
.quota-warning { color: var(--el-color-warning); }
.quota-summary { list-style: none; padding: 0; margin: 4px 0 0; }
.review-quotas { margin-block: 16px; }

:global(.el-dialog.quota-expansion-dialog) {
  display: flex;
  flex-direction: column;
  max-height: 92dvh;
  padding: 0;
  overflow: hidden;
}
:global(.quota-expansion-dialog .el-dialog__header) { padding: 18px 24px 12px; }
:global(.quota-expansion-dialog .el-dialog__body) { overflow-y: auto; padding: 0 24px 14px; }
:global(.quota-expansion-dialog .el-dialog__footer) {
  display: flex; align-items: center; justify-content: space-between;
  padding: 12px 24px; border-top: 1px solid var(--border);
}
.allocation-context { display: flex; flex-wrap: wrap; gap: 4px 24px; margin: 0 0 18px; }
.allocation-context div { display: flex; align-items: baseline; gap: 8px; min-width: 0; }
.allocation-context dt, .quota-heading small, .quota-instruction, .selection-count, .unchanged { color: var(--text-2); font-size: 13px; }
.allocation-context dt { flex: none; }
.allocation-context dd { margin: 0; color: var(--text-1); font-weight: 600; overflow-wrap: anywhere; }
.quota-heading { display: flex; flex-wrap: wrap; gap: 4px 16px; justify-content: space-between; align-items: baseline; }
.quota-heading h3 { margin: 0; font-size: 16px; color: var(--text-1); }
.quota-instruction { margin: 4px 0 12px; }
.expansion-grid { border: 1px solid var(--border); border-radius: 8px; overflow: hidden; font-variant-numeric: tabular-nums; }
.expansion-row { display: grid; grid-template-columns: 1.05fr 1fr 1fr 1.25fr 1fr; align-items: center; gap: 14px; padding: 8px 16px; color: var(--text-1); }
.expansion-row + .expansion-row { border-top: 1px solid var(--border); }
.expansion-row > div { min-width: 0; overflow-wrap: anywhere; }
.expansion-head { background: var(--panel-hover); color: var(--text-2); font-size: 13px; font-weight: 600; }
.row-edited { background: var(--accent-soft); }
.quota-meter { height: 3px; width: min(88px, 100%); margin-top: 4px; border-radius: 2px; background: var(--border); overflow: hidden; }
.quota-meter i { display: block; height: 100%; background: var(--info); }
.quota-meter i.full { background: var(--danger); }
.quota-full, .quota-error { color: var(--danger); font-weight: 600; }
.target-input { display: flex; align-items: baseline; gap: 6px; color: var(--text-2); }
.target-input :deep(.el-input-number) { width: min(125px, 100%); min-width: 0; }
.target-input :deep(input) { text-align: left; }
.increase { color: var(--info); }
.expansion-purpose { margin: 16px 0; }
.usage-details { border-top: 1px solid var(--border); padding: 12px 0 0; }
.usage-details summary { cursor: pointer; font-weight: 600; color: var(--text-1); }
.mobile-label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
@media (max-width: 650px) {
  :global(.quota-expansion-dialog .el-dialog__header), :global(.quota-expansion-dialog .el-dialog__body), :global(.quota-expansion-dialog .el-dialog__footer) { padding-inline: 14px; }
  .expansion-head { display: none; }
  .expansion-row:not(.expansion-head) { grid-template-columns: repeat(2, minmax(0, 1fr)); padding: 12px; gap: 8px 12px; }
  .resource-label { grid-column: 1 / -1; }
  .mobile-label { position: static; display: block; width: auto; height: auto; clip-path: none; color: var(--text-2); font-size: 12px; margin-bottom: 3px; }
}

@media (max-width: 480px) {
  .quota-grid { grid-template-columns: 1fr; }
}
</style>

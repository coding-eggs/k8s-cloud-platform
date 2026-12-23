<script setup lang="ts">
import PageHeader from '@/components/PageHeader.vue'
/**
 * 流水线列表（**租户级** —— 跨集群/命名空间展示，不挂顶栏级联）。
 *
 * <p>流水线定义本身是命名空间级资源（集群 + 命名空间是它的归属），所以列表把这两项作为列标出；
 * 租户仍来自上下文（token / 代管轨），新建时在编辑器里选位置。
 *
 * <p>运行条件和构建缓存按集群及命名空间共享一次探测，执行弹窗再次核对。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Clock, Loading, VideoPlay } from '@element-plus/icons-vue'
import { pipelineApi } from '@/api'
import type { Pipeline, PipelineActivity, PipelineCanvas, PipelineCacheStatus } from '@/types'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { useApplicationContext } from '@/composables/useApplicationContext'
import { pipelineGate } from '@/composables/pipelineGate'
import PipelineRunDialog from '@/components/pipeline/PipelineRunDialog.vue'
import { activityByPipeline, lastBuildSummary, type ActivityBadge } from '@/components/pipeline/pipelineActivity'
import RetryWorkspaceStatus from '@/components/pipeline/RetryWorkspaceStatus.vue'
import { createRetryWorkspaces, type RetryWorkspaces } from '@/components/pipeline/retryWorkspaces'

const route = useRoute()
const router = useRouter()
const perm = usePermission()
// 租户取自上下文（token / 代管轨）；集群与命名空间不跟顶栏 —— 列表跨集群列出本租户全部流水线
const { tenantId, ensure } = useApplicationContext()

type PipelineRow = Pipeline & { activity?: ActivityBadge; lastBuild?: ReturnType<typeof lastBuildSummary> }
const rows = ref<PipelineRow[]>([])
const loading = ref(false)
const keyword = ref('')
const ready = ref(false)
const onlyActive = ref(false)
const activitySupported = ref(false)
const activityStale = ref(false)

/** 触发对话框：取消勾选 = 本次屏蔽该节点及其下游 */
const runDialogOpen = ref(false)
const runTarget = ref<Pipeline | null>(null)
const runCanvas = computed<PipelineCanvas>(() => {
  try {
    return JSON.parse(runTarget.value?.canvasJson ?? '{"nodes":[],"edges":[]}')
  } catch {
    return { nodes: [], edges: [] }
  }
})

const canManage = computed(() => perm.has(apiCodes.pipelineManage))
const canRun = computed(() => perm.has(apiCodes.pipelineRun))

const matching = computed(() => {
  const k = keyword.value.trim().toLowerCase()
  return k ? rows.value.filter(r => r.name.toLowerCase().includes(k)) : rows.value
})
const active = computed(() => matching.value.filter(row => row.activity))
const filtered = computed(() => onlyActive.value ? active.value : matching.value)
const emptyText = computed(() => {
  if (!rows.value.length) return '还没有流水线'
  if (!matching.value.length) return '没有匹配的流水线'
  return '当前没有执行中的流水线'
})

// 手动刷新、切租户或离开页面后，上一轮请求的结果不再适用。
let generation = 0
let polling = false
let timer: number | undefined

function updateActivity(list: Partial<PipelineActivity>[]) {
  const byId = activityByPipeline(list)
  const builds = new Map(list.map(item => [item.id, lastBuildSummary(item.lastBuildRefs)]))
  for (const row of rows.value) {
    row.activity = byId.get(row.id ?? '')
    // 轮询只返回仍有任务的行，构建结束后保留上次分支。
    if (builds.has(row.id)) row.lastBuild = builds.get(row.id)
  }
  activityStale.value = false
}

async function load() {
  const current = ++generation
  loading.value = true
  try {
    // 不带集群/命名空间 = 本租户全部集群
    const list = (await pipelineApi.list(undefined, undefined, tenantId.value)) ?? []
    if (current !== generation) return
    rows.value = list
    updateActivity(list)
    // 旧版服务端会忽略 activityOnly 并返回全部画布，升级期间禁用轮询。
    activitySupported.value = list.some(row => row.runningCount != null)
    if (!activitySupported.value) onlyActive.value = false
  } catch {
    if (current !== generation) return
    rows.value = []
    activitySupported.value = false
    activityStale.value = false
  } finally {
    if (current === generation) loading.value = false
  }
  // 两列命名空间级状态**不阻塞表格**：行先画出来，这两格各自填（见 loadNamespaceState）
  loadNamespaceState()
}

/** 只刷新任务，不重新探测各集群的缓存和工作区。即使当前空闲也能发现别人发起的运行。 */
async function refreshActivity() {
  if (document.hidden || loading.value || polling || !activitySupported.value) return
  const current = generation
  polling = true
  try {
    const list = await pipelineApi.activity(tenantId.value)
    if (current === generation) updateActivity(list)
  } catch {
    if (current === generation) activityStale.value = true
  } finally {
    polling = false
  }
}

onMounted(async () => {
  timer = window.setInterval(refreshActivity, 5_000)
  document.addEventListener('visibilitychange', refreshActivity)
  await ensure()
  ready.value = true
})
onBeforeUnmount(() => {
  generation++
  window.clearInterval(timer)
  document.removeEventListener('visibilitychange', refreshActivity)
})
watch([ready, tenantId], () => {
  if (!ready.value) return
  rows.value = []
  runDialogOpen.value = false
  onlyActive.value = false
  void load()
})

/** 新建 = 只带租户进编辑器（位置在编辑器里选）；编辑 = 带上该行的位置 */
function toEditor(row?: Pipeline) {
  router.push({
    path: '/pipelines/editor',
    query: {
      id: row?.id,
      clusterId: row?.clusterId ?? '',
      namespace: row?.namespace ?? '',
      tenantId: tenantId.value ?? '',
    },
  })
}

function toRuns(row: Pipeline) {
  router.push({ path: '/pipelines/runs', query: { id: row.id } })
}

function runIssue(row: Pipeline): string {
  if (!row.clusterId || !row.namespace) return '缺少集群或命名空间'
  const state = nsOf(row)
  return loading.value || !state || state.loading ? '正在检查流水线运行条件…' : state.issue
}

function openRun(row: Pipeline) {
  if (runIssue(row)) return
  runTarget.value = row
  runDialogOpen.value = true
}

// ---- 命名空间级资源（构建缓存 / 待重试工作区，两列）----

/**
 * 两列都是**命名空间级**的（与具体哪条流水线无关），所以按「集群 + 命名空间」去重后
 * 各探一次；同一命名空间下的多行共享同一份结果。
 *
 * <p>⚠️ **不阻塞列表渲染**：`/pipeline/capability` 要连集群探 Tekton 与 StorageClass，
 * 一个离线集群能挂几十秒 —— 先把表格画出来，这些列再各自填（探不到就是「—」）。
 */
interface NsState {
  issue: string
  warning: string
  cache: PipelineCacheStatus | null
  workspaces: RetryWorkspaces
  loading: boolean
}

const nsStates = ref<Record<string, NsState>>({})

/** 一个命名空间一份状态；行与命名空间是多对一 */
function nsKey(clusterId?: string | null, namespace?: string | null): string {
  return `${clusterId ?? ''}|${namespace ?? ''}`
}

function nsOf(row: Pipeline): NsState | undefined {
  if (!row.clusterId || !row.namespace) return undefined
  return nsStates.value[nsKey(row.clusterId, row.namespace)]
}

function loadNamespaceState() {
  const tenant = tenantId.value
  const next: Record<string, NsState> = {}
  for (const { clusterId, namespace } of rows.value) {
    if (!clusterId || !namespace) continue
    const key = nsKey(clusterId, namespace)
    if (next[key]) continue
    const state = reactive<NsState>({
      cache: null, loading: true, issue: '无法确认流水线运行条件，请刷新重试', warning: '',
      workspaces: createRetryWorkspaces(pipelineApi, clusterId, namespace, tenant),
    })
    next[key] = state
    void state.workspaces.refresh()
    // 捕获本次的状态对象，切换租户或手动刷新后，旧请求不会写入新列表。
    void pipelineApi.capability(clusterId, tenant, namespace)
      .then(cap => {
        state.cache = cap?.cache ?? null
        Object.assign(state, pipelineGate(cap))
      })
      .catch(() => { state.cache = null })
      .finally(() => { state.loading = false })
  }
  nsStates.value = next
}

// ---- 两列的文案 ----

/** 构建缓存那格：`已启用 10Gi` / `未启用`；null = 没探到 */
function cacheText(row: Pipeline): string | null {
  const c = nsOf(row)?.cache
  if (!c) return null
  return c.ready ? `已启用 ${c.capacity}` : '未启用'
}

function cacheReady(row: Pipeline): boolean {
  return nsOf(row)?.cache?.ready === true
}

/** 卷名 / 前提 / 不可用原因都进 tooltip —— 表格里放不下，但排查时正需要 */
function cacheTip(row: Pipeline): string {
  const c = nsOf(row)?.cache
  if (!c) return '没探到（集群可能离线）'
  return [
    c.claimName ? `卷 ${c.claimName}` : null,
    `容量 ${c.capacity}`,
    c.prerequisite,
    c.reason,
    '要清空请到编辑器页',
  ].filter(Boolean).join('\n')
}

function nsLoading(row: Pipeline): boolean {
  return nsOf(row)?.loading === true
}

async function remove(row: Pipeline) {
  await ElMessageBox.confirm(
    `删除流水线「${row.name}」？运行记录与日志**不会**跟着删（那是历史）。`,
    '确认',
    { type: 'warning' },
  )
  await pipelineApi.remove(row.id!)
  ElMessage.success('已删除')
  await load()
}

/** `?id=` 让运行历史页能跳回来（面包屑用） */
const focusId = computed(() => (route.query.id as string) || '')

// 命令面板（Ctrl+K）页内功能：路由 meta.actions 的落点，条件与页面上对应按钮的禁用条件一致
usePaletteAction({
  create: { run: () => toEditor(), ready: () => canManage.value },
})
</script>

<template>
  <div class="page">
    <PageHeader title="流水线">
      <el-input v-model="keyword" placeholder="按名字筛选" clearable style="width: 220px" />
      <el-checkbox v-if="activitySupported" v-model="onlyActive" class="active-filter">
        只看执行中（{{ active.length }}）
      </el-checkbox>
      <span v-if="activityStale" class="stale" role="status">任务状态刷新失败，显示上次结果</span>
      <el-button @click="load">刷新</el-button>
      <el-button v-if="canManage" type="primary" @click="toEditor()">新建流水线</el-button>
    </PageHeader>

    <el-table
      v-loading="loading"
      :data="filtered"
      row-key="id"
      size="default"
      :empty-text="emptyText"
    >
      <el-table-column label="名称" min-width="270">
        <template #default="{ row }">
          <div class="name-cell">
            <a class="name" :class="{ focus: row.id === focusId }" :title="row.name" @click="toEditor(row)">{{ row.name }}</a>
            <RouterLink v-if="row.activity" :to="row.activity.to" class="activity"
                        :class="{ waiting: row.activity.waiting }" :title="row.activity.hint"
                        :aria-label="row.name + ' ' + row.activity.label + '，' + row.activity.hint">
              <el-icon v-if="row.activity.waiting"><Clock /></el-icon>
              <el-icon v-else class="is-loading"><Loading /></el-icon>
              {{ row.activity.label }}
            </RouterLink>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="上次构建分支" width="190">
        <template #default="{ row }">
          <el-tooltip v-if="row.lastBuild" placement="top">
            <template #content>
              <div v-for="entry in row.lastBuild.entries" :key="entry.nodeId" class="build-ref-detail">
                {{ entry.nodeId }} · {{ entry.label }}
              </div>
            </template>
            <span class="build-ref">
              <code>{{ row.lastBuild.first }}</code>
              <span v-if="row.lastBuild.more" class="dim-cell">+{{ row.lastBuild.more }}</span>
            </span>
          </el-tooltip>
          <span v-else class="dim-cell">—</span>
        </template>
      </el-table-column>
      <!-- 列表按租户跨集群：位置作为列标出（集群名拿不到时退回 id） -->
      <el-table-column label="集群" width="160">
        <template #default="{ row }">{{ row.clusterName || row.clusterId || '—' }}</template>
      </el-table-column>
      <el-table-column prop="namespace" label="命名空间" width="150" />
      <!-- 命名空间级的两块资源：跟着「集群 + 命名空间」走，同一命名空间的多行看到同一份。
           探测在表格画出来之后才跑（见 loadNamespaceState），所以这里会有「探测中…」 -->
      <el-table-column label="构建缓存" width="130">
        <template #default="{ row }">
          <el-tooltip v-if="cacheText(row)" :content="cacheTip(row)" placement="top" raw-content>
            <el-tag :type="cacheReady(row) ? 'success' : 'info'" size="small">
              {{ cacheText(row) }}
            </el-tag>
          </el-tooltip>
          <span v-else class="dim-cell">{{ nsLoading(row) ? '探测中…' : '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="待重试工作区" width="200">
        <template #default="{ row }">
          <RetryWorkspaceStatus v-if="nsOf(row)" :source="nsOf(row)!.workspaces" />
          <span v-else class="dim-cell">—</span>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="描述" min-width="200" show-overflow-tooltip />
      <el-table-column prop="createdBy" label="创建人" width="140" />
      <el-table-column label="更新时间" width="180">
        <template #default="{ row }">{{ row.updatedAt ?? row.createdAt ?? '—' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="230" fixed="right">
        <template #default="{ row }">
          <div class="row-ops">
            <el-button link type="primary" @click="toEditor(row)">编辑</el-button>
            <el-button link type="primary" @click="toRuns(row)">运行历史</el-button>
            <el-tooltip v-if="canRun" :content="runIssue(row) || nsOf(row)?.warning || '运行'" placement="top">
              <span class="run-action">
                <el-button link :type="nsOf(row)?.warning ? 'warning' : 'primary'" aria-label="运行"
                           :disabled="!!runIssue(row)" @click="openRun(row)">
                  <el-icon :size="18"><VideoPlay /></el-icon>
                </el-button>
              </span>
            </el-tooltip>
            <el-button v-if="canManage" link type="danger" @click="remove(row)">删除</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>

    <PipelineRunDialog
      v-if="runDialogOpen && runTarget?.id"
      v-model="runDialogOpen"
      :pipeline-id="runTarget.id"
      :cluster-id="runTarget.clusterId"
      :namespace="runTarget.namespace"
      :tenant-id="tenantId"
      :nodes="runCanvas.nodes"
      :edges="runCanvas.edges"
      :pipeline-name="runTarget.name"
      @started="toRuns(runTarget)"
    />
  </div>
</template>

<style scoped>
.row-ops {
  display: flex;
  align-items: center;
  gap: 16px;
  white-space: nowrap;
}
.row-ops .el-button + .el-button { margin-left: 0; }
.run-action { display: inline-flex; }
.active-filter { margin-right: 0; }
.stale { font-size: 12px; color: var(--warning); }
.name-cell {
  display: flex;
  align-items: center;
  gap: 10px;
}
.name {
  color: var(--el-color-primary);
  cursor: pointer;
  overflow-wrap: anywhere;
}
.name.focus {
  font-weight: 600;
}
.build-ref { display: flex; align-items: center; gap: 6px; }
.build-ref code { font-size: 13px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.build-ref-detail { max-width: min(460px, 75vw); overflow-wrap: anywhere; }
.activity {
  display: inline-flex;
  align-items: center;
  margin-left: auto;
  flex: none;
  gap: 4px;
  color: var(--accent);
  background: var(--accent-soft);
  padding: 0 8px;
  border-radius: 12px;
  font-size: 12px;
  font-weight: 500;
  line-height: 22px;
  text-decoration: none;
}
.activity.waiting {
  color: color-mix(in srgb, var(--warning) 70%, var(--text-1));
  background: color-mix(in srgb, var(--warning) 10%, transparent);
}
.activity:hover, .activity:focus-visible { box-shadow: inset 0 0 0 1px currentColor; }
@media (prefers-reduced-motion: reduce) {
  .activity .is-loading { animation: none; }
}

/* ---- 命名空间级的两列 ---- */
.dim-cell {
  font-size: 12px;
  color: var(--text-3);
}
</style>

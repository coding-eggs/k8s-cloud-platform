<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { MoreFilled, Refresh, Search } from '@element-plus/icons-vue'
import { useRoute, useRouter } from 'vue-router'
import { clusterApi, nodeApi } from '@/api'
import type { K8sCluster, K8sNode, K8sPod, NodeEvent, NodeTaint } from '@/types'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import StatusBadgeTip from '@/components/StatusBadgeTip.vue'
import KvTags from '@/components/KvTags.vue'
import GpuValidationPanel from '@/components/cluster/GpuValidationPanel.vue'
import NodeResourceSlicesPanel from '@/components/node/NodeResourceSlicesPanel.vue'
import NodeMetricsPanel from '@/components/node/NodeMetricsPanel.vue'
import PodTerminal from '@/components/PodTerminal.vue'
import { usePermission } from '@/stores/permission'
import PodLogDialog from '@/components/PodLogDialog.vue'
import { gpuState } from '@/utils/gpu'
import { hostForPort } from '@/utils/ipUtil'
import { fmtAge, fmtDate, podPhaseType } from '@/utils/format'
import { parseCpuCores, parseMemBytes, humanizeBytes } from '@/utils/metrics'
import YamlBlock from '@/components/YamlBlock.vue'
import CountCard from '@/components/overview/CountCard.vue'
import CapacityBullet from '@/components/overview/CapacityBullet.vue'
import type { Segment } from '@/components/overview/labels'
import type { NodePodStat } from '@/types/overview'

const route = useRoute()
const router = useRouter()

// ---- 上下文：集群级，无租户/命名空间。clusterId 来自 query + 顶栏下拉可切换 ----
const clusters = ref<K8sCluster[]>([])
const clusterId = ref((route.query.clusterId as string) || '')
const name = computed(() => (route.query.name as string) || '')

async function loadClusters(): Promise<void> {
  clusters.value = await clusterApi.list()
  if (!clusterId.value) {
    const first = clusters.value.find((c) => c.enabled === 1) ?? clusters.value[0]
    if (first) clusterId.value = first.clusterId
  }
}

// ---- 节点本体 ----
const node = ref<K8sNode | null>(null)
const loading = ref(false)
const loadError = ref(false)
const metricsRef = ref<InstanceType<typeof NodeMetricsPanel> | null>(null)

let observation = 0
async function refresh(): Promise<void> {
  if (!clusterId.value || !name.value) return
  const request = ++observation
  const target = name.value
  const cluster = clusterId.value
  loading.value = true
  loadError.value = false
  podStat.value = null
  // Pod 统计（requests / limits 合计 + 状态分桶）独立降级：失败只是水位显示「—」
  nodeApi.podStat(target, clusterId.value)
    .then((s) => { if (request === observation) podStat.value = s })
    .catch(() => { /* 不影响其它段 */ })
  try {
    const result = await nodeApi.get(target, cluster)
    if (request !== observation) return
    node.value = result
    // 切换节点后重置懒加载 tab 的缓存
    podsLoaded.value = eventsLoaded.value = yamlLoaded.value = false
    initLabelTaintForm()
  } catch {
    if (request === observation) loadError.value = true
  } finally {
    if (request === observation) loading.value = false
  }
}

function goBack(): void {
  void router.push({ path: '/nodes', query: { clusterId: clusterId.value || undefined } })
}

// ---- 自动刷新（顶栏）----
const REFRESH_OPTIONS: { label: string; value: number }[] = [
  { label: '不刷新', value: 0 },
  { label: '30s', value: 30_000 },
  { label: '1m', value: 60_000 },
]
const autoRefresh = ref<number>(0)
let timer: number | null = null
function stopAutoRefresh(): void {
  if (timer != null) { window.clearInterval(timer); timer = null }
}
function scheduleAutoRefresh(): void {
  stopAutoRefresh()
  if (autoRefresh.value > 0) {
    timer = window.setInterval(() => { if (!loading.value) void refreshAll() }, autoRefresh.value)
  }
}
watch(autoRefresh, scheduleAutoRefresh)
onBeforeUnmount(stopAutoRefresh)

async function refreshAll(): Promise<void> {
  await refresh()
  metricsRef.value?.refresh()
}

// ---- Tab 状态 + 懒加载（Pod / 事件 / YAML）----
const activeTab = ref('overview')
const pods = ref<K8sPod[]>([])
const podsLoaded = ref(false)
const events = ref<NodeEvent[]>([])
const eventsLoaded = ref(false)
const yamlText = ref('')
const yamlLoaded = ref(false)

async function loadPods(): Promise<void> {
  if (!clusterId.value || !name.value) return
  pods.value = await nodeApi.pods(name.value, clusterId.value)
  podsLoaded.value = true
}
async function loadEvents(): Promise<void> {
  if (!clusterId.value || !name.value) return
  events.value = await nodeApi.events(name.value, clusterId.value)
  eventsLoaded.value = true
}
async function loadYaml(): Promise<void> {
  if (!clusterId.value || !name.value) return
  yamlText.value = await nodeApi.getYaml(name.value, clusterId.value)
  yamlLoaded.value = true
}

watch(activeTab, (tab) => {
  if (tab === 'pods' && !podsLoaded.value) void loadPods()
  else if (tab === 'events' && !eventsLoaded.value) void loadEvents()
  else if (tab === 'yaml' && !yamlLoaded.value) void loadYaml()
})

// ---- Pod tab：名称搜索（前端过滤）+ 行操作（日志 / Exec / Yaml；集群域，无删除）----
const podKeyword = ref('')
const filteredPods = computed(() => {
  const kw = podKeyword.value.trim().toLowerCase()
  if (!kw) return pods.value
  return pods.value.filter((p) => (p.name ?? '').toLowerCase().includes(kw))
})

/** 就绪（容器）：非 init 容器的 ready/total */
function readyCount(pod: K8sPod): string {
  const cs = (pod.containerDetails ?? []).filter((c) => !c.init)
  return `${cs.filter((c) => c.ready).length}/${cs.length}`
}

// 日志（PodLogDialog：集群域 scope=cluster，无需 tenantId）
const logVisible = ref(false)
const logPod = ref<K8sPod | null>(null)
function openLogs(row: K8sPod): void {
  logPod.value = row
  logVisible.value = true
}

// Exec（xterm 完整终端，WS 经 platform-api 中继；scope=cluster）
const execVisible = ref(false)
const execPod = ref<K8sPod | null>(null)
const execContainer = ref('')
const perm = usePermission()
function openExec(row: K8sPod): void {
  execPod.value = row
  execContainer.value = (row.containers ?? [])[0] ?? ''
  execVisible.value = true
}

// Yaml（只读）
const yamlVisible = ref(false)
const yamlPod = ref<K8sPod | null>(null)
const podYamlText = ref('')
async function openYaml(row: K8sPod): Promise<void> {
  if (!clusterId.value || !name.value || !row.namespace) return
  yamlPod.value = row
  podYamlText.value = ''
  yamlVisible.value = true
  try {
    podYamlText.value = await nodeApi.podYaml(name.value, clusterId.value, row.namespace, row.name)
  } catch {
    /* 拦截器已提示 */
  }
}

function onPodCommand(cmd: string, row: K8sPod): void {
  switch (cmd) {
    case 'logs': openLogs(row); break
    case 'exec': openExec(row); break
    case 'yaml': void openYaml(row); break
  }
}

function goPod(podName: string, namespace?: string): void {
  const ns = namespace ? `&namespace=${encodeURIComponent(namespace)}` : ''
  router.push(`/resources/pods/detail?name=${encodeURIComponent(podName)}${ns}`)
}

// ---- 概览派生（监控配额）----
const instance = computed(() => (node.value?.internalIp ? hostForPort(node.value.internalIp) + ':9100' : ''))
const cpuLimit = computed(() => parseCpuCores(node.value?.cpuAllocatable))
const memoryLimit = computed(() => parseMemBytes(node.value?.memoryAllocatable))

// ---- 概览：本节点上 Pod 的 requests / limits 水位与状态分桶（GET /nodes/{name}/podstat）----
const podStat = ref<NodePodStat | null>(null)
const statCpu = (millicores: number | undefined): number | null => (podStat.value && millicores != null ? millicores / 1000 : null)
const statMem = (bytes: number | undefined): number | null => (podStat.value && bytes != null ? bytes : null)
const podStatSegments = computed<Segment[]>(() => {
  const s = podStat.value
  return s
    ? [
        { label: 'Running', value: s.podRunning, tone: 'success' },
        { label: 'Pending', value: s.podPending, tone: 'warning' },
        { label: '已完成', value: s.podSucceeded, tone: 'info' },
        { label: '异常', value: s.podAbnormal, tone: 'danger' },
      ]
    : []
})

function capacityText(n: K8sNode, kind: 'cpu' | 'mem'): string {
  const alloc = kind === 'cpu' ? n.cpuAllocatable : n.memoryAllocatable
  if (alloc == null) return '—'
  return kind === 'cpu' ? `${parseCpuCores(alloc) ?? alloc} 核` : humanizeBytes(parseMemBytes(alloc) ?? 0)
}

// ---- 标签 & Taint 编辑（整体替换）----
interface LabelRow { key: string; value: string }
interface TaintRow { key: string; value: string; effect: string }
const TAINT_EFFECTS = ['NoSchedule', 'PreferNoSchedule', 'NoExecute']
const labelRows = ref<LabelRow[]>([])
const taintRows = ref<TaintRow[]>([])
const savingLabels = ref(false)

function initLabelTaintForm(): void {
  const n = node.value
  labelRows.value = Object.entries(n?.labels ?? {}).map(([key, value]) => ({ key, value }))
  taintRows.value = (n?.taints ?? []).map((t: NodeTaint) => ({ key: t.key ?? '', value: t.value ?? '', effect: t.effect ?? 'NoSchedule' }))
}
function addLabelRow(): void { labelRows.value.push({ key: '', value: '' }) }
function removeLabelRow(i: number): void { labelRows.value.splice(i, 1) }
function addTaintRow(): void { taintRows.value.push({ key: '', value: '', effect: 'NoSchedule' }) }
function removeTaintRow(i: number): void { taintRows.value.splice(i, 1) }

async function saveLabelsTaints(): Promise<void> {
  const cluster = clusterId.value
  const target = name.value
  if (!cluster || !target || savingLabels.value || loading.value || loadError.value) return
  const labels: Record<string, string> = {}
  for (const r of labelRows.value) {
    if (r.key.trim()) labels[r.key.trim()] = r.value
  }
  const taints: NodeTaint[] = taintRows.value
    .filter((r) => r.key.trim())
    .map((r) => ({ key: r.key.trim(), value: r.value, effect: r.effect }))
  savingLabels.value = true
  try {
    await nodeApi.updateLabelsTaints(target, cluster, { labels, taints })
    // 旧节点的提交完成时，不能重置新节点的表单或触发额外查询。
    if (cluster !== clusterId.value || target !== name.value) return
    ElMessage.success('已保存')
    // 编辑响应只包含节点基础字段，重新读取完整详情和 Pod 统计以保留 GPU、设备切片与遥测。
    await refresh()
  } catch {
    /* 拦截器提示 */
  } finally {
    savingLabels.value = false
  }
}

// ---- 上下文联动 ----
onMounted(async () => {
  await loadClusters()
  if (clusterId.value) await refresh()
})
watch(clusterId, () => { if (name.value) void refresh() })
watch(name, () => { if (clusterId.value) void refresh() })
</script>

<template>
  <div v-loading="loading" class="node-page">
    <PageHeader :title="`节点详情`">
      <el-select v-model="clusterId" placeholder="选择集群" size="small" style="width: 200px">
        <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" />
      </el-select>
      <span class="refresh-bar">
        <el-tooltip content="立即刷新" placement="bottom" :show-after="100">
          <el-button :icon="Refresh" circle size="small" :disabled="!clusterId" @click="refreshAll" />
        </el-tooltip>
        <el-select v-model="autoRefresh" size="small" style="width: 96px">
          <el-option v-for="o in REFRESH_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
      </span>
      <el-button @click="goBack">返回</el-button>
    </PageHeader>

    <EmptyState v-if="loadError" title="加载失败" description="该节点可能已被删除，或所选集群下不存在。">
      <el-button type="primary" @click="goBack">返回列表</el-button>
    </EmptyState>

    <div v-else-if="node" class="node-detail panel">
      <el-tabs v-model="activeTab">
        <!-- 概览：基本信息（左）+ 监控（右） -->
        <el-tab-pane label="概览" name="overview">
          <div class="overview-grid">
            <aside class="ov-side">
              <section class="info-card">
                <h3 class="info-title">基本信息</h3>
                <div class="info-name">{{ node.name }}</div>
                <div class="info-rows">
                  <div class="info-row"><span class="k">状态</span><StatusBadgeTip :label="node.status === 'True' ? 'Ready' : 'NotReady'" :type="node.status === 'True' ? 'success' : 'danger'" /></div>
                  <div class="info-row"><span class="k">可调度</span><el-tag size="small" :type="node.unschedulable ? 'warning' : 'success'">{{ node.unschedulable ? '不可调度（Cordon）' : '可调度' }}</el-tag></div>
                  <div class="info-row"><span class="k">角色</span><span class="v">{{ (node.roles && node.roles.length) ? node.roles.join(', ') : 'worker' }}</span></div>
                  <div class="info-row"><span class="k">Kubelet 版本</span><code class="mono v">{{ node.kubeletVersion ?? '—' }}</code></div>
                  <div class="info-row"><span class="k">OS / 架构</span><span class="v">{{ [node.os, node.arch].filter(Boolean).join(' / ') || '—' }}</span></div>
                  <div class="info-row"><span class="k">内核版本</span><code class="mono v">{{ node.kernelVersion ?? '—' }}</code></div>
                  <div class="info-row"><span class="k">容器运行时</span><code class="mono v">{{ node.containerRuntimeVersion ?? '—' }}</code></div>
                  <div class="info-row"><span class="k">OS 镜像</span><span class="v">{{ node.osImage ?? '—' }}</span></div>
                  <div class="info-row"><span class="k">Pod CIDR</span><code class="mono v">{{ node.podCidr ?? '—' }}</code></div>
                  <div class="info-row"><span class="k">内网 IP</span><code class="mono v">{{ node.internalIp ?? '—' }}</code></div>
                  <div class="info-row"><span class="k">CPU</span><span class="v">{{ capacityText(node, 'cpu') }}</span></div>
                  <div class="info-row"><span class="k">内存</span><span class="v">{{ capacityText(node, 'mem') }}</span></div>
                  <div class="info-row"><span class="k">Pod 上限</span><span class="v">{{ node.podsLimit ?? '—' }}</span></div>
                  <div class="info-row"><span class="k">加入时间</span><span class="v">{{ fmtDate(node.creationTime) }}</span></div>
                  <div class="info-row col-row"><span class="k">标签</span><KvTags title="标签" :data="node.labels ?? {}" /></div>
                </div>
              </section>

              <!-- 容量子弹图（量程 = allocatable）：requests 实心、limits 浅色，limits 超出可分配即超卖 + Pod 状态 -->
              <section class="info-card node-water">
                <h3 class="info-title">资源与容量</h3>
                <CapacityBullet
                  label="CPU" unit="core" :scale="cpuLimit" scale-name="可分配"
                  :filled="statCpu(podStat?.cpuRequestMillicores)" filled-name="requests"
                  :limit="statCpu(podStat?.cpuLimitMillicores)" missing-text="—"
                />
                <CapacityBullet
                  label="内存" unit="byte" :scale="memoryLimit" scale-name="可分配"
                  :filled="statMem(podStat?.memRequestBytes)" filled-name="requests"
                  :limit="statMem(podStat?.memLimitBytes)" missing-text="—"
                />
              </section>
              <CountCard
                title="Pod" kind="pod" no-link
                :total="podStat ? podStat.podCount : null"
                :sub="`/ ${node.podsLimit ?? '—'} 上限`"
                :segments="podStatSegments"
              />
            </aside>

            <main class="ov-main">
              <section v-if="node.gpu" class="info-card">
                <h3 class="info-title">GPU 概览</h3>
                <el-button link type="primary" @click="activeTab = 'gpu-devices'">查看 GPU 设备</el-button>
                <el-button link type="primary" @click="activeTab = 'gpu-validation'">查看 CUDA 验收结果</el-button>
                <p>{{ gpuState(node.gpu.discovery) }} · {{ fmtDate(node.gpu.observedAt) }}</p>
                <template v-if="node.gpu.discovery !== 'PENDING'">
                  <p>{{ node.gpu.product ?? '型号未知' }} · {{ gpuState(node.gpu.mode) }}</p>
                  <div v-for="(r, key) in node.gpu.resources" :key="key">
                    <p>{{ r.product }} · 单卡 {{ r.nominalGb ?? '—' }} GB · 驱动上报 {{ r.memoryMiB ?? '—' }} MiB</p>
                    <code>{{ key }}</code> · 总计 {{ r.capacity ?? '—' }} / 可分配 {{ r.allocatable ?? '—' }} / 已申请 {{ r.requested ?? '—' }}
                    <span v-if="node.gpu.mode === 'WHOLE'"> / 预估剩余 {{ r.remaining ?? '—' }} 张</span>
                  </div>
                  <p v-for="(owner, label) in { 驱动: node.gpu.driver, Toolkit: node.gpu.toolkit }" :key="label">
                    {{ label }} 维护方 · 配置为 {{ gpuState(owner.expected) }} / 检测到 {{ gpuState(owner.observed) }}
                    <span v-if="owner.version"> · {{ owner.version }}</span>
                    <span v-if="owner.evidence">（{{ owner.evidence }}）</span>
                  </p>
                  <p>显存监控 · {{ gpuState(node.gpu.telemetry) }}</p>
                  <div v-for="device in node.gpu.devices" :key="device.uuid">
                    <code>{{ device.uuid }}</code> · {{ device.workloads.join("、") || "未关联到具体工作负载" }} · 总量 {{ device.totalMiB ?? '—' }} / 已用 {{ device.usedMiB ?? '—' }} / 可用 {{ device.freeMiB ?? '—' }} MiB · {{ fmtDate(device.sampledAt) }}
                  </div>
                </template>
                <p v-for="reason in node.gpu.reasons" :key="reason" class="muted">{{ reason }}</p>
              </section>
              <NodeMetricsPanel ref="metricsRef" :name="node.name" :cluster-id="clusterId" :instance="instance" :cpu-limit="cpuLimit" :memory-limit="memoryLimit" />
            </main>
          </div>
        </el-tab-pane>



        <el-tab-pane label="GPU 设备" name="gpu-devices" lazy>
          <NodeResourceSlicesPanel :slices="node.resourceSlices" />
        </el-tab-pane>

        <el-tab-pane label="CUDA 验收" name="gpu-validation">
          <GpuValidationPanel v-if="activeTab === 'gpu-validation'" :cluster-id="clusterId" :node-name="name" />
        </el-tab-pane>

        <!-- Pod -->
        <el-tab-pane label="Pod" name="pods">
          <div v-if="podsLoaded" class="pod-panel">
            <div class="search-bar">
              <el-input v-model="podKeyword" placeholder="按名称搜索…" clearable :prefix-icon="Search" class="search-input" />
            </div>
            <el-table :data="filteredPods" stripe >
              <el-table-column label="名称" width="350" show-overflow-tooltip>
                <template #default="{ row }"><code class="res-name name-link" @click="goPod(row.name, row.namespace)">{{ row.name }}</code></template>
              </el-table-column>
              <el-table-column label="命名空间" min-width="120">
                <template #default="{ row }"><span class="muted">{{ row.namespace ?? '—' }}</span></template>
              </el-table-column>
              <el-table-column label="镜像" min-width="500">
                <template #default="{ row }">
                  <code v-for="(c, i) in row.containerDetails ?? []" :key="i" class="res-name img-cell">
                    <span class="muted">{{ c.name }}:</span> {{ c.image }}</code>
                </template>
              </el-table-column>
              <el-table-column label="容器" min-width="60">
                <template #default="{ row }">{{ readyCount(row) }}</template>
              </el-table-column>
              <el-table-column label="IP" min-width="130">
                <template #default="{ row }"><span class="muted">{{ row.podIp ?? '—' }}</span></template>
              </el-table-column>
              <el-table-column prop="restarts" label="重启" min-width="80" />
              <el-table-column label="状态" width="110">
                <template #default="{ row }"><StatusBadgeTip :label="row.phase ?? 'Unknown'" :type="podPhaseType(row.phase)" :reason="row.statusReason" /></template>
              </el-table-column>
              <el-table-column label="创建时间（存活时长）" min-width="170">
                <template #default="{ row }">
                  <div class="age-cell"><div>{{ fmtDate(row.creationTime) }}</div><div class="muted">{{ fmtAge(row.creationTime) }}</div></div>
                </template>
              </el-table-column>
              <el-table-column width="64" fixed="right">
                <template #default="{ row }">
                  <el-dropdown trigger="click" @visible-change="perm.refreshOnOpen" @command="(cmd: string) => onPodCommand(cmd, row)">
                    <el-button link type="primary" :icon="MoreFilled" />
                    <template #dropdown>
                      <el-dropdown-menu>
                        <el-dropdown-item command="logs">日志</el-dropdown-item>
                        <el-dropdown-item v-if="perm.canExecClusterPod" command="exec" :disabled="row.phase !== 'Running'">进入终端</el-dropdown-item>
                        <el-dropdown-item command="yaml">Yaml</el-dropdown-item>
                      </el-dropdown-menu>
                    </template>
                  </el-dropdown>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </el-tab-pane>

        <!-- 标签 & Taint -->
        <el-tab-pane label="标签 & Taint" name="labels">
          <div class="lt-block">
            <div class="list-head">
              <h3 class="info-title">标签（Labels）</h3>
              <el-button size="small" @click="addLabelRow">添加</el-button>
            </div>
            <div v-if="!labelRows.length" class="muted empty-line">无标签</div>
            <div v-for="(r, i) in labelRows" :key="'l' + i" class="lt-row">
              <el-input v-model="r.key" placeholder="key" style="width: 260px" />
              <el-input v-model="r.value" placeholder="value" style="flex: 1" />
              <el-button link type="danger" @click="removeLabelRow(i)">删除</el-button>
            </div>

            <div class="list-head mt-4">
              <h3 class="info-title">污点（Taints）</h3>
              <el-button size="small" @click="addTaintRow">添加</el-button>
            </div>
            <div v-if="!taintRows.length" class="muted empty-line">无污点</div>
            <div v-for="(r, i) in taintRows" :key="'t' + i" class="lt-row">
              <el-input v-model="r.key" placeholder="key" style="width: 200px" />
              <el-input v-model="r.value" placeholder="value" style="flex: 1" />
              <el-select v-model="r.effect" style="width: 170px">
                <el-option v-for="e in TAINT_EFFECTS" :key="e" :label="e" :value="e" />
              </el-select>
              <el-button link type="danger" @click="removeTaintRow(i)">删除</el-button>
            </div>

            <div class="lt-actions">
              <el-button type="primary" :loading="savingLabels" @click="saveLabelsTaints">保存（整体替换）</el-button>
            </div>
          </div>
        </el-tab-pane>

        <!-- Conditions -->
        <el-tab-pane label="Conditions" name="conditions">
          <el-table :data="node.conditions ?? []" stripe size="small">
            <el-table-column prop="type" label="类型" width="200" />
            <el-table-column label="状态" width="120">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'True' ? 'success' : row.status === 'False' ? 'info' : 'danger'">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="reason" label="原因" width="180" />
            <el-table-column prop="message" label="说明" min-width="240" show-overflow-tooltip />
            <el-table-column label="最近心跳" width="160">
              <template #default="{ row }">{{ fmtDate(row.lastHeartbeatTime) }}</template>
            </el-table-column>
            <el-table-column label="最近变更" width="160">
              <template #default="{ row }">{{ fmtDate(row.lastTransitionTime) }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- 事件 -->
        <el-tab-pane label="事件" name="events">
          <el-table v-if="eventsLoaded" :data="events" stripe size="small">
            <el-table-column label="涉及对象" min-width="210">
              <template #default="{ row }">
                <el-tag size="small" :type="row.kind === 'Node' ? 'primary' : 'info'" effect="light">{{ row.kind ?? '—' }}</el-tag>
                <code class="mono" style="margin-left:6px">{{ row.objectName ?? '—' }}</code>
                <span v-if="row.namespace" class="muted" style="margin-left:4px;font-size:12px">（{{ row.namespace }}）</span>
              </template>
            </el-table-column>
            <el-table-column prop="reason" label="原因" width="180" />
            <el-table-column label="类型" width="100">
              <template #default="{ row }"><el-tag size="small" :type="row.type === 'Warning' ? 'danger' : 'info'">{{ row.type ?? 'Normal' }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="message" label="说明" min-width="300" show-overflow-tooltip />
            <el-table-column prop="count" label="次数" width="70" />
            <el-table-column label="首次" width="160">
              <template #default="{ row }">{{ fmtDate(row.firstTimestamp) }}</template>
            </el-table-column>
            <el-table-column label="最近" width="160">
              <template #default="{ row }">{{ fmtDate(row.lastTimestamp) }}</template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- YAML -->
        <el-tab-pane label="YAML" name="yaml">
          <YamlBlock v-if="yamlLoaded && yamlText" :yaml="yamlText" />
          <div v-else class="muted">加载中…</div>
        </el-tab-pane>
      </el-tabs>

      <!-- Pod 日志（集群域 scope=cluster，无需 tenantId） -->
      <PodLogDialog
        v-model="logVisible"
        :pod="logPod"
        scope="cluster"
        :node-name="name"
        :cluster-id="clusterId"
        :namespace="logPod?.namespace ?? ''"
      />

      <!-- Pod Exec 终端（集群域） -->
      <el-dialog v-model="execVisible" :title="`Exec · ${execPod?.name ?? ''}`" width="960px" destroy-on-close>
        <div class="log-toolbar">
          <el-select v-model="execContainer" size="small" style="width: 200px">
            <el-option v-for="c in execPod?.containers ?? []" :key="c" :label="c" :value="c" />
          </el-select>
          <span class="muted">切换容器会断开当前会话并重连；关闭弹窗即断开</span>
        </div>
        <PodTerminal
          v-if="execVisible && execPod"
          :key="execContainer"
          scope="cluster"
          :cluster-id="clusterId"
          :namespace="execPod.namespace ?? ''"
          :name="execPod.name"
          :container="execContainer || undefined"
        />
      </el-dialog>

      <!-- Pod Yaml（只读） -->
      <el-dialog v-model="yamlVisible" :title="`Yaml · ${yamlPod?.name ?? ''}`" width="760px">
        <YamlBlock v-if="podYamlText" :yaml="podYamlText" />
        <div v-else class="muted">加载中…</div>
      </el-dialog>
    </div>

    <div v-else class="loading-tip">加载中…</div>
  </div>
</template>

<style scoped>
.node-page { height: 100%; display: flex; flex-direction: column; overflow: hidden; }
.node-detail {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding: 8px 16px 16px;
}
.panel { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; }

/* 概览 tab：基本信息（左，窄）+ 监控（右）；小分辨率上下堆叠 */
.overview-grid {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.ov-side, .ov-main { min-width: 0; }
.ov-side { display: flex; flex-direction: column; gap: 12px; }
.node-water { display: flex; flex-direction: column; gap: 16px; }
.node-water .info-title { margin-bottom: 0; }
@media (max-width: 960px) {
  .overview-grid { grid-template-columns: 1fr; }
}
.name-link { cursor: pointer; color: var(--accent); }
.name-link:hover { text-decoration: underline; }
.info-card { padding: 16px; }
.info-name { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 16px; font-weight: 600; color: var(--text-1); word-break: break-all; margin-bottom: 14px; }
.info-rows { display: flex; flex-direction: column; gap: 12px; max-width: 720px; }
.info-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 13px; }
.info-row.col-row { flex-direction: column; align-items: flex-start; gap: 6px; }
.info-row .k { color: var(--text-3); flex-shrink: 0; }
.info-row .v { color: var(--text-1); text-align: right; word-break: break-all; }
.col-row .v { text-align: left; width: 100%; }
.mono { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 12.5px; }

.refresh-bar { display: inline-flex; align-items: center; gap: 8px; margin-right: 12px; }
.list-head { display: flex; align-items: baseline; justify-content: space-between; margin-bottom: 10px; }
.list-head .info-title { margin: 0; }
.count { font-size: 12px; }
.muted { color: var(--text-3); }

/* Pod tab（对齐资源管理 Pod 菜单） */
.pod-panel { padding: 4px 0; }
.search-bar { margin-bottom: 10px; }
.search-input { width: 260px; }
.res-name { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 13px;  }
.img-cell { display: inline-block; }
.age-cell { line-height: 1.5; }
.log-toolbar { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; }

/* 标签 & Taint 编辑 */
.lt-block { padding: 4px 0; }
.lt-row { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.lt-actions { margin-top: 16px; }
.empty-line { font-size: 13px; margin-bottom: 8px; }
.mt-4 { margin-top: 24px; }

.loading-tip { padding: 48px; text-align: center; font-size: 13px; color: var(--text-3); }
</style>

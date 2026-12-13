<script setup lang="ts">
import { computed } from 'vue'
import type { GpuOperatorPreflight, K8sComponentStatus } from '@/types'
import { gpuState } from '@/utils/gpu'
import { componentFieldStart, gpuHelmBlock, gpuToolkitTargets, gpuWslBlock, ownershipLabels } from '@/utils/gpuOperator'

const props = withDefaults(defineProps<{
  row: K8sComponentStatus
  targetVersion?: string
  driverEnabled?: boolean
  toolkitEnabled?: boolean
}>(), { driverEnabled: undefined, toolkitEnabled: undefined })

const probe = computed(() => props.row.gpuPreflight)
const nodes = computed(() => probe.value?.nodes ?? [])
const skipDrivers = computed(() => nodes.value.filter(node => node.skipDriver))
const skipToolkits = computed(() => nodes.value.filter(node => node.skipToolkit))
function initialSwitch(key: string) {
  const field = props.row.editableFields?.find(f => f.key === key)
  return field != null && componentFieldStart(props.row, field) === true
}
const toolkitOn = computed(() => props.toolkitEnabled ?? initialSwitch('toolkit.enabled'))
const wslBlock = computed(() => gpuWslBlock(nodes.value, props.driverEnabled ?? initialSwitch('driver.enabled'), toolkitOn.value))

const hostToolkitHint = computed(() => {
  // 表单以当前开关为准，独立预检只展示上次保存的值或默认策略。
  const enabled = props.toolkitEnabled ?? props.row.editableFields?.find(f => f.key === 'toolkit.enabled')?.currentValue
  if (enabled === true) return '上次启用了 Toolkit 自动配置。编辑或升级时，请在提交前关闭此项。'
  if (enabled === false) return '已关闭 Toolkit 自动配置，由节点维护方管理。'
  return 'Toolkit 自动配置默认关闭，由节点维护方管理。'
})

const version = computed(() => props.targetVersion || props.row.availableVersions?.[0])
const docs = computed(() => {
  const series = /^v?(\d+\.\d+)\./.exec(version.value ?? '')?.[1] ?? 'latest'
  return `https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/${series}`
})
const policies: Record<GpuOperatorPreflight['namespacePolicy'], string> = {
  PRIVILEGED: 'privileged', BASELINE: 'baseline', RESTRICTED: 'restricted',
  UNLABELED: '未标注，需核对集群默认策略', ABSENT: '命名空间尚未创建', UNKNOWN: '未知',
}
const accessLabels = { ALLOWED: '已允许', DENIED: '权限不足', UNKNOWN: '未知' }
const maintenance = ['driver', 'toolkit'] as const
const runtimeGroups = computed(() => {
  const counts = new Map<string, number>()
  for (const node of gpuToolkitTargets(nodes.value)) {
    const id = node.runtime?.split('://')[0]
    const name = id === 'docker' ? 'Docker' : id === 'cri-o' || id === 'crio' ? 'CRI-O' : id || '未知'
    counts.set(name, (counts.get(name) ?? 0) + 1)
  }
  return counts
})
</script>

<template>
  <section class="gpu-preflight">
    <div v-if="gpuHelmBlock(row)" class="gpu-block" role="status">{{ gpuHelmBlock(row) }}</div>
    <template v-if="probe">
      <dl>
        <dt>Operator 来源</dt><dd>{{ ownershipLabels[probe.operatorOwnership] }}</dd>
        <dt>平台固定 release</dt><dd>{{ ownershipLabels[probe.releaseOwnership] }}</dd>
        <dt>发现与上报</dt>
        <dd>发现 {{ probe.discoveredGpuNodes ?? '未知' }} 个 GPU 节点，{{ probe.reportedGpuNodes ?? '未知' }} 个已上报 GPU 资源</dd>
        <dt>Toolkit 目标运行时</dt>
        <dd>{{ Array.from(runtimeGroups, ([name, count]) => name + ' × ' + count).join(' · ') || '暂无目标节点' }}</dd>
        <template v-if="skipDrivers.length">
          <dt>按标签跳过驱动</dt><dd>{{ skipDrivers.map(node => node.name).join('、') }}</dd>
        </template>
        <template v-if="skipToolkits.length">
          <dt>按标签跳过 Toolkit</dt><dd>{{ skipToolkits.map(node => node.name).join('、') }}</dd>
        </template>
        <dt>硬件发现 NFD</dt>
        <dd>{{ ownershipLabels[probe.nfdOwnership] }}<span v-if="probe.nfdWorkloads?.length"> · {{ probe.nfdWorkloads.join('、') }}</span></dd>
        <dt>独立设备插件</dt>
        <dd>{{ ownershipLabels[probe.pluginState] }}<span v-if="probe.standalonePlugins?.length"> · {{ probe.standalonePlugins.join('、') }}</span></dd>
        <dt>命名空间特权策略</dt><dd>{{ policies[probe.namespacePolicy] ?? probe.namespacePolicy ?? '未知' }}</dd>
        <dt>安装权限抽查</dt><dd>{{ accessLabels[probe.prerequisitesAccess] ?? '未知' }}
          <span v-if="probe.missingPermissions?.length"> · 缺少 {{ probe.missingPermissions.join('、') }}</span>
        </dd>
      </dl>
      <div v-if="wslBlock" class="gpu-block" role="alert">{{ wslBlock }}</div>
      <div v-if="skipToolkits.length || nodes.some(node => node.toolkit?.observed === 'EXTERNAL')">
        复用宿主机 Toolkit 时，请在节点上核对设备插件 CDI 配置中的 <code>nvidia-cdi-hook</code> 路径是否可执行。
        节点 API 无法读取主机文件，接入后请运行整卡验收。
      </div>
      <div v-if="row.gpuToolkitMode === 'HOST'" class="gpu-block" role="status">
        <div v-if="runtimeGroups.has('Docker')">Docker 未列入此版本的运行时验证矩阵。接入 GPU 前请先核对节点运行时，或复用外部 GPU 能力。</div>
        <div v-else-if="runtimeGroups.size > 1">不同运行时共用一套 Helm 配置，无法统一配置 Toolkit。</div>
        <div v-else-if="runtimeGroups.has('CRI-O') && skipToolkits.some(node => node.runtime?.startsWith('containerd://'))">
          Operator 选择运行时时仍会考虑已跳过的 containerd 节点，无法自动为其余 CRI-O 节点配置 Toolkit。
        </div>
        <div v-else>{{ runtimeGroups.size ? '节点系统或运行时尚未确认兼容。' : '当前没有待配置的 GPU 节点。' }}</div>
        {{ hostToolkitHint }}
        <span v-if="runtimeGroups.size > 1">统一各节点池的运行时后，可重新探测。</span>
      </div>
      <div v-else-if="row.gpuToolkitMode === 'AUTO'">
        暂无需要配置 Toolkit 的 GPU 节点。
        <span v-if="toolkitOn">新增兼容的 GPU 节点后，Operator 将自动配置 Toolkit，无需预填 containerd 路径。</span>
        <span v-else>Toolkit 自动配置已关闭。要让 Operator 接管新增的兼容 GPU 节点，请开启此项。</span>
      </div>
      <div v-else-if="row.gpuToolkitMode === 'CRIO'">CRI-O 使用 Operator 默认配置。请核对发行版、CDI 和 Toolkit 维护方式。</div>
      <div v-else-if="row.gpuToolkitMode === 'CONTAINERD' && toolkitOn">containerd 路径为预设值或上次安装值，请核对节点上的实际路径。</div>
      <div v-if="probe.unknownScopes?.length" class="gpu-block">
        探测范围不完整
        <ul><li v-for="scope in probe.unknownScopes" :key="scope">{{ scope }}</li></ul>
      </div>
      <ul v-if="probe.controllers?.length" class="gpu-controllers">
        <li v-for="ctl in probe.controllers" :key="`${ctl.namespace}/${ctl.name}`">
          <strong>{{ ctl.namespace }}/{{ ctl.name }}</strong>
          · {{ ownershipLabels[ctl.ownership] }} · {{ ctl.ready == null ? '就绪状态未知' : ctl.ready ? '就绪' : '未就绪' }}
          <span v-if="ctl.readyReplicas != null && ctl.desiredReplicas != null">（{{ ctl.readyReplicas }}/{{ ctl.desiredReplicas }} 副本）</span>
          · {{ ctl.image || ctl.version || '版本未知' }}
        </li>
      </ul>
      <details v-if="probe.nodes?.length">
        <summary>查看节点运行时与维护来源（{{ probe.nodes.length }}）</summary>
        <div class="gpu-nodes">
          <table>
            <thead><tr><th>节点 / 型号</th><th>操作系统 / 运行时</th><th>发现状态 / 资源键</th><th>驱动维护方</th><th>Toolkit 维护方</th></tr></thead>
            <tbody>
              <tr v-for="node in probe.nodes" :key="node.name">
                <td>{{ node.name }}<small>{{ node.product }}</small></td>
                <td>{{ node.osImage || node.os || '未知' }}<small v-if="node.kernelVersion">内核 {{ node.kernelVersion }}</small><small>{{ node.runtime || '运行时未知' }}</small></td>
                <td>{{ node.discovery === 'ABSENT' ? '未发现 GPU' : gpuState(node.discovery || 'UNKNOWN') }}<small>{{ node.resourceKeys?.join('、') }}</small></td>
                <td v-for="kind in maintenance" :key="kind">
                  <small v-if="kind === 'driver' && node.skipDriver">节点标签已停用驱动部署</small>
                  <small v-if="kind === 'toolkit' && node.skipToolkit">节点标签已停用 Toolkit 部署</small>
                  {{ gpuState(node[kind]?.observed || 'UNKNOWN') }} {{ node[kind]?.version }}
                  <small>期望维护方 · {{ gpuState(node[kind]?.expected || 'UNKNOWN') }}</small>
                  <small v-if="node[kind]?.evidence">{{ node[kind].evidence }}</small>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>
    </template>
    <div class="gpu-version">
      <strong>内置 Chart {{ version || '版本未知' }}</strong>
      <p v-if="/^v?26\.7\.3$/.test(version ?? '')">
        默认驱动 595.91.07，Container Toolkit 1.20.2，Device Plugin 0.20.2。
      </p>
      <p>安装前请核对 GPU 型号、操作系统、内核、Kubernetes 与容器运行时版本。GeForce 型号即使未列入官方矩阵也可纳管，计算能力需在对应节点池实测。</p>
      <a :href="`${docs}/platform-support.html`" target="_blank" rel="noopener noreferrer">NVIDIA 支持矩阵</a>
      <a :href="`${docs}/getting-started.html`" target="_blank" rel="noopener noreferrer">安装与预装驱动说明</a>
      <a :href="`${docs}/release-notes.html`" target="_blank" rel="noopener noreferrer">版本说明</a>
    </div>
  </section>
</template>

<style scoped>
.gpu-preflight { display: grid; gap: 12px; font-size: 13px; color: var(--text-2); }
.gpu-preflight dl { display: grid; grid-template-columns: max-content 1fr; gap: 7px 16px; margin: 0; }
.gpu-preflight dt, .gpu-preflight small { color: var(--text-3); }
.gpu-preflight dd { margin: 0; overflow-wrap: anywhere; }
.gpu-preflight small { display: block; }
.gpu-block { border-left: 3px solid var(--warning); padding: 4px 10px; overflow-wrap: anywhere; }
.gpu-block ul, .gpu-controllers { margin: 4px 0; padding-left: 18px; overflow-wrap: anywhere; }
.gpu-preflight summary { color: var(--el-color-primary); cursor: pointer; }
.gpu-nodes { overflow: auto; max-height: 320px; }
.gpu-nodes table { width: 100%; border-collapse: collapse; }
.gpu-nodes td, .gpu-nodes th { padding: 6px; border-bottom: 1px solid var(--border); text-align: left; vertical-align: top; }
.gpu-version p { margin: 4px 0; }
.gpu-version a { color: var(--el-color-primary); margin-right: 12px; }
</style>

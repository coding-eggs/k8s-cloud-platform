<script setup lang="ts">
import { computed } from 'vue'
import type { GpuOperatorPreflight, K8sComponentStatus } from '@/types'
import { gpuState } from '@/utils/gpu'
import {
  componentFieldStart, gpuAvailability, gpuControllerState, gpuNodeSummary, gpuCdiLabel, gpuFeatureLabel, gpuHelmBlock, gpuKubeletSummary, gpuPrivilegeLabels,
  gpuRuntimeSummary, gpuRuntimeTargets, gpuWslBlock, isGpuTarget, ownershipLabels,
} from '@/utils/gpuOperator'

const props = withDefaults(defineProps<{
  row: K8sComponentStatus
  targetVersion?: string
  driverEnabled?: boolean
}>(), { driverEnabled: undefined })

const probe = computed(() => props.row.gpuPreflight)
const operatorWarning = computed(() => props.row.featureWarnings?.['gpu-operator-management'] || props.row.featureWarning)
const nodes = computed(() => probe.value?.nodes ?? [])
const targets = computed(() => gpuRuntimeTargets(nodes.value))
const skipDrivers = computed(() => targets.value.filter(node => node.skipDriver))
function initialSwitch(key: string) {
  const field = props.row.editableFields?.find(f => f.key === key)
  return field != null && componentFieldStart(props.row, field) === true
}
const wslBlock = computed(() => gpuWslBlock(nodes.value, props.driverEnabled ?? initialSwitch('driver.enabled')))


const version = computed(() => props.targetVersion || props.row.availableVersions?.[0])
const docs = computed(() => {
  const series = /^v?(\d+\.\d+)\./.exec(version.value ?? '')?.[1] ?? 'latest'
  return `https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/${series}`
})
const policies: Record<GpuOperatorPreflight['namespacePolicy'], string> = {
  PRIVILEGED: 'privileged', BASELINE: 'baseline', RESTRICTED: 'restricted',
  UNLABELED: '使用集群默认策略', ABSENT: '命名空间尚未创建', UNKNOWN: '未知',
}
const accessLabels = { ALLOWED: '已允许', DENIED: '权限不足', UNKNOWN: '未知' }
const maintenance = ['driver', 'toolkit'] as const
const runtimeGroups = computed(() => gpuRuntimeSummary(nodes.value))
</script>

<template>
  <section class="gpu-preflight">
    <div class="gpu-version">
      <strong>按整张 GPU 分配（DRA）· GPUCluster 实验模式</strong>
      <p>需要 Kubernetes 1.36 或更高版本。可新安装，或升级已使用此模式的组件。提交时会重新检查，预检不会启动 Pod。</p>
      <p v-if="targets.some(n => n.wslGpuHint || /wsl/i.test(n.kernelVersion ?? ''))">在单卡 WSL2 上测试时，请选择平台 Harbor。平台会为 WSL2 使用兼容插件，沿用 Windows 驱动和 WSL 内的 Toolkit 配置。其他 Linux 节点使用 NVIDIA 官方插件。</p>
    </div>
    <div v-if="gpuHelmBlock(row)" class="gpu-block" role="status">{{ gpuHelmBlock(row) }}</div>
    <el-alert v-else-if="operatorWarning" type="warning" :title="operatorWarning" :closable="false" show-icon />
    <template v-if="probe">
      <dl>
        <dt>DRA API</dt><dd>{{ probe.kubernetesVersion }} · {{ probe.draAvailable ? '可用' : '未通过' }}</dd>
        <dt>DRAExtendedResource</dt>
        <dd>API Server · {{ gpuFeatureLabel(probe.apiServerDraExtendedResource) }}<br>GPU 节点 kubelet · {{ gpuKubeletSummary(probe) }}</dd>
        <dt>特权 Pod 准入</dt><dd>{{ gpuPrivilegeLabels[probe.privilegedPodCheck ?? 'UNKNOWN'] }}</dd>
        <dt>Operator 来源</dt><dd>{{ ownershipLabels[probe.operatorOwnership] }}</dd>
        <dt>平台预设的 Helm 实例</dt><dd>{{ ownershipLabels[probe.releaseOwnership] }}</dd>
        <dt>设备概况</dt>
        <dd>
          {{ gpuNodeSummary(probe) }}
          <div v-for="node in targets.filter(n => n.availability && n.availability !== 'AVAILABLE')" :key="node.name">
            {{ node.name }} · {{ gpuAvailability(node) }}
          </div>
          <small>在线可用指节点已就绪、未暂停调度且有可分配的整卡，不代表还有空闲显卡。</small>
        </dd>
        <dt>Linux 驱动部署</dt>
        <dd>{{ (driverEnabled ?? initialSwitch('driver.enabled')) ? 'Operator 管理（NVIDIADriver）' : '使用节点预装驱动' }}</dd>
        <dt>GPU 运行时与 CDI</dt>
        <dd>
          <div v-for="summary in runtimeGroups" :key="summary">{{ summary }}</div>
          <span v-if="!runtimeGroups.length">暂无目标节点</span>
        </dd>
        <template v-if="skipDrivers.length">
          <dt>跳过驱动安装的节点</dt><dd>{{ skipDrivers.map(node => node.name).join('、') }}</dd>
        </template>
        <dt>硬件发现 NFD</dt>
        <dd>{{ ownershipLabels[probe.nfdOwnership] }}<span v-if="probe.nfdWorkloads?.length"> · {{ probe.nfdWorkloads.join('、') }}</span></dd>
        <dt>独立 DRA 驱动</dt>
        <dd>{{ ownershipLabels[probe.pluginState] }}<span v-if="probe.standalonePlugins?.length"> · {{ probe.standalonePlugins.join('、') }}</span></dd>
        <dt>命名空间特权策略</dt><dd>{{ policies[probe.namespacePolicy] ?? probe.namespacePolicy ?? '未知' }}</dd>
        <dt>部分安装权限检查</dt><dd>{{ accessLabels[probe.prerequisitesAccess] ?? '未知' }}
          <span v-if="probe.missingPermissions?.length"> · 缺少 {{ probe.missingPermissions.join('、') }}</span>
        </dd>
      </dl>
      <div v-if="wslBlock" class="gpu-block" role="alert">{{ wslBlock }}</div>
      <div class="gpu-version">
        <p>此模式不安装完整的 NVIDIA Container Toolkit。DRA 驱动默认自带将 GPU 接入容器所需的 CDI hook。安装后可通过 CUDA 验收检查容器能否使用 GPU。</p>
        <p v-if="probe.apiServerDraExtendedResource == null || targets.some(n => probe?.kubeletDraExtendedResource?.[n.name] == null)">
          每次最多检查 8 个 GPU 节点。若无法读取指标，平台会标记为未验证，仍允许继续安装。
        </p>
      </div>
      <div v-if="probe.unknownScopes?.length" class="gpu-block">
        以下项目未能完成检查
        <ul><li v-for="scope in probe.unknownScopes" :key="scope">{{ scope }}</li></ul>
      </div>
      <ul v-if="probe.controllers?.length" class="gpu-controllers">
        <li v-for="ctl in probe.controllers" :key="`${ctl.namespace}/${ctl.name}`">
          <strong>{{ ctl.namespace }}/{{ ctl.name }}</strong>
          · {{ ownershipLabels[ctl.ownership] }} · {{ gpuControllerState(ctl) }}
          <span v-if="ctl.readyReplicas != null && ctl.desiredReplicas != null">（{{ ctl.readyReplicas }}/{{ ctl.desiredReplicas }} 副本）</span>
          · {{ ctl.image || ctl.version || '版本未知' }}
        </li>
      </ul>
      <details v-if="probe.nodes?.length">
        <summary>查看各节点的运行时和驱动配置（{{ probe.nodes.length }}）</summary>
        <div class="gpu-nodes">
          <table>
            <thead><tr><th>节点 / 型号</th><th>操作系统 / 运行时</th><th>GPU 状态 / 资源名</th><th>kubelet<br>DRAExtendedResource</th><th>驱动维护方</th><th>宿主机 Toolkit（可选）</th></tr></thead>
            <tbody>
              <tr v-for="node in probe.nodes" :key="node.name">
                <td>{{ node.name }}<small v-if="isGpuTarget(node)">{{ gpuAvailability(node) }}</small><small>{{ node.product }}</small></td>
                <td>{{ node.osImage || node.os || '未知' }}<small v-if="node.kernelVersion">内核 {{ node.kernelVersion }}</small><small>{{ node.runtime || '运行时未知' }}</small><small>{{ gpuCdiLabel(node) }}</small></td>
                <td>{{ node.discovery === 'ABSENT' ? '未发现 GPU' : gpuState(node.discovery || 'UNKNOWN') }}<small>{{ node.resourceKeys?.join('、') }}</small></td>
                <td>{{ isGpuTarget(node) ? gpuFeatureLabel(probe.kubeletDraExtendedResource?.[node.name]) : '—' }}</td>
                <td v-for="kind in maintenance" :key="kind">
                  <small v-if="kind === 'driver' && node.skipDriver">已通过节点标签跳过驱动安装</small>
                  {{ gpuState(node[kind]?.observed || 'UNKNOWN') }} {{ node[kind]?.version }}
                  <small>配置的维护方： {{ gpuState(node[kind]?.expected || 'UNKNOWN') }}</small>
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
        默认驱动 595.91.07，NVIDIA DRA Driver 0.5.1。
      </p>
      <p>未列入 NVIDIA 支持列表的 GeForce 显卡也可接入。请查看 CUDA 验收结果，确认当前环境能否运行 CUDA 任务。</p>
      <a :href="`${docs}/platform-support.html`" target="_blank" rel="noopener noreferrer">NVIDIA 支持列表</a>
      <a :href="`${docs}/dra-intro-install.html`" target="_blank" rel="noopener noreferrer">安装与预装驱动说明</a>
      <a :href="`${docs}/release-notes.html`" target="_blank" rel="noopener noreferrer">版本说明</a>
    </div>
  </section>
</template>

<style scoped>
.gpu-preflight { display: grid; gap: 12px; font-size: 13px; color: var(--text-2); }
.gpu-preflight dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 7px 16px; margin: 0; }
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
@media (max-width: 600px) {
  .gpu-preflight dl { grid-template-columns: minmax(0, 1fr); gap: 4px; }
  .gpu-preflight dd { margin-bottom: 6px; }
}
</style>

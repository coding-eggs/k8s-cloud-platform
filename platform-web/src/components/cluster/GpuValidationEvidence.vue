<script setup lang="ts">
import type { GpuValidation } from '@/types'

defineProps<{ row: GpuValidation }>()
const fields: Record<string, string> = {
  clusterId: '集群 ID', pool: '节点池', node: '节点', resourceKey: 'Kubernetes 资源名',
  specId: '规格 ID', product: 'GPU 型号', nominalGb: '单卡显存（GB）', architecture: 'CPU 架构',
  gpuArchitecture: 'GPU 架构', computeMajor: '计算能力主版本', computeMinor: '计算能力次版本',
  os: '操作系统', osImage: '系统版本', kernel: '内核版本', kubelet: 'kubelet 版本',
  runtime: '容器运行时', runtimeBaseline: '运行时配置标签', runtimeClassName: 'RuntimeClass 名称',
  operatorVersion: 'GPU Operator 版本', cudaRepository: 'CUDA 镜像仓库', kubernetesVersion: 'Kubernetes 版本',
  driverVersion: '显卡驱动版本', toolkitVersion: 'Toolkit 版本', pluginVersion: 'DRA 驱动版本', pluginImageId: 'DRA 驱动镜像 ID',
}
</script>

<template>
  <p v-if="row.scope === 'POOL' && row.nodes.length > 1">平台从同一节点池中抽测一台，以下配置相同的节点共用验收结果。</p>
  <p v-else>本次只测试下方节点的 GPU。验收范围不限制 Pod 调度，其他符合条件的节点也可运行该工作负载。</p>
  <dl class="validation-evidence">
    <dt>{{ row.scope === 'POOL' ? '同池同配置节点' : '验收节点' }}</dt><dd>{{ row.nodes?.join('、') || '—' }}</dd>
    <dt>规格 ID</dt><dd>{{ row.specId || '—' }}</dd>
    <dt>驱动 / Toolkit</dt><dd>{{ row.driverVersion || '未知' }} / {{ row.toolkitVersion || '未知' }}</dd>
    <dt>DRA 驱动 / Operator</dt><dd>{{ row.pluginVersion || '未知' }} / {{ row.operatorVersion || '未知' }}</dd>
    <dt>实测 GPU 型号</dt><dd>{{ row.actualProduct || '—' }}</dd>
    <dt>设备 UUID</dt><dd><code>{{ row.deviceUuid || '—' }}</code></dd>
    <dt>验收镜像</dt><dd><code>{{ row.image || '—' }}</code></dd>
    <dt>Job 名称 / UID</dt><dd><code>{{ row.jobName || '—' }} / {{ row.jobUid || '—' }}</code></dd>
    <dt>计算结果</dt><dd>{{ row.computation || '—' }}</dd>
  </dl>
  <details v-if="row.baseline && Object.keys(row.baseline).length" class="baseline">
    <summary>查看验收时的节点配置</summary>
    <dl class="validation-evidence">
      <template v-for="(value, key) in row.baseline" :key="key"><dt>{{ fields[key] ?? key }}</dt><dd>{{ value || '未知' }}</dd></template>
    </dl>
  </details>
</template>

<style scoped>
.validation-evidence { display: grid; grid-template-columns: minmax(90px, max-content) minmax(0, 1fr); gap: 5px 18px; font-size: 13px; }
.validation-evidence dd { margin: 0; overflow-wrap: anywhere; }
.baseline { margin: 8px 0; }
.baseline summary { color: var(--el-color-primary); cursor: pointer; }
</style>

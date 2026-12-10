<script setup lang="ts">
import type { GpuValidation } from '@/types'

defineProps<{ row: GpuValidation }>()
</script>

<template>
  <dl class="validation-evidence">
    <dt>适用节点</dt><dd>{{ row.nodes?.join('、') || '—' }}</dd>
    <dt>规格 ID</dt><dd>{{ row.specId || '—' }}</dd>
    <dt>驱动 / Toolkit</dt><dd>{{ row.driverVersion || '未知' }} / {{ row.toolkitVersion || '未知' }}</dd>
    <dt>Device Plugin / Operator</dt><dd>{{ row.pluginVersion || '未知' }} / {{ row.operatorVersion || '未知' }}</dd>
    <dt>实际 GPU</dt><dd>{{ row.actualProduct || '—' }}</dd>
    <dt>设备 UUID</dt><dd><code>{{ row.deviceUuid || '—' }}</code></dd>
    <dt>验收镜像</dt><dd><code>{{ row.image || '—' }}</code></dd>
    <dt>Job 名称 / UID</dt><dd><code>{{ row.jobName || '—' }} / {{ row.jobUid || '—' }}</code></dd>
    <dt>计算结果</dt><dd>{{ row.computation || '—' }}</dd>
  </dl>
  <details v-if="row.baseline && Object.keys(row.baseline).length" class="baseline">
    <summary>配置基线</summary>
    <dl class="validation-evidence">
      <template v-for="(value, key) in row.baseline" :key="key"><dt>{{ key }}</dt><dd>{{ value || '未知' }}</dd></template>
    </dl>
  </details>
</template>

<style scoped>
.validation-evidence { display: grid; grid-template-columns: minmax(90px, max-content) minmax(0, 1fr); gap: 5px 18px; font-size: 13px; }
.validation-evidence dd { margin: 0; overflow-wrap: anywhere; }
.baseline { margin: 8px 0; }
.baseline summary { color: var(--el-color-primary); cursor: pointer; }
</style>

<script setup lang="ts">
import { computed } from 'vue'
import { useClusterComponents } from '@/composables/useClusterComponents'

// 采集状态只用于提示。已有指标、日志、链路和告警仍可查询。
const props = withDefaults(defineProps<{
  clusterId?: string | null
  feature?: 'metrics-charts' | 'otel-logs' | 'otel-collection' | 'servicemonitor'
}>(), { feature: 'metrics-charts' })
const components = useClusterComponents(computed(() => props.clusterId))
const notice = computed(() => {
  const issue = components.unavailableReason(props.feature)
  if (!issue) return components.warning(props.feature)
  if (components.loading.value) return issue
  return issue + (props.feature === 'metrics-charts' ? '。监控曲线仅显示已采集的数据。' : '。仍可查询历史数据。')
})
</script>

<template>
  <el-alert v-if="clusterId && notice" :type="components.loading.value ? 'info' : 'warning'" :closable="false"
            show-icon :title="notice">
    <el-button v-if="!components.loading.value && components.canRead.value" link type="primary"
               @click="components.load()">重新探测</el-button>
  </el-alert>
</template>

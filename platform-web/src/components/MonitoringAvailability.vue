<script setup lang="ts">
import { computed } from 'vue'
import { useClusterComponents } from '@/composables/useClusterComponents'

// 查询的是 Thanos 已入库的历史样本。实时采集不可用时保留历史可读性。
const props = defineProps<{ clusterId: string }>()
const components = useClusterComponents(computed(() => props.clusterId))
const issue = computed(() => components.unavailableReason('metrics-charts'))
</script>

<template>
  <el-alert v-if="clusterId && issue" :type="components.loading.value ? 'info' : 'warning'" :closable="false"
            show-icon :title="components.loading.value ? issue : `${issue}。监控曲线仅显示已采集的数据。`">
    <el-button v-if="!components.loading.value && components.canRead.value" link type="primary"
               @click="components.load()">重新探测</el-button>
  </el-alert>
</template>

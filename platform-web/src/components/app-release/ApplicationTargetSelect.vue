<script setup lang="ts">
import { computed } from 'vue'
import type { ApplicationTarget } from '@/types'
import { targetKey } from './applicationCopy'

const model = defineModel<string>({ required: true })
const props = defineProps<{ targets: ApplicationTarget[] }>()
const groups = computed(() => {
  const byCluster = new Map<string, ApplicationTarget[]>()
  for (const t of props.targets) {
    const group = byCluster.get(t.clusterId)
    if (group) group.push(t)
    else byCluster.set(t.clusterId, [t])
  }
  return Array.from(byCluster, ([id, items]) => ({ id, label: items[0]?.clusterName || id, items }))
})
</script>

<template>
  <el-select v-model="model" placeholder="选择集群 / 命名空间" filterable style="width: 100%">
    <el-option-group v-for="g in groups" :key="g.id" :label="g.label">
      <el-option v-for="t in g.items" :key="targetKey(t)" :value="targetKey(t)"
                 :label="`${t.clusterName || t.clusterId} / ${t.namespace}`" />
    </el-option-group>
  </el-select>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { Connection, Refresh } from '@element-plus/icons-vue'
import { pipelineApi } from '@/api'
import type { PipelineCanvasNode, PipelineRemoteRefs } from '@/types'

const props = defineProps<{
  pipelineId: string
  tenantId?: string
  node: PipelineCanvasNode
  modelValue?: string
}>()
const emit = defineEmits<{
  'update:modelValue': [value: string]
  refresh: []
}>()
const refs = ref<PipelineRemoteRefs>()
const loading = ref(false)
const failed = ref(false)
// Git 引用名不能含 ~，用它区分仓库默认分支和控件的空值。
const head = '~'
const revision = computed(() => props.modelValue ?? props.node.config.revision?.trim() ?? '')

const options = computed(() => {
  const entries = [{ value: head, label: '仓库默认分支' }]
  const configured = props.node.config.revision?.trim()
  if (configured) entries.push({ value: configured, label: configured + '（节点配置）' })
  for (const branch of refs.value?.branches ?? []) {
    if (branch !== configured) entries.push({ value: branch, label: '分支 · ' + branch })
  }
  for (const tag of refs.value?.tags ?? []) {
    if (tag !== configured) entries.push({ value: tag, label: '标签 · ' + tag })
  }
  // 从历史恢复后，用户可能从未打开过下拉，仍要显示当前引用。
  if (revision.value && !entries.some(item => item.value === revision.value)) {
    entries.push({ value: revision.value, label: revision.value })
  }
  return entries
})

async function load(refresh = false) {
  if (loading.value || (refs.value && !refresh)) return
  if (refresh) emit('refresh')
  loading.value = true
  failed.value = false
  try {
    refs.value = await pipelineApi.remoteRefs(props.pipelineId, props.node.id, props.tenantId)
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="revision">
    <el-select-v2 filterable :model-value="revision || head" :options="options" :loading="loading"
                  :aria-label="(node.name || node.id) + ' 分支或标签'" placeholder="搜索分支或标签"
                  @visible-change="(open: boolean) => open && load()"
                  @update:model-value="(value: string) => emit('update:modelValue', value === head ? '' : value)">
      <template #prefix><el-icon><Connection /></el-icon></template>
    </el-select-v2>
    <el-button :icon="Refresh" :loading="loading" :type="failed ? 'warning' : 'default'"
               :title="failed ? '分支加载失败，点击重试' : '刷新分支、标签与提交'"
               aria-label="刷新分支、标签与提交" @click="load(true)" />
  </div>
</template>

<style scoped>
.revision { display: flex; align-items: center; gap: 9px; min-width: 0; }
.revision .el-select-v2 { flex: 1; min-width: 0; }
.revision .el-button { flex: none; width: var(--el-component-size); height: var(--el-component-size); padding: 0; }
</style>

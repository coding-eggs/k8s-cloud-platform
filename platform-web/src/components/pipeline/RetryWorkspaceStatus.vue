<script setup lang="ts">
import { computed, onBeforeUnmount } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { fmtBytes, fmtDate } from '@/utils/format'
import type { RetryWorkspaces } from './retryWorkspaces'

const props = defineProps<{ source: RetryWorkspaces; editor?: boolean }>()
const perm = usePermission()
let mounted = true
onBeforeUnmount(() => { mounted = false })
const state = computed(() => props.source.state)
const data = computed(() => state.value.data)
const details = computed(() => data.value?.items.map(i =>
  `${i.runName ?? i.name} · ${fmtBytes(i.sizeBytes)}`
  + (i.retainUntil ? ` · 保留至 ${fmtDate(i.retainUntil)}` : '')).join('\n'))

async function clear() {
  const source = props.source
  try {
    await ElMessageBox.confirm(
      `清理命名空间「${source.namespace}」内所有流水线的待重试工作区？清理后，相关任务只能从头运行。`,
      '确认清理', { type: 'warning', confirmButtonText: '清理', cancelButtonText: '取消' },
    )
    if (!mounted || source !== props.source) return
    if (await source.clear() && mounted && source === props.source) {
      ElMessage.success('已提交工作区清理请求')
    }
  } catch {
    // 用户取消，或请求失败时拦截器已提示。
  }
}
</script>

<template>
  <span v-if="!editor || data?.count || data?.deletingCount || (!data && !state.loading)"
        class="workspace-status" :class="{ editor }">
    <span v-if="editor">待重试工作区</span>
    <span v-if="state.loading">查询中…</span>
    <template v-else-if="data">
      <span v-if="data.count || !data.deletingCount" :title="details" :class="{ available: data.count }">
        {{ data.count ? `${data.count} 块 / ${fmtBytes(data.totalBytes)}` : '无' }}
      </span>
      <el-button v-if="data.count && perm.has(apiCodes.pipelineRun)" link type="warning"
                 size="small" :loading="state.clearing" @click="clear">清理</el-button>
      <span v-if="data.deletingCount" class="deleting"
            title="已提交删除请求。若 Pod 仍在使用工作区，Kubernetes 会等 Pod 释放后再删除。">
        {{ data.deletingCount }} 块清理中
      </span>
    </template>
    <span v-else>查询失败</span>
    <el-button v-if="!state.loading && (!data || data.deletingCount)" link type="primary"
               size="small" :disabled="state.clearing" @click="source.refresh()">刷新</el-button>
  </span>
</template>

<style scoped>
.workspace-status {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px 6px;
  font-size: 12px;
  color: var(--text-3);
}
.available { color: var(--text-1); }
.deleting { color: var(--text-2); }
</style>

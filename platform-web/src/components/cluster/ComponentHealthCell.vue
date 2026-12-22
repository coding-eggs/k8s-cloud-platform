<script setup lang="ts">
import { computed } from 'vue'
import { componentDimension, type ComponentDimension } from '@/utils/componentHealth'
import type { K8sComponentStatus } from '@/types'

const props = defineProps<{ row: K8sComponentStatus; dimension: ComponentDimension }>()
const status = computed(() => componentDimension(props.row, props.dimension))
const colors = { ready: 'success', warning: 'warning', unknown: 'info', none: 'info' } as const
const problem = computed(() => status.value.issues.find(issue => issue.category === 'WORKLOAD')
  ?? status.value.issues[0])
</script>

<template>
  <div class="health-line">
    <span v-if="status.level === 'none'" class="muted">{{ status.label }}</span>
    <el-tag v-else size="small" :type="colors[status.level]" :effect="status.level === 'unknown' ? 'plain' : 'light'">
      {{ status.label }}
    </el-tag>
    <el-popover v-if="status.items.length" trigger="click" placement="bottom-start" :width="360">
      <template #reference>
        <button type="button" class="details" :aria-label="`${row.name} ${dimension === 'nodeCoverage' ? '节点覆盖' : '核心服务'}详情`">
          {{ status.counts || '详情' }}
        </button>
      </template>
      <div class="workloads">
        <div v-for="item in status.items" :key="[item.kind, item.namespace, item.name].join('/')" class="workload">
          <div class="workload-name">
            <strong>{{ item.name }}</strong>
            <el-tag size="small" :type="colors[item.level]">
              {{ item.level === 'none' ? '无目标节点' : item.counts || (item.level === 'warning' ? '未就绪' : '状态未知') }}
            </el-tag>
          </div>
          <div class="muted">{{ [item.namespace, item.kind].filter(Boolean).join(' · ') }}</div>
          <div v-for="(issue, index) in item.issues" :key="index" class="issue" :class="{ failure: issue.category === 'WORKLOAD' }">
            {{ issue.message }}
          </div>
          <div v-if="!item.issues.length && ['warning', 'unknown'].includes(item.level)" class="issue">
            暂未获取原因，请重新探测或查看工作负载事件。
          </div>
        </div>
      </div>
    </el-popover>
  </div>
  <div v-if="problem" class="issue" :class="{ failure: problem.category === 'WORKLOAD' }">
    {{ problem.message }}
    <span v-if="status.issues.length > 1">（共 {{ status.issues.length }} 条）</span>
  </div>
</template>

<style scoped>
.health-line, .workload-name { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; }
.muted { font-size: 12px; color: var(--text-3); }
.details {
  border: 0; background: transparent; cursor: pointer; padding: 0;
  color: var(--el-color-primary); font: inherit; font-variant-numeric: tabular-nums;
}
.details:hover, .details:focus-visible { text-decoration: underline; }
.workloads { max-height: min(380px, 60vh); overflow-y: auto; line-height: 1.55; overflow-wrap: anywhere; }
.workload + .workload { border-top: 1px solid var(--border); margin-top: 8px; padding-top: 8px; }
.workload-name { justify-content: space-between; }
.workload-name strong { min-width: 0; flex: 1; }
.issue { margin-top: 4px; font-size: 12px; line-height: 1.55; overflow-wrap: anywhere; color: var(--warning); }
.failure { color: var(--el-color-danger); }
</style>

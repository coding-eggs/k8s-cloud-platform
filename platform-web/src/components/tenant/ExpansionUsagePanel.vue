<script setup lang="ts">
import { ref, watch } from 'vue'
import { getExpansionUsage, type UsageTarget } from '@/api/expansionUsage'
import { formatUsage, latestUsage, type ResourceName, type UsageHistory } from '@/utils/expansionUsage'
import type { K8sNamespaceResourceStat } from '@/types'

const props = defineProps<{
  target: UsageTarget
  current?: K8sNamespaceResourceStat
  sampledAt?: number
  items: { key: string; targetValue: number }[]
}>()
const resources = [
  { id: 'cpu', label: 'CPU', request: 'cpuRequest', quotas: [
    { key: 'requestsCpu', hard: 'quotaCpuHard', label: 'requests' },
    { key: 'limitsCpu', hard: 'quotaLimitCpuHard', label: 'limits' },
  ] },
  { id: 'memory', label: '内存', request: 'memRequest', quotas: [
    { key: 'requestsMemory', hard: 'quotaMemHard', label: 'requests' },
    { key: 'limitsMemory', hard: 'quotaLimitMemHard', label: 'limits' },
  ] },
] as const
const history = ref<UsageHistory>()
const error = ref('')
const loadLatest = latestUsage<UsageHistory | undefined>()

function load() {
  history.value = undefined
  error.value = ''
  const target = props.target
  void loadLatest(async () => (await getExpansionUsage(target, 'HISTORY')).history,
    data => { history.value = data; if (!data) error.value = '历史监控数据不可用' },
    reason => { error.value = reason instanceof Error ? reason.message : '历史监控查询失败' })
}
watch([() => props.target.id, () => props.target.review], load, { immediate: true })
const time = (seconds: number) => new Date(seconds * 1000).toLocaleString()
function proposed(key: string, resource: ResourceName) {
  const item = props.items.find(i => i.key === key)
  return item ? formatUsage(resource, item.targetValue) : '未申请变更'
}
</script>

<template>
  <section class="expansion-usage" aria-label="扩容用量对照">
    <template v-if="target.review">
    <h4>扩容用量对照</h4>
    <p v-if="sampledAt">当前 requests 与配额采集于 {{ time(sampledAt / 1000) }}</p>
    <table>
      <thead><tr><th>资源</th><th>当前 requests</th><th>配额项</th><th>当前上限</th><th>拟申请上限</th></tr></thead>
      <tbody v-for="r in resources" :key="r.id"><tr v-for="(q, index) in r.quotas" :key="q.key">
        <th v-if="index === 0" rowspan="2" scope="rowgroup">{{ r.label }}</th>
        <td v-if="index === 0" rowspan="2">{{ formatUsage(r.id, current?.[r.request]) }}</td>
        <th scope="row">{{ q.label }}</th>
        <td>{{ current && current[q.hard] == null ? '未设置' : formatUsage(r.id, current?.[q.hard]) }}</td>
        <td>{{ proposed(q.key, r.id) }}</td>
      </tr></tbody>
    </table>
    </template>
    <div v-else class="requests-now">
      <span v-for="r in resources" :key="r.id">{{ r.label }} 当前请求量 <strong>{{ formatUsage(r.id, current?.[r.request]) }}</strong></span>
    </div>
    <h4 v-if="target.review">最近七天实际用量</h4>
    <p v-if="error" role="status">历史监控不可用 · {{ error }} <el-button link @click="load">重试</el-button></p>
    <p v-else-if="!history" role="status">正在读取历史监控…</p>
    <template v-else>
      <table>
        <thead><tr><th>资源</th><th>平均实际用量</th><th>观测峰值</th><th>采样覆盖</th></tr></thead>
        <tbody><tr v-for="r in resources" :key="r.id">
          <th>{{ r.label }}</th><td>{{ formatUsage(r.id, history[r.id].mean) }}</td>
          <td>{{ formatUsage(r.id, history[r.id].peak) }}</td>
          <td>{{ history[r.id].samples }} / {{ history.expected }}
            <small v-if="history[r.id].first != null && history[r.id].last != null">
              {{ time(history[r.id].first!) }} 至 {{ time(history[r.id].last!) }}
            </small></td>
        </tr></tbody>
      </table>
      <p>{{ time(history.start) }} 至 {{ time(history.end) }}，每 {{ history.step / 60 }} 分钟采样一次。有 Pod 缺少实际用量的采样点从命名空间均值和峰值中排除。</p>
      <details v-for="r in resources" :key="r.id" :open="target.review && !!history[r.id].workloads.length">
        <summary>{{ r.label }} 工作负载差距（前五项）</summary>
        <p>差距为历史 requests 减去实际用量的平均值，按绝对值排序。</p>
        <p v-if="history[r.id].missingRequest || history[r.id].missingUsage">
          未配对 Pod 观测：缺 requests {{ history[r.id].missingRequest }} 次，缺实际用量 {{ history[r.id].missingUsage }} 次。
        </p>
        <table v-if="history[r.id].workloads.length">
          <thead><tr><th>工作负载</th><th>平均差距</th><th>配对采样点</th></tr></thead>
          <tbody><tr v-for="w in history[r.id].workloads" :key="w.workload">
            <td>{{ w.workload }}</td><td>{{ formatUsage(r.id, w.gap, true) }}</td><td>{{ w.samples }}</td>
          </tr></tbody>
        </table>
        <p v-else>没有可配对的 requests 与用量样本。</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.expansion-usage { margin-block: 16px; color: var(--text-1); font-size: 13px; }
.expansion-usage h4 { margin: 16px 0 6px; font-size: 14px; }
.expansion-usage p, .expansion-usage small { color: var(--text-2); margin: 4px 0 8px; }
.expansion-usage small { display: block; }
.expansion-usage table { width: 100%; border-collapse: collapse; }
.expansion-usage th, .expansion-usage td { text-align: left; padding: 5px; overflow-wrap: anywhere; border-bottom: 1px solid var(--el-border-color-light); }
.expansion-usage details { margin-block: 8px; }
.expansion-usage summary { cursor: pointer; font-weight: 600; }
.requests-now { display: flex; flex-wrap: wrap; gap: 8px 24px; margin: 0 0 12px; color: var(--text-2); }
.requests-now strong { margin-left: 4px; color: var(--text-1); }
</style>

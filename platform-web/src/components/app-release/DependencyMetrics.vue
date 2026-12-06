<script setup lang="ts">
import { computed } from 'vue'
import MetricChart from '@/components/workload/MetricChart.vue'
import { formatMetricValue } from '@/utils/metrics'
import { apiDate } from './timelineUtil'
import { countSummary, dependencyDisplay, latest, stateHistory, stateValue, type Dependency, type MonitorView } from './monitoring'

const props = defineProps<{ dep: Dependency; view: MonitorView; expanded: boolean }>()
defineEmits<{ toggle: [] }>()
const hours = computed(() => (props.view.end - props.view.start) / 3600)
const labels: Record<string, string> = {
  search: '查询速率', qps: '查询速率', commands: '命令速率', xact: '事务提交速率',
  messages_in: '消息入站速率', http: 'HTTP 请求速率', req: '请求速率', insert_rows: '写入速率',
}
const metrics = computed(() => {
  const { dep, view, expanded } = props
  const subject = 'dep:' + dep.instanceId
  const data = view.data[subject]
  const health = new Map(data?.health?.map(p => [p.ts, p.value]))
  const failed = view.issues.includes('依赖指标查询失败')
  return dep.metrics.map(m => {
    const points = data?.[m.key] ?? []
    const label = labels[m.key] ?? m.label
    const type = dependencyDisplay(m)
    const value = latest(view, subject, m.key)
    const state = type === 'state' ? stateValue(m, value) : undefined
    const current = state ? state.label + (m.key === 'alarms' && value != null ? ' · ' + value + ' 个' : '')
      : value == null ? '—' : m.unit === '字节' ? formatMetricValue(value, m.unit, false)
        : Number(value.toFixed(2)) + ' ' + m.unit
    const empty = failed ? '依赖指标查询失败，请刷新重试。' : '此时段没有采样数据'
    const history = expanded && state ? stateHistory(m, points, view) : undefined
    const summary = type === 'bar' ? countSummary(m.key, points, view) : ''
    function barTone(ts: number) {
      if (m.key === 'unassigned') return health.get(ts) === -2 ? 'danger' : 'warning'
      if (m.key === 'offline') return 'danger'
      if (m.key === 'urp') return 'warning'
    }
    return { ...m, label, type, current, state, history, barTone,
      empty: points.length ? summary : empty, series: [{ legend: label, points: summary ? [] : points }] }
  })
})
</script>

<template>
  <div class="values">
    <div v-for="m in metrics" :key="m.key">
      <small>{{ m.label }}</small>
      <b :class="m.state?.tone">{{ m.current }}</b>
    </div>
    <el-button link type="primary" :aria-expanded="expanded" @click="$emit('toggle')">{{ expanded ? '收起' : '查看趋势' }}</el-button>
  </div>
  <div v-if="expanded" class="charts">
    <template v-for="m in metrics" :key="m.key">
      <section v-if="m.history" class="history">
        <header><strong>{{ m.label }}变更</strong><span>近 {{ hours }} 小时</span></header>
        <ol v-if="m.history.events.length" tabindex="0" :aria-label="m.label + '变更记录'">
          <li v-for="e in m.history.events" :key="e.ts">
            <time :title="apiDate(e.ts * 1000)">{{ apiDate(e.ts * 1000).slice(hours === 24 ? 5 : 11, 19) }}</time>
            <span :class="e.tone">{{ e.label }}</span><span>{{ e.detail }}</span>
          </li>
        </ol>
        <p v-else>{{ m.empty || m.history.summary }}</p>
      </section>
      <MetricChart v-else :title="m.label + '（' + m.unit + '）'" :unit="m.unit" :series="m.series"
        :chart-type="m.type === 'bar' ? 'bar' : 'line'" :bar-tone="m.barTone"
        :window="view" :markers="view.releases" :empty-text="m.empty" />
    </template>
  </div>
</template>

<style scoped>
.values, header { display:flex; align-items:center; flex-wrap:wrap; gap:12px 24px }
.values, .charts { margin-top:12px; font-variant-numeric:tabular-nums }
.values > div + div { border-left:1px solid var(--border-strong); padding-left:24px }
small, header span, p, time, li > span:last-child { color:var(--text-2); font-size:13px }
small { display:block; margin-bottom:5px }
b { font-size:15px }
.values b[class] { color:color-mix(in srgb, var(--dot, var(--text-1)) 75%, var(--text-1)) }
.success { --dot:var(--success) }
.warning { --dot:var(--warning) }
.danger { --dot:var(--danger) }
.unknown { --dot:var(--text-2) }
:is(.success,.warning,.danger,.unknown)::before {
  content:''; display:inline-block; width:9px; height:9px; background:var(--dot); border-radius:50%; margin-right:6px;
}
.charts { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(300px,100%),1fr)); gap:12px }
.history { min-width:0; border:1px solid var(--border); border-radius:10px; padding:12px 14px; font-size:14px }
header { justify-content:space-between; margin-bottom:6px }
ol { margin:0; padding:0; max-height:220px; overflow:auto }
li { display:grid; grid-template-columns:minmax(60px,1fr) 6em 1.6fr; align-items:center; gap:10px; min-height:60px; padding:8px 0 }
li > span:first-of-type { white-space:nowrap }
li + li { border-top:1px solid var(--border) }
li > span:last-child { text-align:right }
p { display:flex; align-items:center; min-height:64px; margin:0; font-size:14px }
@media (max-width:600px) {
  .values { gap:12px }
  .values > div + div { border:0; padding:0 }
  li { grid-template-columns:1fr auto }
  li > span:last-child { grid-column:1/-1; text-align:left }
}
</style>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import http from '@/api/http'
import { alertApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { usePermission } from '@/stores/permission'
import type { ApplicationView, AppOverview, PlatformAlertEvent } from '@/types'
import MetricChart from '@/components/workload/MetricChart.vue'
import { formatMetricValue } from '@/utils/metrics'
import { alertObject, apiDate } from './timelineUtil'
import { depCollection, health, latest, type MonitorView } from './monitoring'

const props = defineProps<{ application: ApplicationView; overview: AppOverview; tenantId?: string }>()
const emit = defineEmits<{ timeline: [no: number]; dependency: [key: string]; refreshStatus: [] }>()
const perm = usePermission()
const hours = ref(1)
const reload = ref(0)
const view = ref<MonitorView>()
const selected = ref('')
const openedDep = ref('')
const loading = ref(false)
const error = ref(false)
const alerts = ref<PlatformAlertEvent[]>([])
const alertNotice = ref('')
const chartWorkload = computed(() => view.value?.workloads.find(w => w.name === selected.value))
const verdict = computed(() => view.value && health(view.value, props.overview, alerts.value.length, alertNotice.value))
const httpMetrics = [{ key: 'rps', label: '请求速率', unit: '次/秒' }, { key: 'error', label: '5xx 错误率', unit: '%' }, { key: 'p95', label: 'P95 延迟', unit: 'ms' }]
const hasIngressSamples = computed(() => httpMetrics.some(m => view.value?.data['@app']?.[m.key]?.length))
function ingressEmpty(label: string) {
  if (view.value?.issues.includes('应用入口指标查询失败')) return '入口指标查询失败，请刷新重试。'
  return `此时段没有${label}样本`
}
const resources = [{ key: 'cpu', label: 'CPU 使用', unit: '核' }, { key: 'memory', label: '内存工作集', unit: '字节' }, { key: 'ready', label: '就绪副本', unit: '个' }]
const stateNames: Record<string,string> = { READY: '就绪', PENDING: '启动中', FAILED: '异常', MISSING: '线上缺失', UNKNOWN: '未知' }
const chartMetrics = computed(() => chartWorkload.value?.http ? [...resources, ...httpMetrics] : resources)
const canReadAlerts = computed(() => perm.has(apiCodes.alertListTenant) || perm.has(apiCodes.alertRead))
const canReadLogs = computed(() => perm.has(pageCodes.observability.logs))

watch(() => [props.application.id, props.tenantId, props.overview.liveReleaseNo, hours.value, reload.value, canReadAlerts.value], async (_, __, onCleanup) => {
  let active = true
  onCleanup(() => { active = false })
  view.value = undefined
  error.value = false
  loading.value = true
  alerts.value = []
  alertNotice.value = ''
  const app = props.application
  try {
    const data = await http.post<never, MonitorView>('/application/monitor', { appId: app.id, tenantId: props.tenantId, hours: hours.value })
    if (!active) return
    view.value = data
    if (!data.workloads.some(w => w.name === selected.value)) selected.value = ''
    if (!canReadAlerts.value) alertNotice.value = '当前角色没有告警查询权限'
    else if (data.objects.length) {
      alertNotice.value = '正在读取活动告警'
      loading.value = false
      try {
        const rows = await alertApi.list({ clusterId: app.clusterId, namespace: app.namespace, status: 'firing', limit: 200 })
        if (!active) return
        alerts.value = rows.filter(a => a.clusterId === app.clusterId && a.namespace === app.namespace && a.status === 'firing' && alertObject(a, data.objects))
        alertNotice.value = rows.length >= 200 ? '告警关联限该命名空间最近 200 条活动告警' : ''
      } catch { if (active) alertNotice.value = '活动告警查询失败' }
    } else if (data.workloads.length) alertNotice.value = '缺少已发布对象清单，无法关联告警'
  } catch { if (active) error.value = true }
  finally { if (active) loading.value = false }
}, { immediate: true })

function show(subject: string, key: string, unit = '') {
  if (!view.value) return '—'
  const val = latest(view.value, subject, key)
  if (val == null) return '—'
  if (key === 'restarts') return String(Math.round(val * 10) / 10)
  return ['核', '字节', '字节/秒'].includes(unit) ? formatMetricValue(val, unit, false)
    : [Number(val.toFixed(2)), unit].filter(v => v !== '').join(' ')
}
function series(subject: string, metric: { key: string; label: string }) {
  return [{ legend: metric.label, points: view.value?.data[subject]?.[metric.key] ?? [] }]
}
function ingressTitle(metric: typeof httpMetrics[number]) {
  const value = show('@app', metric.key, metric.unit)
  return value === '—' ? `${metric.label}（${metric.unit}）` : `${metric.label} · ${value}`
}
function serviceState(key: string, canary: boolean) {
  const s = props.overview.services.find(s => s.key === key)
  return stateNames[(canary ? s?.canary?.state : s?.state) ?? 'UNKNOWN'] ?? '未知'
}
function refresh() { reload.value++; emit('refreshStatus') }
</script>

<template>
  <section class="monitor" v-loading="loading" aria-label="应用监控">
    <header><h2>应用监控</h2><div class="actions">
      <el-radio-group v-model="hours" size="small" aria-label="监控时间窗">
        <el-radio-button v-for="h in [1, 6, 24]" :key="h" :value="h">{{ h }} 小时</el-radio-button>
      </el-radio-group>
      <el-button size="small" :loading="loading" @click="refresh">刷新</el-button>
    </div></header>
    <p v-if="error" role="alert">监控读取失败，请刷新重试。</p>
    <template v-if="view && verdict">
      <section class="panel summary">
        <div><h3>健康状态</h3><strong :class="{ danger: verdict.reasons.length }">{{ verdict.title }}</strong></div>
        <div><h3>活动告警</h3><strong>{{ alertNotice && !alerts.length ? '—' : alerts.length }}</strong></div>
        <div><h3>观测截止</h3><time>{{ apiDate(view.end * 1000) }}（北京时间）</time></div>
        <ul v-if="verdict.reasons.length" class="wide danger"><li v-for="r in verdict.reasons" :key="r">{{ r }}</li></ul>
        <details v-if="verdict.missing.length" class="wide"><summary>采集与权限说明（{{ verdict.missing.length }}）</summary><ul>
          <li v-for="m in verdict.missing" :key="m">{{ m }}</li>
        </ul></details>
        <div v-if="alerts.length" class="wide"><span v-for="a in alerts" :key="a.id" class="alert">{{ a.alertname }} · {{ a.severity || '未分级' }}</span></div>
      </section>
      <section><h3>应用入口</h3>
        <p v-if="!view.workloads.some(w => w.ingress)">当前线上版本没有 HTTP 网关入口，可在服务表查看后台任务与内部服务。</p>
        <template v-else><p>每个点统计此前 5 分钟经平台 HTTP 网关进入应用的请求。没有请求时，错误率和 P95 延迟没有可计算的值。</p>
          <div class="charts"><MetricChart v-for="m in httpMetrics" :key="m.key"
            :title="ingressTitle(m)"
            :unit="m.unit" :series="series('@app', m)" :window="view" :markers="view.releases" :empty-text="ingressEmpty(m.label)" /></div>
        </template>
        <div class="releases"><span>{{ hasIngressSamples && view.releases.length ? '竖虚线表示发布' : '窗口内发布' }}</span><span v-if="!view.releases.length">无</span>
          <el-button v-for="r in view.releases" :key="r.releaseNo" link type="primary" @click="emit('timeline', r.releaseNo)">#{{ r.releaseNo }} · {{ apiDate(r.ts * 1000).slice(5,16) }}</el-button>
        </div>
      </section>
      <section><h3>线上服务</h3><p>表格展示最新采样。重启数为所选时段的计数器增量估算；— 表示没有近期有效样本，具体原因见采集说明。</p>
        <el-table :data="view.workloads" empty-text="尚无已发布的工作负载">
          <el-table-column label="服务" min-width="148"><template #default="{row}">{{ row.key }}{{ row.canary ? ' · 灰度' : '' }}</template></el-table-column>
          <el-table-column label="状态" min-width="85"><template #default="{row}">{{ serviceState(row.key, row.canary) }}</template></el-table-column>
          <el-table-column label="就绪 / 期望" min-width="100"><template #default="{row}">{{ show(row.name,'ready') }} / {{ show(row.name,'desired') }}</template></el-table-column>
          <el-table-column label="窗口重启" min-width="95"><template #default="{row}">{{ show(row.name,'restarts') }}</template></el-table-column>
          <el-table-column v-for="m in [...resources.slice(0,2), ...httpMetrics]" :key="m.key" :label="m.label" min-width="105">
            <template #default="{row}">{{ !row.http && httpMetrics.includes(m) ? '不适用' : show(row.name,m.key,m.unit) }}</template>
          </el-table-column>
          <el-table-column label="排查" width="110"><template #default="{row}">
            <el-button link type="primary" @click="selected = selected === row.name ? '' : row.name">{{ selected === row.name ? '收起' : '趋势' }}</el-button>
            <router-link v-if="canReadLogs" :to="{ name: 'observability-logs', query: { clusterId: application.clusterId, namespace: application.namespace, workload: row.name, from: view.start*1000, to: view.end*1000 } }">日志</router-link>
          </template></el-table-column>
        </el-table>
        <div v-if="chartWorkload"><h4>{{ chartWorkload.name }} · 服务趋势</h4><div class="charts">
          <MetricChart v-for="m in chartMetrics" :key="m.key" :title="m.label + '（' + m.unit + '）'" :unit="m.unit" :series="series(selected,m)" :window="view" :markers="view.releases" />
        </div></div>
      </section>
      <section><h3>依赖指标</h3><p v-if="!view.dependencies.length">此应用尚未配置依赖。</p>
        <article v-for="d in view.dependencies" :key="d.key" class="panel dep">
          <header><div><b>{{ d.key }}</b><span class="sub">{{ overview.dependencies.find(x => x.key === d.key)?.code }}</span></div>
            <el-button link type="primary" @click="emit('dependency', d.key)">依赖详情</el-button></header>
          <p v-if="d.status !== 'ENABLED'">{{ depCollection[d.status] ?? '采集状态未知' }}</p>
          <template v-else><p>整个实例的指标，包含共享该实例的其他应用产生的负载。</p>
            <div class="values"><div v-for="m in d.metrics" :key="m.key"><small>{{ m.label }}</small><b>{{ show('dep:' + d.instanceId,m.key,m.kind === 'STATE' ? '' : m.unit) }}</b></div>
              <el-button link type="primary" @click="openedDep = openedDep === d.key ? '' : d.key">{{ openedDep === d.key ? '收起' : '查看趋势' }}</el-button></div>
            <div v-if="openedDep === d.key" class="charts"><MetricChart v-for="m in d.metrics" :key="m.key" :title="m.label + '（' + m.unit + '）'" :unit="m.unit" :series="series('dep:'+d.instanceId,m)" :window="view" :markers="view.releases" /></div>
          </template>
        </article>
      </section>
    </template>
  </section>
</template>

<style scoped>
.monitor { display:grid; gap:20px; min-height:160px; min-width:0; }
header,.actions,.values,.releases { display:flex; gap:12px; align-items:center; flex-wrap:wrap; }
header { justify-content:space-between; }
h2,h3,h4,p,ul { margin:0; } h2 {font-size:18px} h3,h4 {font-size:15px}
p,.sub,small,.releases>span {color:var(--text-2);font-size:13px}
p,.releases,.charts,.dep,.values,h4 {margin-top:10px}
.panel {padding:16px 20px} .summary {display:flex;align-items:baseline;gap:14px 32px;flex-wrap:wrap}
.summary h3,.values small {display:block;font-size:12px;font-weight:400;color:var(--el-text-color-secondary);margin-bottom:5px}
.wide {width:100%} .danger {color:var(--el-color-danger)} details,li,time {font-size:13px}
.alert,.sub {margin-left:8px}.charts {display:grid;grid-template-columns:repeat(auto-fit,minmax(min(245px,100%),1fr));gap:12px}
.values {gap:18px 28px}.values b {font-size:15px} a {color:var(--el-color-primary);margin-left:8px}
</style>

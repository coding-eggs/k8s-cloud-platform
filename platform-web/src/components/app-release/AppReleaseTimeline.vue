<script setup lang="ts">
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { computed, ref, watch } from 'vue'
import { alertApi, applicationApi, appReleaseApi } from '@/api'
import { canListAlerts } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { usePermission } from '@/stores/permission'
import type { ApplicationView, AppObjectRef } from '@/types'
import { EXEC_STAGE, RELEASE_STATUS } from './releaseUtil'
import { alertObject, apiDate, eventInstant, instant, releaseWindow } from './timelineUtil'

const props = defineProps<{ application: ApplicationView; releaseNo: number; tenantId?: string }>()
defineEmits<{ close: [] }>()
const perm = usePermission()
const canReadAlerts = computed(() => canListAlerts(perm.has))
type Source = '发布' | '执行日志' | '集群事件' | '告警'
interface Entry {
  at: number; source: Source; title: string; message: string; incident?: boolean; object?: Pick<AppObjectRef, 'kind' | 'name'>
}
const rows = ref<Entry[]>([])
const problems = ref<string[]>([])
const status = ref('')
const workloads = ref<AppObjectRef[]>([])
const loading = ref(false)
const window = ref<{ from: number; to: number } | null>(null)
const onlyIncidents = ref(false)
const visible = computed(() => onlyIncidents.value ? rows.value.filter(r => r.incident) : rows.value)
const refresh = ref(0)
watch(() => [props.application.id, props.releaseNo, props.tenantId, refresh.value, canReadAlerts.value], async (_, __, onCleanup) => {
  let stale = false
  onCleanup(() => { stale = true })
  const app = props.application
  const no = props.releaseNo
  const entries: Entry[] = []
  const notices: string[] = []
  loading.value = true
  rows.value = []
  window.value = null
  problems.value = []
  workloads.value = []
  const [detail, logs, events] = await Promise.allSettled([
    appReleaseApi.get(app.id, no, props.tenantId),
    appReleaseApi.logs(app.id, no, props.tenantId),
    applicationApi.events(app.id, props.tenantId),
  ])
  if (stale) return
  const release = detail.status === 'fulfilled' ? detail.value : undefined
  if (!release) notices.push('发布记录读取失败')
  if (release && Number.isFinite(instant(release.createdAt))) {
    entries.push({ at: instant(release.createdAt), source: '发布',
      title: ['创建发布记录', release.createdBy].filter(Boolean).join(' · '), message: release.note || '' })
  }
  const logRows = logs.status === 'fulfilled' ? logs.value : []
  if (logs.status === 'rejected') notices.push('执行日志读取失败')
  else if (!logRows.length) notices.push('这次发布没有已归档的执行日志')
  for (const log of logRows) {
    const at = instant(log.createdAt)
    if (!Number.isFinite(at)) continue
    entries.push({ at, source: '执行日志', title: EXEC_STAGE[log.stage ?? ''] ?? log.stage ?? '执行',
      message: log.message, incident: ['ERROR', 'WARN'].includes(log.level) })
  }
  const range = releaseWindow(release?.createdAt, logRows, Date.now())
  if (!range) notices.push('缺少有效的发布时刻，无法关联时间窗内的集群事件和告警')
  if (events.status === 'rejected') notices.push('应用集群事件读取失败')
  else if (range) {
    for (const e of events.value) {
      const at = eventInstant(e, range)
      if (at === undefined) continue
      entries.push({ at, source: '集群事件', title: [e.objectKind, e.objectName].filter(Boolean).join('/') || '应用事件',
        message: [e.reason, e.message].filter(Boolean).join(' · '), incident: e.type === 'Warning',
        object: e.objectKind && e.objectName ? { kind: e.objectKind, name: e.objectName } : undefined })
    }
    if (events.value.length >= 200) notices.push('集群返回了最近 200 条应用事件，较早记录可能已被截断')
  }
  if (range && release?.objects?.length && canReadAlerts.value) {
    try {
      const alerts = await alertApi.list({ clusterId: app.clusterId, namespace: app.namespace, limit: 200,
        from: apiDate(range.from), to: apiDate(range.to + 1000) })
      if (stale) return
      for (const a of alerts) {
        const at = instant(a.startsAt)
        const object = alertObject(a, release.objects)
        if (a.clusterId !== app.clusterId || a.namespace !== app.namespace || !object || !(at >= range.from && at <= range.to)) continue
        entries.push({ at, source: '告警', title: a.alertname, message: object.kind + '/' + object.name,
          object, incident: true })
      }
      if (alerts.length >= 200) notices.push('该命名空间告警已达 200 条，本次关联只覆盖最近 200 条')
    } catch { notices.push('关联告警读取失败') }
  } else if (!canReadAlerts.value) notices.push('当前角色没有告警查询权限')
  else if (range && !release?.objects?.length) notices.push('发布未记录集群对象，无法匹配对象告警')
  if (stale) return
  status.value = release ? RELEASE_STATUS[release.status]?.text ?? release.status : ''
  workloads.value = release?.objects?.filter(obj => obj.namespace === app.namespace &&
    ['Deployment', 'StatefulSet', 'DaemonSet'].includes(obj.kind)) ?? []
  window.value = range
  problems.value = notices
  rows.value = entries.sort((a, b) => a.at - b.at)
  loading.value = false
}, { immediate: true })
function logTarget(object?: Entry['object']) {
  if (!object || !window.value || !perm.has(pageCodes.observability.logs)) return null
  const kind = object.kind.toLowerCase()
  if (!['pod', 'deployment', 'statefulset', 'daemonset'].includes(kind)) return null
  return { name: 'observability-logs', query: { clusterId: props.application.clusterId, namespace: props.application.namespace,
    [kind === 'pod' ? 'pod' : 'workload']: object.name, from: window.value.from, to: window.value.to } }
}
</script>

<template>
  <el-drawer :model-value="true" :title="'发布 #' + releaseNo + ' · 故障时间线'" size="min(680px, 100%)" @closed="$emit('close')">
    <div v-loading="loading" class="timeline">
      <div class="toolbar">
        <strong>{{ application.displayName || application.name }}<template v-if="!loading && status"> · {{ status }}</template></strong>
        <el-checkbox v-model="onlyIncidents">只看异常</el-checkbox>
        <el-button :loading="loading" @click="refresh++">刷新</el-button>
      </div>
      <p>集群事件的保留时长由 Kubernetes 集群配置决定，过期后无法在平台回看。排查较早的发布时，可先查看当次发布的执行日志。</p>
      <p v-if="window">关联范围 {{ apiDate(window.from) }} 至 {{ apiDate(window.to) }}（北京时间）。集群事件限本应用，告警按发布对象匹配。</p>
      <details v-if="window && workloads.length && perm.has(pageCodes.observability.logs)">
        <summary>查看发布工作负载日志（{{ workloads.length }}）</summary>
        <router-link v-for="w in workloads" :key="w.kind + '/' + w.name" :to="logTarget(w)!">{{ w.kind }}/{{ w.name }}</router-link>
      </details>
      <p v-for="p in problems" :key="p" class="notice">{{ p }}</p>
      <ol v-if="visible.length">
        <li v-for="(r, i) in visible" :key="i" :class="{ incident: r.incident }">
          <small><time>{{ apiDate(r.at) }}</time> · {{ r.source }}</small>
          <strong>{{ r.title }}</strong>
          <span v-if="r.message" :class="{ 'release-note': r.source === '发布' }">{{ r.message }}</span>
          <AdmissionFailure v-if="r.incident && (r.source === '执行日志' || r.source === '集群事件')"
            :scope="application" :message="r.message" :context="r.title" />
          <router-link v-if="logTarget(r.object)" :to="logTarget(r.object)!">查看事发日志</router-link>
        </li>
      </ol>
      <p v-else-if="!loading">{{ onlyIncidents ? '当前可读取的记录中没有异常条目。' : '暂无可展示的时间记录。' }}</p>
    </div>
  </el-drawer>
</template>

<style scoped>
.timeline { min-height: 130px; }
.toolbar { display: flex; gap: 12px; flex-wrap: wrap; align-items: center; }
.toolbar strong { margin-right: auto; }
p, small { color: var(--el-text-color-secondary); font-size: 12px; }
.notice { color: var(--el-color-warning-dark-2); }
ol { list-style: none; padding: 0; }
li { margin-left: 4px; border-left: 2px solid var(--el-border-color); padding: 4px 12px 14px; display: grid; gap: 3px; font-size: 13px; }
li.incident { border-color: var(--el-color-warning); }
li span { white-space: pre-wrap; overflow-wrap: anywhere; }
.release-note { max-height: 35vh; overflow: auto; line-height: 1.6; }
a { color: var(--el-color-primary); }
details { font-size: 13px; }
summary { cursor: pointer; }
details a { display: block; margin: 4px 0; }
</style>

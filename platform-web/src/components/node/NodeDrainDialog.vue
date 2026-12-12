<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { TopRight } from '@element-plus/icons-vue'
import FieldHelper from '@/components/FieldHelper.vue'
import { nodeApi } from '@/api'
import type { NodeDrainPreview, NodeDrainResult } from '@/types'

const props = defineProps<{ clusterId: string; name: string }>()
const emit = defineEmits<{ close: []; drained: [] }>()
const force = ref(false)
const deleteEmptyDir = ref(false)
const impact = ref<NodeDrainPreview>()
const error = ref('')
const expired = ref(false)
const loading = ref(false)
const submitting = ref(false)
const result = ref<{ [K in keyof Required<NodeDrainResult>]: string[] }>()
let serial = 0
let expiry: ReturnType<typeof setTimeout> | undefined
const actionText = { EVICT: '申请驱逐', SKIP: '跳过', PDB_BLOCK: '预计被预算阻断', BLOCKED: '预计无法驱逐', FORCE_DELETE: '预算阻断时直接删除', UNKNOWN: '驱逐结果未知' }
type WorkloadImpact = NodeDrainPreview['workloads'][number]
type PodImpact = WorkloadImpact['pods'][number]
const skipExplanations: Record<string, string> = {
  '镜像 Pod': '这是节点上静态 Pod 的镜像，由该节点的 kubelet 管理。',
  '无控制器 Pod': '这个 Pod 没有控制器，驱逐后可能没有替代实例。',
  DaemonSet: 'DaemonSet 负责在符合条件的节点上各运行一个实例，这个 Pod 应留在本节点。',
  '含 emptyDir 临时数据': '这个 Pod 使用 emptyDir 临时卷，当前选项会保留卷里的数据。勾选「允许驱逐使用 emptyDir 的 Pod」可重新预览。',
}
function actionHelp(pod: PodImpact) {
  if (pod.skipReason || pod.action === 'SKIP') {
    const reason = skipExplanations[pod.skipReason ?? ''] ?? (pod.skipReason || '这个 Pod 符合本次维护的跳过条件。')
    return `${reason}\n确认后，若仍符合此条件，平台会保留这个 Pod，记录跳过原因并继续处理下一个。`
  }
  const reason = pod.budget === '无匹配预算'
    ? '当前没有匹配这个 Pod 的中断预算（PDB）。'
    : `此 Pod 的中断预算（PDB）评估结果为「${pod.budget || '未知'}」。`
  const outcome = force.value
    ? '若 Kubernetes 明确因 PDB 拒绝驱逐，已勾选的选项会让平台直接请求删除这个 Pod。其他错误记为失败。'
    : '若 Kubernetes 拒绝，平台会记录失败原因并继续处理下一个 Pod。'
  const accepted = pod.action === 'EVICT' ? '请求被接受后，原 Pod 将终止。控制器按需补副本，平台不会等待新实例就绪。' : ''
  const storage = pod.emptyDir ? '\n原 Pod 被移除时，emptyDir 中的数据将丢失。' : ''
  return `${reason}\n确认后，平台会重新读取节点上的 Pod，并向 Kubernetes 申请驱逐仍符合条件的实例。${accepted}${outcome}${storage}`
}
function atRisk(workload: WorkloadImpact) {
  return workload.readyReplicas != null && workload.affectedReady > 0 && workload.affectedReady >= workload.readyReplicas
}
const podCount = computed(() => impact.value?.workloads.reduce((sum, workload) => sum + workload.pods.length, 0) ?? 0)
const options = computed(() => ({ ...props, force: force.value, deleteEmptyDir: deleteEmptyDir.value }))

async function preview() {
  const generation = ++serial
  clearTimeout(expiry)
  expired.value = false
  loading.value = true
  impact.value = undefined
  error.value = ''
  try {
    const data = await nodeApi.drainPreview(options.value)
    if (generation !== serial) return
    impact.value = data
    expiry = setTimeout(() => { expired.value = true }, 60_000)
  } catch (e) {
    if (generation === serial) error.value = e instanceof Error ? e.message : '读取失败'
  } finally {
    if (generation === serial) loading.value = false
  }
}
watch(options, preview, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => { ++serial; clearTimeout(expiry) })

async function submit() {
  if (!impact.value || expired.value || submitting.value || result.value) return
  const generation = serial
  submitting.value = true
  try {
    const res = await nodeApi.drain(options.value)
    if (generation !== serial) return
    result.value = { evicted: res.evicted ?? [], skipped: res.skipped ?? [], errors: res.errors ?? [] }
    emit('drained')
  } catch {
    if (generation === serial) await preview()
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="`节点维护影响 · ${name}`" width="min(1100px, 96vw)" top="6vh"
    :close-on-click-modal="!submitting" :close-on-press-escape="!submitting" :show-close="!submitting" @close="emit('close')">
    <template v-if="!result">
      <fieldset class="options">
        <legend>驱逐选项</legend>
        <el-checkbox v-model="deleteEmptyDir" :disabled="submitting">允许驱逐使用 emptyDir 的 Pod（将丢失临时数据）</el-checkbox>
        <el-checkbox v-model="force" :disabled="submitting">允许在 PDB 阻断时删除 Pod</el-checkbox>
      </fieldset>
      <div aria-live="polite">
        <p v-if="loading">正在读取 Pod、就绪副本与中断预算…</p>
        <el-alert v-if="error" :title="'预览失败：' + error" type="error" :closable="false" />
        <el-alert v-if="expired" title="预览已过期，请刷新后确认。" type="warning" :closable="false" />
        <template v-if="impact">
          <header class="summary">
            <h3>影响明细</h3>
            <span>{{ impact.workloads.length }} 个工作负载 · {{ podCount }} 个实例</span>
          </header>
          <div v-if="podCount" class="table-scroll" tabindex="0" role="region" aria-label="节点维护影响明细">
            <table class="impact-table" aria-label="实例影响">
              <colgroup><col style="width: 20%"><col style="width: 26%"><col style="width: 17%"><col style="width: 19%"><col style="width: 18%"></colgroup>
              <thead><tr>
                <th scope="col">工作负载 / 命名空间</th><th scope="col">实例名称（Pod）</th>
                <th scope="col">就绪副本影响</th><th scope="col">预计操作</th><th scope="col">中断预算（PDB）</th>
              </tr></thead>
              <tbody v-for="w in impact.workloads" :key="w.namespace + '/' + w.owner">
                <tr v-for="(pod, index) in w.pods" :key="pod.name">
                  <th v-if="index === 0" scope="rowgroup" :rowspan="w.pods.length">
                    {{ w.owner }}<small>{{ w.namespace }}</small>
                  </th>
                  <td>
                    <router-link class="pod-link" target="_blank" rel="noopener noreferrer"
                      :aria-label="`${pod.name}（在新窗口查看实例详情）`"
                      :to="{ name: 'node-pod-detail', params: { clusterId, nodeName: name, namespace: w.namespace, podName: pod.name } }">
                      {{ pod.name }}<el-icon aria-hidden="true"><TopRight /></el-icon>
                    </router-link>
                  </td>
                  <td v-if="index === 0" :rowspan="w.pods.length">
                    <template v-if="w.readyReplicas != null">
                      涉及 <b>{{ w.affectedReady }}</b> / {{ w.readyReplicas }} 个
                      <small v-if="atRisk(w)" class="risk">可能失去全部就绪副本</small>
                    </template>
                    <template v-else>{{ w.readinessNote || '就绪副本数未知' }}</template>
                  </td>
                  <td>
                    <FieldHelper :text="actionHelp(pod)">
                      <span class="action" tabindex="0" :data-action="pod.skipReason ? 'SKIP' : pod.action">{{ pod.skipReason ? '跳过' : actionText[pod.action] }}</span>
                    </FieldHelper>
                    <small v-if="pod.skipReason">{{ pod.skipReason }}</small>
                    <small v-else-if="pod.emptyDir" class="caution">驱逐将丢失 emptyDir 数据</small>
                  </td>
                  <td>{{ pod.budget || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty">节点上没有 Pod。</p>
          <p class="observed">观测时间 {{ new Date(impact.observedAt).toLocaleString() }} · 最终结果以执行时的集群状态为准</p>
        </template>
      </div>
    </template>
    <template v-else>
      <el-alert :type="result.errors.length ? 'warning' : 'success'" :closable="false"
        :title="`已接受驱逐 ${result.evicted.length}，跳过 ${result.skipped.length}，失败 ${result.errors.length}`" />
      <p v-for="line in result.errors" :key="line">{{ line }}</p>
      <p v-for="line in result.skipped" :key="line">{{ line }}</p>
    </template>
    <template #footer>
      <el-button :disabled="submitting" @click="emit('close')">关闭</el-button>
      <el-button v-if="!result" :disabled="loading || submitting" @click="preview">刷新预览</el-button>
      <el-button v-if="!result" type="danger" :loading="submitting" :disabled="!impact || expired || loading" @click="submit">确认驱逐</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.options { display: flex; flex-wrap: wrap; gap: 4px 24px; min-width: 0; margin: 0 0 20px; padding: 8px 14px; border: 1px solid var(--border); border-radius: 8px; }
.options legend, .summary h3 { font-weight: 600; color: var(--text-1); }
.options legend { padding: 0 6px; }
.options .el-checkbox { height: auto; min-height: 30px; margin: 0; white-space: normal; }
.summary { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px 12px; margin: 12px 0; }
.summary h3 { margin: 0; font-size: 16px; }
.summary span, .observed, .impact-table small { color: var(--text-2); font-size: 12px; }
.table-scroll { max-height: 48vh; overflow: auto; border: 1px solid var(--border); border-radius: 8px; }
.impact-table { width: 100%; min-width: 810px; table-layout: fixed; border-collapse: separate; border-spacing: 0; font-size: 13px; line-height: 1.55; }
.impact-table th, .impact-table td { text-align: left; vertical-align: top; overflow-wrap: anywhere; padding: 10px 12px; }
.impact-table thead th { position: sticky; top: 0; z-index: 1; background: var(--panel-hover); color: var(--text-2); font-weight: 600; }
.impact-table tbody th { color: var(--text-1); font-weight: 600; }
.impact-table tbody :is(th, td) { border-top: 1px solid var(--border); }
.impact-table small { display: block; margin-top: 3px; font-weight: 400; }
.pod-link { color: var(--info); font-weight: 600; text-underline-offset: 3px; text-decoration: none; }
.pod-link:hover, .pod-link:focus-visible { text-decoration: underline; }
.pod-link:focus-visible, .table-scroll:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.pod-link .el-icon { margin-left: 3px; font-size: 11px; }
.action { display: inline-block; padding: 1px 6px; border-radius: 4px; background: var(--panel-hover); color: var(--text-1); cursor: help; text-decoration: underline dotted; text-underline-offset: 3px; }
.action:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.action[data-action="SKIP"] { color: var(--text-2); }
.action:is([data-action="PDB_BLOCK"], [data-action="UNKNOWN"]), .impact-table .caution { color: color-mix(in srgb, var(--warning) 78%, var(--text-1)); }
.action:is([data-action="PDB_BLOCK"], [data-action="UNKNOWN"]) { background: color-mix(in srgb, var(--warning) 10%, var(--panel)); }
.action:is([data-action="BLOCKED"], [data-action="FORCE_DELETE"]), .impact-table .risk { color: var(--danger); font-weight: 600; }
.action:is([data-action="BLOCKED"], [data-action="FORCE_DELETE"]) { background: color-mix(in srgb, var(--danger) 9%, var(--panel)); }
.observed { margin: 10px 0 0; }
.empty { margin: 0; padding: 24px; text-align: center; background: var(--panel-hover); border-radius: 8px; }
</style>

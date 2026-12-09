<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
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
type PodImpact = NodeDrainPreview['workloads'][number]['pods'][number]
function expectedAction(pod: PodImpact) {
  if (pod.skipReason) return '跳过 · ' + pod.skipReason
  return actionText[pod.action] + (pod.emptyDir ? ' · 丢失 emptyDir 数据' : '')
}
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
  <el-dialog :model-value="true" :title="`节点维护影响 · ${name}`" width="min(780px, 95vw)"
    :close-on-click-modal="!submitting" :close-on-press-escape="!submitting" :show-close="!submitting" @close="emit('close')">
    <template v-if="!result">
      <el-checkbox v-model="deleteEmptyDir" :disabled="submitting">允许驱逐使用 emptyDir 的 Pod（将丢失临时数据）</el-checkbox>
      <el-checkbox v-model="force" :disabled="submitting">允许在 PDB 阻断时删除 Pod</el-checkbox>
      <div aria-live="polite">
        <p v-if="loading">正在读取 Pod、就绪副本与中断预算…</p>
        <el-alert v-if="error" :title="'预览失败：' + error" type="error" :closable="false" />
        <el-alert v-if="expired" title="预览已过期，请刷新后确认。" type="warning" :closable="false" />
        <template v-if="impact">
          <p>观测时间 {{ new Date(impact.observedAt).toLocaleString() }} · 最终结果以执行时的集群状态为准</p>
          <p v-if="!impact.workloads.length">节点上没有 Pod。</p>
          <section v-for="w in impact.workloads" :key="w.namespace + '/' + w.owner" class="group">
            <strong>{{ w.namespace }} / {{ w.owner }}</strong>
            <p v-if="w.readyReplicas == null">{{ w.readinessNote || '就绪副本数未知' }}</p>
            <p v-else>就绪副本 {{ w.readyReplicas }}，本次涉及 {{ w.affectedReady }} 个</p>
            <el-tag v-if="w.readyReplicas != null && w.affectedReady > 0 && w.affectedReady >= w.readyReplicas" type="danger">可能失去全部就绪副本</el-tag>
            <el-table :data="w.pods" size="small">
              <el-table-column prop="name" label="Pod" min-width="160" />
              <el-table-column label="预计操作" min-width="160">
                <template #default="{ row }">{{ expectedAction(row) }}</template>
              </el-table-column>
              <el-table-column prop="budget" label="中断预算（PDB）" min-width="150" />
            </el-table>
          </section>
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
.group { margin: 16px 0; }
.group p { margin: 4px 0; }
</style>

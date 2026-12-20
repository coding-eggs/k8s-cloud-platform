<script setup lang="ts">
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { ref, watch } from 'vue'
import http from '@/api/http'
import { fmtDate } from '@/utils/format'
import { eventStage } from '@/utils/eventStage'
import type { AppEvent } from '@/types'

const props = defineProps<{
  scope: { tenantId: string; clusterId: string; namespace: string }
  object: { kind?: string; name: string; uid?: string }
  pod?: boolean
}>()
const events = ref<AppEvent[]>([])
const notices = ref<string[]>([])
const loading = ref(false)
const error = ref('')
let generation = 0

async function load() {
  const seq = ++generation
  const { name, uid } = props.object
  const kind = props.pod ? 'pod' : props.object.kind
  events.value = []
  notices.value = []
  error.value = ''
  loading.value = false
  if (!uid || !kind) {
    error.value = '缺少对象身份，请刷新详情后重试。'
    return
  }
  loading.value = true
  try {
    const path = '/' + (props.pod ? 'pods' : 'workloads') + '/' + encodeURIComponent(name) + '/diagnostics'
    const result = await http.get<never, { events: AppEvent[]; notices: string[] }>(path, {
      params: { ...props.scope, uid, kind: props.pod ? undefined : kind }, silent403: true,
    })
    if (seq !== generation) return
    events.value = result.events
    notices.value = result.notices
  } catch (e) {
    if (seq === generation) error.value = '无法读取对象事件。' + (e instanceof Error ? e.message : '请检查集群连接和事件读取权限。')
  } finally {
    if (seq === generation) loading.value = false
  }
}
watch(() => [props.object, props.scope], load, { immediate: true })
</script>

<template>
  <section class="diagnostics" aria-label="创建、调度与运行事件">
    <header><h3>创建、调度与运行事件</h3><el-button text size="small" :loading="loading" @click="load">刷新事件</el-button></header>
    <p v-if="loading">正在读取集群事件…</p>
    <p v-else-if="error" role="status">{{ error }}</p>
    <template v-else>
      <p v-for="notice in notices" :key="notice" role="status">{{ notice }}</p>
      <p v-if="!events.length && !notices.length">当前对象没有可见事件，集群可能已清理较早的记录。</p>
      <ol v-if="events.length">
        <li v-for="(e, index) in events" :key="index">
          <strong>{{ eventStage(e.stage) }}</strong> · {{ e.reason }}
          <span>{{ e.objectKind }}/{{ e.objectName }} · {{ fmtDate(e.lastTimestamp) }}</span>
          <div>{{ e.message }}</div>
          <AdmissionFailure :message="e.message" :scope="scope" :context="[e.objectKind, e.objectName, e.reason].filter(Boolean).join(' · ')" />
        </li>
      </ol>
    </template>
  </section>
</template>

<style scoped>
.diagnostics { min-width: 0; }
header { display: flex; align-items: center; justify-content: space-between; }
h3 { margin: 0; font-size: 14px; }
p, span { color: var(--text-2); font-size: 13px; }
ol { margin: 8px 0; padding: 0; list-style: none; max-height: 340px; overflow: auto; }
li { padding: 8px 0; border-bottom: 1px solid var(--border); overflow-wrap: anywhere; font-size: 13px; }
li div { white-space: pre-wrap; }
li span { display: block; margin: 4px 0; }
</style>

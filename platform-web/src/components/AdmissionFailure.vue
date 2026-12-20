<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { diagnoseAdmission, type AdmissionScope } from '@/utils/admissionDiagnosis'
import AdmissionDiagnosisDrawer from './AdmissionDiagnosisDrawer.vue'

const props = defineProps<{
  message?: string | null
  scope?: AdmissionScope | null
  context?: string
  compact?: boolean
  terminating?: number | null
}>()
const issue = computed(() => diagnoseAdmission(props.message))
const waiting = computed(() => issue.value?.gpu && (props.terminating ?? 0) > 0)
const open = ref(false)
watch([() => props.message, () => props.scope?.clusterId, () => props.scope?.namespace, () => props.context], () => { open.value = false })
</script>

<template>
  <div v-if="issue" class="admission-failure">
    <el-button link type="primary" @click.stop="open = true">{{ waiting ? '旧副本正在退出，等待 GPU 释放' : '准入诊断' }}<template v-if="!compact && !waiting"> · {{ issue.title }}</template></el-button>
    <AdmissionDiagnosisDrawer v-if="open" :issue="issue" :scope="scope" :context="context" @close="open = false" />
  </div>
</template>

<style scoped>
.admission-failure { margin: 5px 0; min-width: 0; }
.admission-failure .el-button { max-width: 100%; white-space: normal; text-align: left; line-height: 1.5; height: auto; }
</style>

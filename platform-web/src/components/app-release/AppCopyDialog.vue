<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { isAxiosError } from 'axios'
import { ElMessage } from 'element-plus'
import { applicationApi } from '@/api'
import type { AppCopyRequest, ApplicationTarget, ApplicationView } from '@/types'
import ApplicationTargetSelect from './ApplicationTargetSelect.vue'
import { copyRequest, matchesCopy, pendingCopy, targetKey } from './applicationCopy'
import { errMsg } from './releaseUtil'

const visible = defineModel<boolean>({ required: true })
const props = defineProps<{ source: ApplicationView; tenantId?: string; live: number; blocked: string }>()
const emit = defineEmits<{ openApp: [app: ApplicationView]; refresh: [] }>()
const releaseNo = ref(0)
const name = ref('')
const location = ref('')
const targets = ref<ApplicationTarget[]>([])
const loading = ref(false)
const submitting = ref(false)
const error = ref('')
const existing = ref<ApplicationView>()
const selected = computed(() => targets.value.find(t => targetKey(t) === location.value))
const changed = computed(() => props.live !== releaseNo.value)
const tenant = computed(() => props.source.tenantId ?? props.tenantId)
const uncertain = ref<AppCopyRequest>()
const selection = computed(() => selected.value && ({ appId: props.source.id, tenantId: tenant.value,
  releaseNo: releaseNo.value, target: selected.value, name: name.value }))
const retryOriginal = computed(() => !!uncertain.value && !!selection.value && matchesCopy(uncertain.value, selection.value))
const canSubmit = computed(() => !!selected.value && !!name.value.trim() && !submitting.value
  && (retryOriginal.value || (!changed.value && !props.blocked)))

watch(visible, async (open, _, onCleanup) => {
  if (!open) return
  let current = true
  onCleanup(() => { current = false })
  uncertain.value = pendingCopy(props.source.id, tenant.value, sessionStorage)
  releaseNo.value = uncertain.value?.releaseNo ?? props.live
  name.value = uncertain.value?.name ?? props.source.name
  location.value = uncertain.value ? targetKey({ clusterId: uncertain.value.targetClusterId, namespace: uncertain.value.targetNamespace }) : ''
  targets.value = []
  error.value = ''
  existing.value = undefined
  loading.value = true
  try {
    const options = await applicationApi.options(undefined, tenant.value)
    if (!current) return
    targets.value = options.targets ?? []
    if (!location.value && targets.value.length === 1 && targets.value[0]) location.value = targetKey(targets.value[0])
  } catch (e) {
    if (current) error.value = errMsg(e, '部署位置加载失败')
  } finally {
    if (current) loading.value = false
  }
})
watch([name, location], () => { error.value = ''; existing.value = undefined })

async function submit() {
  if (!canSubmit.value || !selected.value || !selection.value) return
  const target = selected.value
  const targetName = name.value.trim()
  submitting.value = true
  error.value = ''
  let attempt: ReturnType<typeof copyRequest> | undefined
  try {
    attempt = copyRequest(selection.value, sessionStorage)
    const created = await applicationApi.copy(attempt.payload)
    attempt.complete()
    uncertain.value = undefined
    visible.value = false
    ElMessage.success('目标草稿已创建')
    emit('openApp', created)
  } catch (e) {
    error.value = errMsg(e, '复制失败，请重试')
    if (attempt && isAxiosError(e) && (!e.response || e.response.status >= 500)) {
      attempt.uncertain()
      uncertain.value = attempt.payload
    } else {
      attempt?.complete()
      uncertain.value = pendingCopy(props.source.id, tenant.value, sessionStorage)
    }
    if (!retryOriginal.value && /重名|同名|已存在|名称冲突/.test(error.value)) {
      const apps = await applicationApi.list(target.clusterId, tenant.value, true).catch(() => [])
      existing.value = apps.find(a => a.namespace === target.namespace && a.name === targetName)
    }
    emit('refresh')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="复制应用" width="min(540px, 94vw)" :close-on-click-modal="false"
             :close-on-press-escape="!submitting" :show-close="!submitting">
    <el-form label-width="94px" :disabled="submitting" @submit.prevent="submit">
      <el-form-item label="源应用">{{ source.displayName || source.name }}</el-form-item>
      <el-form-item label="来源位置">{{ source.clusterName || source.clusterId }} / {{ source.namespace }}</el-form-item>
      <el-form-item label="复制版本">#{{ releaseNo }}</el-form-item>
      <el-form-item label="部署位置" required>
        <ApplicationTargetSelect v-model="location" v-loading="loading" :targets="targets" />
        <div v-if="!loading && !error && !targets.length">本租户尚未分配命名空间</div>
      </el-form-item>
      <el-form-item label="新应用名" required><el-input v-model="name" maxlength="60" /></el-form-item>
    </el-form>
    <p>目标应用保存为未发布草稿。可稍后配置依赖和资源，再手动发布。</p>
    <el-alert v-if="retryOriginal" type="warning" :closable="false"
              :title="`发布 #${releaseNo} 的复制结果待确认。重试原请求可取回已创建的草稿。`" />
    <el-alert v-if="blocked || changed" type="warning" :closable="false"
              :title="blocked || `线上版本已更新为 #${live}${retryOriginal ? '。' : '，请核对后重新确认。'}`">
      <el-button v-if="changed && !blocked" link type="primary" @click="releaseNo = live; error = ''">使用 #{{ live }}</el-button>
    </el-alert>
    <el-alert v-if="error" type="error" :closable="false" :title="error">
      <el-button v-if="existing" link type="primary" @click="visible = false; emit('openApp', existing)">进入已有应用</el-button>
    </el-alert>
    <template #footer>
      <el-button :disabled="submitting" @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="submitting" :disabled="!canSubmit"
                 @click="submit">{{ retryOriginal ? '重试原请求' : '创建目标草稿' }}</el-button>
    </template>
  </el-dialog>
</template>

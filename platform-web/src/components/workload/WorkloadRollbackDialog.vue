<script setup lang="ts">
/**
 * 回滚对话框：列出该工作负载的历史版本，选一个回滚。
 *
 * <p>版本来自 K8s 自身的 rollout 历史（Deployment→ReplicaSet、StatefulSet/DaemonSet→ControllerRevision），
 * 由后端归一成同一结构（见 types/workload.ts 的 WorkloadRevision）。
 *
 * <p>回滚的语义要说清楚，因为它和"编辑"不一样：把那个版本的 pod 模板<b>覆盖</b>到当前工作负载上，
 * 于是触发一次滚动更新，并产生一个<b>新</b>版本号（旧版本号不会被复用）。
 */
import { computed, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import AdmissionFailure from '@/components/AdmissionFailure.vue'
import { admissionError } from '@/utils/admissionDiagnosis'
import { workloadApi } from '@/api'
import type { K8sWorkload } from '@/types'
import type { WorkloadRevision } from '@/types/workload'
import { fmtAge, fmtDate } from '@/utils/format'
import EmptyState from '@/components/EmptyState.vue'

const props = defineProps<{
  modelValue: boolean
  /** 使用列表行的类型、名称和 UID，避免回滚到同名的其他工作负载。 */
  row: Pick<K8sWorkload, 'name' | 'kind' | 'uid' | 'namespace'> | null
  ctx: { tenantId: string; clusterId: string; namespace: string }
}>()
const rejection = ref('')
const emit = defineEmits<{ 'update:modelValue': [boolean]; done: [] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
})

const loading = ref(false)
const submitting = ref(false)
const revisions = ref<WorkloadRevision[]>([])
const selected = ref<number | null>(null)

// 查询和提交共用同一次选中的对象及访问范围。关窗、切换租户或同名重建都会使旧请求失效。
const target = computed(() => {
  const row = props.row
  const { tenantId, clusterId, namespace } = props.ctx
  if (!props.modelValue || !clusterId || !namespace || row?.namespace !== namespace
      || !row.name || !row.uid?.trim()) return null
  const { name, kind, uid } = row
  if (kind !== 'deployment' && kind !== 'statefulset' && kind !== 'daemonset') return null
  return { name, params: { tenantId, clusterId, namespace, kind, uid } } as const
})
const loadedTarget = shallowRef<typeof target.value>(null)
const hasTarget = computed(() => loadedTarget.value != null && loadedTarget.value === target.value
  && !submitting.value && revisions.value.some(r => !r.current && r.revision === selected.value))

watch(target, async (request) => {
  rejection.value = ''
  submitting.value = false
  loading.value = request != null
  loadedTarget.value = null
  revisions.value = []
  selected.value = null
  if (!request) return
  try {
    const history = await workloadApi.revisions(request.name, request.params)
    // 较早请求的结果不能替换新对象的版本，也不能解除新请求的加载状态。
    if (target.value !== request) return
    revisions.value = history
    loadedTarget.value = request
    selected.value = history.find(r => !r.current)?.revision ?? null
  } catch {
    /* 拦截器已提示 */
  } finally {
    if (target.value === request) loading.value = false
  }
}, { immediate: true })

async function submit(): Promise<void> {
  const request = loadedTarget.value
  const revision = selected.value
  if (!request || revision == null || !hasTarget.value) return
  rejection.value = ''
  submitting.value = true
  try {
    // 使用加载这份历史时的身份和版本，提交期间不再从当前行重新拼装参数。
    await workloadApi.rollback(request.name, { ...request.params, revision })
    if (target.value !== request) return
    ElMessage.success(`已回滚到版本 ${revision}，工作负载将滚动更新`)
    visible.value = false
    emit('done')
  } catch (e) {
    if (target.value === request) rejection.value = admissionError(e)
  } finally {
    if (target.value === request) submitting.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="`回滚 · ${row?.kind ?? ''} / ${row?.name ?? ''}`" width="1080px">
    <div v-loading="loading">
      <EmptyState
        v-if="!target"
        title="无法确认目标工作负载"
        description="请刷新工作负载列表后重新选择。"
      />
      <EmptyState
        v-else-if="!loading && revisions.length === 0"
        title="没有可回滚的历史版本"
        description="仅展示属于当前工作负载且版本号唯一的历史记录。"
      />
      <template v-else>
        <div class="hint">
          回滚会把所选版本的 pod template <b>覆盖</b>到当前工作负载上，触发一次滚动更新，
          并产生一个新版本号（旧版本号不会被复用）。
        </div>
        <el-table :data="revisions" size="small" max-height="380">
          <el-table-column label="选择" width="70">
            <template #default="{ row: r }">
              <el-radio v-model="selected" :value="r.revision" :disabled="r.current || submitting"><span /></el-radio>
            </template>
          </el-table-column>
          <el-table-column label="版本" width="90">
            <template #default="{ row: r }">
              <code class="res-name">{{ r.revision }}</code>
              <el-tag v-if="r.current" type="success" size="small" effect="plain" class="cur-tag">当前</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="镜像" min-width="240">
            <template #default="{ row: r }">
              <div v-for="(img, i) in r.images ?? []" :key="i" class="img-line">{{ img }}</div>
              <span v-if="!(r.images ?? []).length" class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="变更说明" min-width="175">
            <template #default="{ row: r }">
              <span v-if="r.changeCause">{{ r.changeCause }}</span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" width="160">
            <template #default="{ row: r }">
              <div>{{ fmtDate(r.createdAt) }}</div>
              <div class="muted">{{ fmtAge(r.createdAt) }}</div>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </div>
    <AdmissionFailure v-if="rejection" :scope="ctx" :message="rejection" :context="'回滚 · ' + row?.name" />
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="submitting" :disabled="!hasTarget" @click="submit">
        回滚到所选版本
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  margin-bottom: 10px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--panel-hover);
  border: 1px solid var(--border);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-2);
}
.res-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  color: var(--text-1);
}
.cur-tag {
  margin-left: 6px;
}
.img-line {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12.5px;
  line-height: 1.5;
  word-break: break-all;
}
.muted {
  color: var(--text-3);
}
</style>

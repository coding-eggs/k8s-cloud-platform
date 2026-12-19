<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { gpuMode as modes, gpuState as states } from '@/api/namespaceGpu'
import { gpuLimitError } from '@/utils/gpuQuota'
import { gpuQuotaApi, type GpuQuotaRow, type GpuQuotaView } from '@/api/gpuQuota'

const props = defineProps<{ clusterId: string; namespace: string }>()
const view = ref<GpuQuotaView | null>(null)
const busy = ref(false)
const error = ref('')
const editing = ref('')
const limit = ref<number>()
const limitError = computed(() => gpuLimitError(limit.value, view.value?.rows.find(row => row.specId === editing.value)?.allocatable))
let generation = 0

async function load() {
  const ticket = ++generation
  busy.value = true
  error.value = ''
  editing.value = ''
  try {
    const result = await gpuQuotaApi.get({ clusterId: props.clusterId, namespace: props.namespace })
    if (ticket === generation) view.value = result
  } catch (e) {
    if (ticket === generation) {
      view.value = null
      error.value = e instanceof Error ? e.message : '无法读取 GPU 配额'
    }
  } finally {
    if (ticket === generation) busy.value = false
  }
}

type Change = { kind: 'limit'; specId: string; value: number } | { kind: 'revoke'; specId: string }
async function change(action: Change) {
  const current = view.value
  if (!current?.namespaceUid || busy.value) return
  const ticket = generation
  const version = { clusterId: props.clusterId, namespace: props.namespace, namespaceUid: current.namespaceUid, revision: current.revision }
  if (action.kind !== 'limit') {
    const [title, message, confirmButtonText] = ['撤销 GPU 配额', `撤销 ${version.namespace} 对 ${action.specId} 的配额后，新建 Pod 将无法申请此规格的 GPU。`, '撤销配额']
    try {
      await ElMessageBox.confirm(message, title, { confirmButtonText, cancelButtonText: '取消', type: 'warning' })
    } catch { return }
  }
  if (ticket !== generation || view.value !== current || busy.value) return
  busy.value = true
  try {
    const result = await gpuQuotaApi.apply({ ...version,
        limits: action.kind === 'limit' ? { [action.specId]: action.value } : {},
        revoke: action.kind === 'revoke' ? [action.specId] : [] })
    if (ticket === generation) { view.value = result; editing.value = ''; error.value = '' }
  } catch (e) {
    if (ticket !== generation) return
    const reason = e instanceof Error ? e.message : 'GPU 配额操作失败'
    await load()
    if (generation === ticket + 1) error.value = reason
  } finally {
    if (ticket === generation) busy.value = false
  }
}

function edit(row: GpuQuotaRow) {
  editing.value = row.specId
  limit.value = row.hard ?? undefined
}
function save() {
  if (!limitError.value && editing.value && limit.value != null)
    void change({ kind: 'limit', specId: editing.value, value: limit.value })
}
watch(() => [props.clusterId, props.namespace], () => { view.value = null; void load() }, { immediate: true })
onBeforeUnmount(() => { generation++ })
defineExpose({ refresh: load })
</script>

<template>
  <section v-loading="busy" class="gpu-quota" aria-label="GPU 配额（按规格）">
    <div class="head">
      <h3>GPU 配额（按规格）</h3>
      <el-tag v-if="view" size="small" :type="view.state === 'EFFECTIVE' ? 'success' : view.state === 'ERROR' ? 'danger' : 'info'">
        {{ states[view.state] ?? view.state }}
      </el-tag>
      <div class="actions">
        <el-button size="small" :disabled="busy" @click="load">刷新</el-button>
      </div>
    </div>
    <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
    <template v-if="view">
      <p class="hint">每种规格的配额上限不能超过集群可分配总量。多个命名空间可共享同一批卡，设置配额不会预留显卡。</p>
      <span v-if="view.message">{{ view.message }}</span>
      <el-table :data="view.rows" row-key="specId" size="small" empty-text="暂无可识别的整卡规格">
        <el-table-column label="GPU 规格 / Kubernetes 资源名" min-width="200">
          <template #default="{ row }">
            <div>{{ row.specId }}</div><code class="resource">{{ row.resourceKey ?? '—' }}</code>
          </template>
        </el-table-column>
        <el-table-column label="规格状态" min-width="180">
          <template #default="{ row }: { row: GpuQuotaRow }">{{ modes[row.mode] ?? row.mode }}</template>
        </el-table-column>
        <el-table-column label="集群可分配（张）" min-width="125">
          <template #default="{ row }">{{ row.allocatable ?? '未知' }}</template>
        </el-table-column>
        <el-table-column label="已用（张）" min-width="85">
          <template #default="{ row }">{{ row.used ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="上限（张）" min-width="145">
          <template #default="{ row }">
            <el-input-number v-if="editing === row.specId" v-model="limit" :min="0" :step="1"
              size="small" controls-position="right" aria-label="GPU 配额上限（张）" @keyup.enter="save" />
            <span v-else>{{ row.hard ?? '未设置' }}</span>
            <div v-if="editing === row.specId && limit != null && limitError" class="quota-error" role="alert">{{ limitError }}</div>
            <div v-else-if="editing !== row.specId && row.allocatable != null && row.hard > row.allocatable" class="quota-warning">
              已超过当前可分配总量，原配额保留
            </div>
          </template>
        </el-table-column>
        <el-table-column label="剩余配额（张）" min-width="108">
          <template #default="{ row }">{{ row.remaining ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" min-width="126">
          <template #default="{ row }">
            <template v-if="editing === row.specId">
              <el-button link type="primary" :disabled="!!limitError || busy" @click="save">保存</el-button>
              <el-button link :disabled="busy" @click="editing = ''">取消</el-button>
            </template>
            <template v-else>
              <el-button v-if="row.mode === 'CLASS_MISSING' && row.hard != null" link type="primary"
                :disabled="busy || !view.namespaceUid"
                @click="change({ kind: 'limit', specId: row.specId, value: row.hard })">修复 DeviceClass</el-button>
              <el-button v-if="row.mode === 'DRA'" link type="primary"
                :disabled="busy || !view.namespaceUid" @click="edit(row)">{{ row.hard == null ? '设置配额' : '编辑' }}</el-button>
              <el-button v-if="row.hard != null" link type="danger" :disabled="busy || !view.namespaceUid"
                @click="change({ kind: 'revoke', specId: row.specId })">撤销配额</el-button>
              <span v-if="row.mode === 'UNAVAILABLE' && row.hard == null" class="hint">只读</span>
            </template>
          </template>
        </el-table-column>
      </el-table>
    </template>
  </section>
</template>

<style scoped>
.gpu-quota { margin-top: 24px; padding-top: 16px; border-top: 1px solid var(--border); }
.head, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.head { margin-bottom: 10px; }
.head h3 { font-size: 14px; color: var(--text-1); margin: 0; }
.actions { margin-left: auto; }
.actions :deep(.el-button + .el-button) { margin-left: 0; }
.hint, .resource { font-size: 12px; color: var(--text-2); }
.quota-error { color: var(--el-color-danger); }
.quota-warning { color: var(--el-color-warning); }
.resource { overflow-wrap: anywhere; }
</style>

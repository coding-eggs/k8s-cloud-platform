<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { gpuMode as modes, gpuState as states } from '@/api/namespaceGpu'
import { gpuAllocationReason, gpuLimitError } from '@/utils/gpuQuota'
import { gpuQuotaApi, type GpuQuotaRow, type GpuQuotaView } from '@/api/gpuQuota'

const props = defineProps<{ clusterId: string; namespace: string; embedded?: boolean }>()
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

function specLabel(row: GpuQuotaRow) {
  if (!row.product) return row.specId
  return row.nominalGb == null ? row.product : `${row.product} · ${row.nominalGb} GB`
}

type Change = { kind: 'limit'; specId: string; value: number } | { kind: 'revoke'; specId: string; label: string }
async function change(action: Change) {
  const current = view.value
  if (!current?.namespaceUid || busy.value) return
  if (action.kind === 'limit') {
    const row = current.rows.find(r => r.specId === action.specId)
    const repair = row?.mode === 'CLASS_MISSING' && row.hard === action.value
    if (!row || (!repair && (gpuAllocationReason(row) || gpuLimitError(action.value, row.allocatable)))) return
  }
  const ticket = generation
  const version = { clusterId: props.clusterId, namespace: props.namespace, namespaceUid: current.namespaceUid, revision: current.revision }
  if (action.kind !== 'limit') {
    const [title, message, confirmButtonText] = ['撤销 GPU 配额', `撤销 ${version.namespace} 对 ${action.label} 的配额后，新建 Pod 将无法申请此规格的 GPU。`, '撤销配额']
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
  <el-card v-loading="busy" class="gpu-quota" :class="{ embedded }" shadow="never" aria-label="GPU 配额（按规格）">
    <template #header>
      <div class="head">
        <h3>GPU 配额（按规格）</h3>
        <el-tag v-if="view" size="small" :type="view.state === 'EFFECTIVE' ? 'success' : view.state === 'ERROR' ? 'danger' : 'info'">
          {{ states[view.state] ?? view.state }}
        </el-tag>
        <el-button size="small" :disabled="busy" @click="load">刷新</el-button>
      </div>
    </template>
    <el-alert v-if="error" class="load-error" type="error" :title="error" :closable="false" show-icon />
    <template v-if="view">
      <div class="quota-notes">
        <p class="hint">每种规格的配额上限不能超过集群可分配总量。多个命名空间可共享同一批卡，设置配额不会预留显卡。</p>
        <p v-if="view.message">{{ view.message }}</p>
      </div>
      <el-table :data="view.rows" row-key="specId" stripe size="small" empty-text="未发现可分配的 GPU 整卡规格，请检查节点和 DRA 驱动是否已上报设备。">
        <el-table-column label="GPU 型号 / 单卡显存" min-width="230">
          <template #default="{ row }: { row: GpuQuotaRow }">
            <el-tooltip placement="top-start" :show-after="200" :trigger="['hover', 'focus']">
              <template #content>
                <div class="spec-details">
                  <div>DeviceClass 名称 <code>{{ row.specId }}</code></div>
                  <div>Pod 资源名 <code>{{ row.resourceKey ?? '—' }}</code></div>
                </div>
              </template>
              <span class="spec-name" tabindex="0">{{ specLabel(row) }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="规格状态" min-width="180">
          <template #default="{ row }: { row: GpuQuotaRow }">
            {{ modes[row.mode] ?? row.mode }}
            <div v-if="row.mode === 'DRA' && gpuAllocationReason(row)" class="quota-warning">{{ gpuAllocationReason(row) }}</div>
          </template>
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
            <span v-else>{{ row.hard === 0 ? '0（已停用）' : row.hard ?? '未设置' }}</span>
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
                :disabled="busy || !view.namespaceUid || !!gpuAllocationReason(row)" @click="edit(row)">{{ row.hard == null ? '设置配额' : '编辑' }}</el-button>
              <el-button v-if="row.hard > 0" link type="danger" :disabled="busy || !view.namespaceUid"
                @click="change({ kind: 'revoke', specId: row.specId, label: specLabel(row) })">撤销配额</el-button>
              <span v-if="row.mode === 'UNAVAILABLE' && row.hard == null" class="hint">只读</span>
            </template>
          </template>
        </el-table-column>
      </el-table>
    </template>
  </el-card>
</template>

<style scoped>
.gpu-quota { min-width: 0; }
.head { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; min-height: 32px; }
.head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--text-1); }
.head .el-button { margin-left: auto; }
/* 详情页已有外层面板，标题和表格与同页的普通配额对齐。 */
.gpu-quota.embedded { margin-top: 16px; border: 0; border-radius: 0; background: transparent; }
.embedded :deep(.el-card__header) { padding: 0 0 10px; border: 0; }
.embedded :deep(.el-card__body) { padding: 0; }
.embedded .head { min-height: 0; }
.embedded h3 { font-size: 13px; font-weight: 700; letter-spacing: .04em; color: var(--text-2); }
.load-error + .quota-notes { margin-top: 10px; }
.quota-notes { display: grid; gap: 4px; margin-bottom: 12px; }
.quota-notes p { margin: 0; line-height: 1.6; }
.spec-name { color: var(--text-1); overflow-wrap: anywhere; cursor: help; }
.spec-details { display: grid; gap: 4px; max-width: min(560px, 80vw); overflow-wrap: anywhere; }
.hint { font-size: 12px; color: var(--text-3); }
.quota-error { color: var(--el-color-danger); }
.quota-warning { color: var(--el-color-warning); }
</style>

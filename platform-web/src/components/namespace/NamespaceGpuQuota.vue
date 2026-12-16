<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { gpuQuotaApi, type GpuQuotaRow, type GpuQuotaView } from '@/api/gpuQuota'

const props = defineProps<{ clusterId: string; namespace: string }>()
const view = ref<GpuQuotaView | null>(null)
const busy = ref(false)
const error = ref('')
const editing = ref('')
const limit = ref<number>()
const validLimit = computed(() => Number.isSafeInteger(limit.value) && limit.value! >= 0)
const states = { UNMANAGED: '尚未管理', PENDING: '等待生效', EFFECTIVE: '已生效', ERROR: '执行异常' }
const modes = { NATIVE_KEY: '独立资源键', ADMISSION: '通用键分规格准入', TOTAL_ONLY: '仅支持总量配额', UNAVAILABLE: '节点映射待核对' }
const registered = computed(() => !!(view.value?.admissionInstalled || view.value?.admissionReady))
// 即使服务端意外传入完整 URL，也只展示 HTTPS 源，避免暴露回调路径。
const gateway = computed(() => {
  const value = view.value?.admissionGateway
  if (!value) return ''
  try {
    const url = new URL(value)
    return url.protocol === 'https:' ? url.origin : ''
  } catch { return '' }
})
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

type Change = { kind: 'enable' } | { kind: 'disable' } | { kind: 'limit'; specId: string; value: number } | { kind: 'revoke'; specId: string }
async function change(action: Change) {
  const current = view.value
  if (!current?.namespaceUid || busy.value) return
  const ticket = generation
  const version = { clusterId: props.clusterId, namespace: props.namespace, namespaceUid: current.namespaceUid, revision: current.revision }
  if (action.kind !== 'limit') {
    const retry = registered.value
    const [title, message, confirmButtonText] = action.kind === 'revoke'
      ? ['撤销规格授权', `撤销 ${version.namespace} 对 ${action.specId} 的授权后，该规格的新 Pod 将被拒绝。`, '撤销授权']
      : action.kind === 'disable'
        ? ['停用 GPU 准入', `请先撤销命名空间 ${version.namespace} 中依赖准入的分规格额度。停用后将注销该命名空间的 Webhook。该集群最后一个命名空间停用时将移除该集群的回调路由和来源。所有集群停用后删除共享白名单，保留应用的 HTTPS 入口。`, '确认停用']
        : [retry ? '重新核验 GPU 准入' : '启用 GPU 准入',
          `平台将为命名空间 ${version.namespace} 注册准入并执行回调探针验证。请先在管理集群的 k8s-server 应用中发布「网关 HTTPS」。所有集群共用该端口，Calico 仅允许已启用集群的控制面地址访问，端口上的其他外部请求也会被拦截。启用后，未授权规格的新 Pod 和回调不可用时的受管 GPU 请求都会被拒绝。`,
          retry ? '重试核验' : '启用并核验']
    try {
      await ElMessageBox.confirm(message, title, { confirmButtonText, cancelButtonText: '取消', type: 'warning' })
    } catch { return }
  }
  if (ticket !== generation || view.value !== current || busy.value) return
  busy.value = true
  try {
    const result = action.kind === 'enable' || action.kind === 'disable' ? await gpuQuotaApi[action.kind](version)
      : await gpuQuotaApi.apply({ ...version,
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
  if (validLimit.value && editing.value && limit.value != null)
    void change({ kind: 'limit', specId: editing.value, value: limit.value })
}
watch(() => [props.clusterId, props.namespace], () => { view.value = null; void load() }, { immediate: true })
onBeforeUnmount(() => { generation++ })
defineExpose({ refresh: load })
</script>

<template>
  <section v-loading="busy" class="gpu-quota" aria-label="GPU 分规格配额">
    <div class="head">
      <h3>GPU 分规格配额</h3>
      <el-tag v-if="view" size="small" :type="view.state === 'EFFECTIVE' ? 'success' : view.state === 'ERROR' ? 'danger' : 'info'">
        {{ states[view.state] ?? view.state }}
      </el-tag>
      <div class="actions">
        <el-button v-if="view && !view.admissionReady" size="small" :disabled="busy || !view.namespaceUid"
          @click="change({ kind: 'enable' })">{{ registered ? '重试核验' : '启用 GPU 准入' }}</el-button>
        <el-button v-if="view && registered" type="danger" plain size="small" :disabled="busy || !view.namespaceUid"
          @click="change({ kind: 'disable' })">停用 GPU 准入</el-button>
        <el-button size="small" :disabled="busy" @click="load">刷新</el-button>
      </div>
    </div>
    <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
    <template v-if="view">
      <div class="admission hint">
        <span>通用键准入 · {{ view.admissionReady ? '已验证' : registered ? '已注册，未验证' : '未启用' }}</span>
        <span v-if="gateway">回调网关 <code>{{ gateway }}</code></span>
        <span v-if="view.admissionPolicy">来源策略 <code>{{ view.admissionPolicy }}</code></span>
        <span v-if="view.message">{{ view.message }}</span>
      </div>
      <el-alert v-if="registered && gateway && !view.admissionReady" type="warning" :closable="false" show-icon
        title="回调尚未通过核验。请检查原应用的网关 HTTPS 和回调连通性。平台会定期识别端口变化并重试，恢复前受管请求可能被拒绝。" />
      <el-table :data="view.rows" row-key="specId" size="small" empty-text="暂无可识别的整卡规格">
        <el-table-column label="GPU 规格 / 资源键" min-width="200">
          <template #default="{ row }">
            <div>{{ row.specId }}</div><code class="resource">{{ row.resourceKey ?? '—' }}</code>
          </template>
        </el-table-column>
        <el-table-column label="执行方式" min-width="140">
          <template #default="{ row }: { row: GpuQuotaRow }">{{ modes[row.mode] ?? row.mode }}</template>
        </el-table-column>
        <el-table-column label="已用（张）" min-width="85">
          <template #default="{ row }">{{ row.used ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="上限（张）" min-width="145">
          <template #default="{ row }">
            <el-input-number v-if="editing === row.specId" v-model="limit" :min="0" :step="1"
              size="small" controls-position="right" aria-label="GPU 配额上限（张）" @keyup.enter="save" />
            <span v-else>{{ row.hard ?? '未授权' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="剩余额度（张）" min-width="108">
          <template #default="{ row }">{{ row.remaining ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" min-width="126">
          <template #default="{ row }">
            <template v-if="editing === row.specId">
              <el-button link type="primary" :disabled="!validLimit || busy" @click="save">保存</el-button>
              <el-button link :disabled="busy" @click="editing = ''">取消</el-button>
            </template>
            <template v-else>
              <el-button v-if="row.mode === 'NATIVE_KEY' || row.mode === 'ADMISSION'" link type="primary"
                :disabled="busy || !view.namespaceUid" @click="edit(row)">{{ row.hard == null ? '设置额度' : '编辑' }}</el-button>
              <el-button v-if="row.hard != null" link type="danger" :disabled="busy || !view.namespaceUid"
                @click="change({ kind: 'revoke', specId: row.specId })">撤销授权</el-button>
              <span v-if="(row.mode === 'TOTAL_ONLY' || row.mode === 'UNAVAILABLE') && row.hard == null" class="hint">只读</span>
            </template>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="Object.keys(view.totalLimits).length" class="legacy">
        <strong>通用键总卡数上限</strong>
        <span v-for="(total, quotaName) in view.totalLimits" :key="quotaName"><code>{{ quotaName }}</code> · {{ total }} 张</span>
      </div>
    </template>
  </section>
</template>

<style scoped>
.gpu-quota { margin-top: 24px; padding-top: 16px; border-top: 1px solid var(--border); }
.admission { margin: 12px 0; overflow-wrap: anywhere; }
.head, .actions, .legacy, .admission { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.head { margin-bottom: 10px; }
.head h3 { font-size: 14px; color: var(--text-1); margin: 0; }
.actions { margin-left: auto; }
.actions :deep(.el-button + .el-button) { margin-left: 0; }
.hint, .resource { font-size: 12px; color: var(--text-2); }
.resource { overflow-wrap: anywhere; }
.legacy { margin-top: 12px; column-gap: 16px; color: var(--text-2); font-size: 13px; }
</style>

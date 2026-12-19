<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { nodeApi } from '@/api'
import type { DeviceClassCheck } from '@/types'

const props = defineProps<{ clusterId: string; specId: string }>()
const emit = defineEmits<{ close: []; deleted: [] }>()
const result = ref<DeviceClassCheck>()
const checking = ref(false)
const deleting = ref(false)
const failure = ref('')
const allowed = computed(() => !!result.value?.uid && !!result.value.resourceVersion
  && result.value.errors?.length === 0 && result.value.dependencies?.length === 0)
let revision = 0
async function check() {
  const seq = ++revision
  result.value = undefined
  failure.value = ''
  checking.value = true
  try {
    const data = await nodeApi.checkGpuDeviceClass(props.clusterId, props.specId)
    if (seq === revision) result.value = data
  } catch (e) {
    if (seq === revision) failure.value = e instanceof Error ? e.message : '检查失败，请刷新目录后重试。'
  } finally {
    if (seq === revision) checking.value = false
  }
}
watch(() => [props.clusterId, props.specId], check, { immediate: true })
onBeforeUnmount(() => { ++revision })

async function remove() {
  const snapshot = result.value
  if (deleting.value || !snapshot || !allowed.value) return
  const seq = revision
  try {
    await ElMessageBox.confirm('请确认此规格的显卡已永久移除。删除 ' + props.specId + ' 将影响整个集群，不会删除其他资源。',
      '确认删除 DeviceClass？', { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' })
  } catch { return }
  if (seq !== revision || deleting.value || snapshot !== result.value) return
  deleting.value = true
  try {
    await nodeApi.deleteGpuDeviceClass(props.clusterId, props.specId, snapshot.uid, snapshot.resourceVersion)
    if (seq !== revision) return
    ElMessage.success('已提交 DeviceClass 删除请求')
    emit('deleted')
  } catch (e) {
    if (seq !== revision) return
    result.value = undefined
    failure.value = e instanceof Error ? e.message : '删除失败，请重新检查依赖。'
  } finally {
    deleting.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="清理 DeviceClass" width="min(880px, 94vw)"
             :close-on-click-modal="false" :show-close="!deleting" :close-on-press-escape="!deleting"
             @update:model-value="emit('close')">
    <strong class="name">{{ specId }}</strong>
    <p>节点离线或驱动异常也会导致设备暂时消失。请先确认显卡已永久移除。</p>
    <p v-if="checking" role="status">正在检查设备、配额、工作负载和设备申领…</p>
    <el-alert v-else-if="failure" type="error" :title="failure" :closable="false" />
    <template v-else-if="result">
      <el-alert v-if="allowed" type="success" title="未发现设备或资源引用。删除前将再次检查。" :closable="false" />
      <template v-else>
        <el-alert type="warning" :closable="false"
                  :title="result.errors.length ? '部分检查未完成，暂时无法删除。' : '仍有 ' + result.dependencies.length + ' 条引用，请先解除依赖。'" />
        <p v-for="error in result.errors" :key="error">{{ error }}</p>
        <el-table v-if="result.dependencies.length" :data="result.dependencies" max-height="320" size="small">
          <el-table-column label="资源类型" prop="kind" min-width="150" />
          <el-table-column label="命名空间" min-width="110">
            <template #default="{ row }">
              <router-link v-if="row.namespace" :to="{ name: 'namespace-detail', query: { clusterId, name: row.namespace,
                tab: row.kind === 'ResourceQuota' ? 'quota' : 'overview' } }">{{ row.namespace }}</router-link>
              <span v-else>集群级</span>
            </template>
          </el-table-column>
          <el-table-column label="资源名称" min-width="160">
            <template #default="{ row }">
              <router-link v-if="row.kind === 'Pod' && row.node" :to="{ name: 'node-pod-detail',
                params: { clusterId, nodeName: row.node, namespace: row.namespace, podName: row.name } }">{{ row.name }}</router-link>
              <span v-else>{{ row.name }}</span>
              <div v-if="row.kind === 'ResourceSlice' && row.node">
                <router-link :to="{ name: 'node-detail', query: { clusterId, name: row.node } }">{{ row.node }}</router-link>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="阻止删除的原因" prop="reason" min-width="175" />
        </el-table>
        <p v-if="result.dependencies.some(item => item.kind === 'ResourceQuota')">
          配额上限为 0 仍会限制该规格的使用。如果仍需要此限制，请保留 DeviceClass。清理不会修改任何配额。
        </p>
      </template>
    </template>
    <template #footer>
      <el-button :disabled="deleting" @click="emit('close')">关闭</el-button>
      <el-button :loading="checking" :disabled="deleting" @click="check">重新检查</el-button>
      <el-button type="danger" :disabled="!allowed" :loading="deleting" @click="remove">删除 DeviceClass</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.name, a { overflow-wrap: anywhere; }
a { color: var(--el-color-primary); }
</style>

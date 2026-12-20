<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { nodeApi } from '@/api'
import GpuClassCleanup from './GpuClassCleanup.vue'
import YamlBlock from '@/components/YamlBlock.vue'
import type { DeviceClassState, GpuDeviceClassDetail, GpuSpec } from '@/types'

const props = defineProps<{ clusterId: string; specs: GpuSpec[] }>()
const emit = defineEmits<{ refresh: [] }>()
const cleanupId = ref('')
const states = {
  SUPPLY_UNKNOWN: { label: '设备状态未知', type: 'warning', tip: '未能完整读取设备上报，暂时无法清理。请检查 ResourceSlice 读取权限后刷新。' },
  NO_DEVICES: { label: '暂无对应设备', type: 'warning', tip: '暂未检测到此规格的 GPU。请先排除节点离线或驱动异常，永久移除显卡后再清理。' },
  READY: { label: '正常', type: 'success', tip: '此 DeviceClass 由平台管理，GPU 匹配条件正确。' },
  CLASS_MISSING: { label: '未创建', type: 'warning', tip: '首次验收或设置配额时会自动创建。现在也可手动创建，不影响已有配额。' },
  CLASS_CONFLICT: { label: '冲突', type: 'danger', tip: '同名 DeviceClass 由其他系统管理、配置不同或正在删除。请在详情中对比两份 YAML，平台不会覆盖已有配置。' },
  CLASS_UNKNOWN: { label: '未知', type: 'info', tip: '无法读取 DeviceClass，请检查集群连接和读取权限。' },
} as const
function state(row: GpuSpec): DeviceClassState {
  return row.deviceClass?.state ?? 'CLASS_UNKNOWN'
}
function namespaces(row: GpuSpec) {
  return [...new Set([...(row.deviceClass?.quotas ?? []), ...(row.bindings ?? [])].map(item => item.namespace))].sort()
}
function namespaceLabel(row: GpuSpec) {
  const partial = !row.deviceClass?.quotasKnown || !row.bindings
  const names = namespaces(row)
  if (!names.length) return partial ? '未知' : '暂无'
  return names.join('、') + (partial ? '（部分）' : '')
}

const visible = ref(false)
const id = ref('')
const current = computed(() => props.specs.find(row => row.id === id.value))
const tab = ref<'detail' | 'actual' | 'expected'>('detail')
const detail = ref<GpuDeviceClassDetail>()
const fetching = ref(false)
const failure = ref('')
const busy = ref('')
const live = computed(() => states[detail.value?.state ?? (current.value ? state(current.value) : 'CLASS_UNKNOWN')])
let revision = 0
let disposed = false
onBeforeUnmount(() => { disposed = true; revision++ })
watch(() => props.specs, rows => {
  if (!rows.some(row => row.id === cleanupId.value && state(row) === 'NO_DEVICES')) cleanupId.value = ''
})
function deleted() {
  cleanupId.value = ''
  visible.value = false
  emit('refresh')
}
function model(row: GpuSpec) {
  return row.product && row.nominalGb ? row.product + ' · ' + row.nominalGb + ' GB' : '无法识别规格'
}
watch(current, row => { if (!row) visible.value = false })

async function open(row: GpuSpec, yaml = false) {
  const request = ++revision
  id.value = row.id
  tab.value = yaml ? 'actual' : 'detail'
  detail.value = undefined
  failure.value = ''
  visible.value = true
  fetching.value = true
  try {
    const data = await nodeApi.gpuDeviceClass(props.clusterId, row.id)
    if (request !== revision) return
    detail.value = data
    if (!data.actualYaml && tab.value === 'actual') tab.value = 'expected'
  } catch (e) {
    if (request === revision) failure.value = e instanceof Error ? e.message : '读取 DeviceClass 失败'
  } finally {
    if (request === revision) fetching.value = false
  }
}

async function repair(row: GpuSpec) {
  if (busy.value) return
  const cluster = props.clusterId
  try {
    await ElMessageBox.confirm('将根据节点上报的 GPU 信息，在此集群创建 DeviceClass ' + row.id + '。已有的 DeviceClass 和命名空间配额不会改变。',
      '修复 DeviceClass', { type: 'warning', confirmButtonText: '确认创建', cancelButtonText: '取消' })
  } catch { return }
  if (disposed || cluster !== props.clusterId || !props.specs.some(spec => spec.id === row.id)) return
  busy.value = row.id
  try {
    await nodeApi.repairGpuDeviceClass(cluster, row.id)
    if (!disposed) ElMessage.success('已确认 DeviceClass 存在且配置正确')
  } catch {
    // 请求拦截器显示冲突或权限错误。刷新列表，避免继续按旧状态操作。
  } finally {
    busy.value = ''
    if (!disposed) {
      emit('refresh')
      if (visible.value && id.value === row.id) void open(row)
    }
  }
}
</script>

<template>
  <section class="gpu-catalog">
    <h3>整卡规格目录</h3>
    <GpuClassCleanup v-if="cleanupId" :key="cleanupId" :cluster-id="clusterId" :spec-id="cleanupId"
                     @close="cleanupId = ''" @deleted="deleted" />
    <el-table :data="specs" row-key="id" stripe>
      <el-table-column label="GPU 型号 / 单卡显存" min-width="200">
        <template #default="{ row }">{{ model(row) }}</template>
      </el-table-column>
      <el-table-column label="DeviceClass" min-width="230" show-overflow-tooltip>
        <template #default="{ row }">
          <el-button link type="primary" class="class-name" @click="open(row)">{{ row.id }}</el-button>
        </template>
      </el-table-column>
      <el-table-column label="DeviceClass 状态" width="148">
        <template #default="{ row }">
          <el-tooltip :content="states[state(row)].tip" placement="top">
            <el-tag size="small" :type="states[state(row)].type">{{ states[state(row)].label }}</el-tag>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="可分配 / 预计剩余" min-width="148">
        <template #default="{ row }">{{ row.allocatable ?? '—' }} / {{ row.remaining ?? '—' }} 张</template>
      </el-table-column>
      <el-table-column label="提供此规格的节点" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.supply.map((s: GpuSpec['supply'][number]) => s.node).join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column label="关联命名空间" min-width="145" show-overflow-tooltip>
        <template #default="{ row }">{{ namespaceLabel(row) }}</template>
      </el-table-column>
      <el-table-column label="操作" fixed="right" width="178">
        <template #default="{ row }">
          <el-button link type="primary" @click="open(row)">详情</el-button>
          <el-button link type="primary" @click="open(row, true)">YAML</el-button>
          <el-button v-if="state(row) === 'NO_DEVICES'" link type="danger" :disabled="!!busy"
                     @click="cleanupId = row.id">清理</el-button>
          <el-button v-if="state(row) === 'CLASS_MISSING'" link type="primary" :disabled="!!busy"
                     :loading="busy === row.id" @click="repair(row)">修复</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-drawer v-model="visible" title="DeviceClass 详情" size="min(780px, 96vw)" destroy-on-close>
      <template v-if="current">
        <div class="title">
          <strong>{{ current.id }}</strong>
          <el-tag size="small" :type="live.type">{{ live.label }}</el-tag>
          <el-button v-if="detail?.state === 'NO_DEVICES' && state(current) === 'NO_DEVICES'" link type="danger"
                     @click="cleanupId = current.id">清理</el-button>
          <el-button v-if="detail?.state === 'CLASS_MISSING'" link type="primary" :loading="busy === current.id"
                     :disabled="!!busy" @click="repair(current)">修复</el-button>
        </div>
        <p class="tip">{{ model(current) }} · DRA 整卡</p>
        <el-alert v-if="failure" type="warning" :closable="false" :title="failure">
          <el-button link type="primary" @click="open(current, tab !== 'detail')">重试</el-button>
        </el-alert>
        <el-alert v-else-if="detail && detail.state !== 'READY'" :title="live.tip" type="warning" :closable="false" />
        <el-tabs v-model="tab" v-loading="fetching">
          <el-tab-pane label="详情" name="detail">
            <h4>提供此规格的节点</h4>
            <p v-if="!current.supply.length" class="tip">{{ state(current) === 'SUPPLY_UNKNOWN' ? '设备上报信息不完整。' : '暂无节点上报此规格。' }}</p>
            <div v-else class="nodes">
              <router-link v-for="item in current.supply" :key="item.node"
                           :to="{ path: '/nodes/detail', query: { clusterId, name: item.node } }">{{ item.node }}</router-link>
            </div>
            <h4>命名空间配额</h4>
            <p v-if="!current.deviceClass?.quotasKnown" class="tip">无法读取完整的 ResourceQuota 列表。</p>
            <el-table v-else :data="current.deviceClass.quotas" size="small" empty-text="暂无命名空间为此规格设置配额" max-height="240">
              <el-table-column prop="namespace" label="命名空间" min-width="120" />
              <el-table-column label="ResourceQuota" min-width="175" show-overflow-tooltip>
                <template #default="{ row }">{{ row.name }}{{ row.managed ? '（平台）' : '' }}</template>
              </el-table-column>
              <el-table-column label="已用 / 上限" min-width="100">
                <template #default="{ row }">{{ row.used ?? '—' }} / {{ row.hard ?? '—' }} 张</template>
              </el-table-column>
            </el-table>
            <h4>已调度并申请此规格的容器</h4>
            <p v-if="!current.bindings" class="tip">Pod 统计暂不可用。</p>
            <el-table v-else :data="current.bindings" size="small" empty-text="暂无已调度且仍在使用此规格的 Pod" max-height="240">
              <el-table-column prop="namespace" label="命名空间" min-width="115" />
              <el-table-column prop="pod" label="Pod" min-width="160" show-overflow-tooltip />
              <el-table-column prop="container" label="容器" min-width="110" show-overflow-tooltip />
              <el-table-column prop="node" label="节点" min-width="110" show-overflow-tooltip />
            </el-table>
            <template v-if="detail?.expression">
              <h4>平台配置的 GPU 匹配条件（CEL）</h4>
              <code>{{ detail.expression }}</code>
            </template>
          </el-tab-pane>
          <el-tab-pane label="集群中的 YAML" name="actual" :disabled="!detail?.actualYaml" lazy>
            <YamlBlock v-if="detail?.actualYaml" :yaml="detail.actualYaml" />
          </el-tab-pane>
          <el-tab-pane label="平台预期的 YAML" name="expected" :disabled="!detail?.expectedYaml" lazy>
            <YamlBlock v-if="detail?.expectedYaml" :yaml="detail.expectedYaml" />
          </el-tab-pane>
        </el-tabs>
      </template>
    </el-drawer>
  </section>
</template>

<style scoped>
.gpu-catalog { margin-top: 16px; }
h3 { margin: 0 0 8px; }
h4 { margin: 16px 0 8px; }
.title, .nodes { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 14px; overflow-wrap: anywhere; }
.class-name, .nodes a { white-space: normal; text-align: left; overflow-wrap: anywhere; }
.nodes a { color: var(--el-color-primary); }
.tip { color: var(--el-text-color-secondary); font-size: 13px; }
code { display: block; padding: 12px; border-radius: 6px; background: var(--el-fill-color-light); overflow-wrap: anywhere; }
</style>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import { calicoApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { usePermission } from '@/stores/permission'
import { useClusterCapability } from '@/composables/useClusterCapability'
import { useClusterListSelection } from '@/composables/useClusterListSelection'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { calicoPages, policyMode, readOnlyReason, ruleDirections } from '@/utils/calicoSecurity'
import { fmtDate } from '@/utils/format'
import type { CalicoSecurityResource, CalicoSecurityKind } from '@/types'

const props = defineProps<{ kind: CalicoSecurityKind }>()
const router = useRouter()
const perm = usePermission()
const page = computed(() => calicoPages[props.kind])
const policy = computed(() => props.kind === 'globalNetworkPolicy')
const canEdit = computed(() => perm.has(pageCodes.ops[props.kind].edit) && perm.has(apiCodes.clusterManage))
const { clusters, clusterId } = useClusterListSelection()
const cap = useClusterCapability(clusterId)
const supported = computed(() => cap.hasCalico.value || cap.hasCalicoCrd.value)
const items = ref<CalicoSecurityResource[]>([])
const keyword = ref('')
const loading = ref(false)
const error = ref(false)
const deleting = ref('')
const canCreate = computed(() => canEdit.value && !!clusterId.value && supported.value && !loading.value)
const filtered = computed(() => {
  const find = keyword.value.trim().toLowerCase()
  return !find ? items.value : items.value.filter(({ name, spec, labels }) => [
    name, spec.selector, spec.node, spec.interfaceName, spec.expectedIPs?.join(' '), JSON.stringify(labels),
  ].join(' ').toLowerCase().includes(find))
})

let request = 0
async function load() {
  const seq = ++request
  const id = clusterId.value
  error.value = false
  loading.value = !!id
  if (!id) return
  try {
    const result = await calicoApi[props.kind].list({ clusterId: id })
    if (request === seq) items.value = result ?? []
  } catch {
    if (request === seq) {
      items.value = []
      error.value = true
    }
  } finally {
    if (request === seq) loading.value = false
  }
}

watch([clusterId, () => props.kind], () => {
  items.value = []
  keyword.value = ''
  void load()
}, { immediate: true })

function open(target: 'editor' | 'detail', name?: string) {
  void router.push({ path: page.value.path + '/' + target, query: { clusterId: clusterId.value, name } })
}
usePaletteAction({ create: { run: () => open('editor'), ready: () => canCreate.value } })

async function remove(row: CalicoSecurityResource) {
  const id = clusterId.value
  const kind = props.kind
  if (!id || deleting.value || !canEdit.value || readOnlyReason(row) || !row.resourceVersion) return
  const cluster = clusters.value.find(c => c.clusterId === id)?.clusterName || id
  const impact = policy.value
    ? '该策略将停止匹配「' + (row.spec.selector || 'all()') + '」，访问权限可能立即变化。'
    : '节点「' + row.spec.node + '」将失去此端点提供的策略保护。'
  deleting.value = row.name
  try {
    await ElMessageBox.confirm('确认从集群「' + cluster + '」删除「' + row.name + '」？' + impact,
      '删除' + page.value.name, { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' })
    if (id !== clusterId.value || kind !== props.kind) return
    await calicoApi[kind].delete(row.name, id, row.resourceVersion)
    ElMessage.success('已删除')
    await load()
  } catch { /* 对话框取消或拦截器已提示 */ } finally { deleting.value = '' }
}
</script>

<template>
  <div>
    <PageHeader :title="page.name" :description="'Calico ' + page.kind + '（集群级）'">
      <el-input v-model="keyword" :prefix-icon="Search" :placeholder="policy ? '搜索名称、选择器或标签' : '搜索名称、节点、IP 或标签'"
                clearable style="width: 235px" />
      <el-select v-model="clusterId" placeholder="选择集群" style="width: 210px">
        <el-option v-for="c in clusters" :key="c.clusterId" :label="c.clusterName" :value="c.clusterId" :disabled="c.enabled !== 1" />
      </el-select>
      <el-button :icon="Refresh" aria-label="刷新列表" circle :loading="loading" @click="load" />
      <el-button v-if="canEdit" type="primary" :icon="Plus" :disabled="!canCreate" @click="open('editor')">创建{{ page.name }}</el-button>
    </PageHeader>

    <div v-if="clusterId && !cap.loading.value && !supported" class="cap-banner">
      未探测到 Calico API，请确认集群已安装 Calico 并刷新能力。
      <el-button v-if="cap.canRefresh.value" size="small" @click="cap.refresh()">刷新能力</el-button>
    </div>
    <el-table v-loading="loading" :data="filtered" stripe :row-key="'name'">
      <el-table-column label="名称" min-width="220">
        <template #default="{ row }">
          <el-link v-if="perm.has(pageCodes.ops[kind].detail)" type="primary" @click="open('detail', row.name)">{{ row.name }}</el-link>
          <span v-else>{{ row.name }}</span>
          <div v-if="readOnlyReason(row)" class="muted">{{ readOnlyReason(row) }}</div>
        </template>
      </el-table-column>
      <template v-if="policy">
        <el-table-column label="层级 / 顺序" min-width="140">
          <template #default="{ row }">{{ row.spec.tier || 'default' }} / {{ row.spec.order ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="模式" width="135">
          <template #default="{ row }">
            <el-tag size="small" :type="row.spec.preDNAT ? 'warning' : 'info'">{{ policyMode(row.spec) }}</el-tag>
            <div v-if="row.spec.applyOnForward" class="muted">含转发流量</div>
          </template>
        </el-table-column>
        <el-table-column label="端点选择器" min-width="200" show-overflow-tooltip>
          <template #default="{ row }"><code>{{ row.spec.selector || 'all()' }}</code></template>
        </el-table-column>
        <el-table-column v-for="dir in (['Ingress', 'Egress'] as const)" :key="dir" :label="dir === 'Ingress' ? '入站' : '出站'" width="76">
          <template #default="{ row }">{{ ruleDirections(row.spec).includes(dir) ? (row.spec[dir.toLowerCase()]?.length ?? 0) : '—' }}</template>
        </el-table-column>
      </template>
      <template v-else>
        <el-table-column prop="spec.node" label="节点" min-width="155" show-overflow-tooltip />
        <el-table-column label="接口" min-width="125">
          <template #default="{ row }">{{ row.spec.interfaceName === '*' ? '所有接口 (*)' : row.spec.interfaceName || '按 IP 匹配' }}</template>
        </el-table-column>
        <el-table-column label="预期 IP" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.spec.expectedIPs?.join(', ') || '—' }}</template>
        </el-table-column>
        <el-table-column label="配置文件" min-width="175" show-overflow-tooltip>
          <template #default="{ row }">{{ row.spec.profiles?.join(', ') || '—' }}</template>
        </el-table-column>
      </template>
      <el-table-column label="创建时间" width="165">
        <template #default="{ row }">{{ fmtDate(row.creationTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="112" fixed="right">
        <template #default="{ row }">
          <template v-if="canEdit && !readOnlyReason(row)">
            <el-button link type="primary" @click="open('editor', row.name)">编辑</el-button>
            <el-button link type="danger" :loading="deleting === row.name" @click="remove(row)">删除</el-button>
          </template>
          <el-tag v-else size="small" type="info">只读</el-tag>
        </template>
      </el-table-column>
      <template #empty>
        <EmptyState v-if="!loading" :title="error ? '加载失败' : keyword ? '未找到匹配资源' : '暂无' + page.name"
                    :description="error ? '请核对集群权限和 Calico API 后重试。' : ''" />
      </template>
    </el-table>
  </div>
</template>

<style scoped>
.cap-banner { display: flex; align-items: center; gap: 12px; margin-bottom: 14px; color: var(--el-color-warning); font-size: 13px; }
.muted { font-size: 12px; color: var(--text-3); line-height: 1.6; }
</style>

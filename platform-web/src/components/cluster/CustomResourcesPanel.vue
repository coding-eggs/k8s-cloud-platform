<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Refresh, Search } from '@element-plus/icons-vue'
import { useClusterExtensions, type ClusterExtensions } from '@/composables/useClusterExtensions'
import { extensionComponents, extensionOperators, releaseKey, controllerHint } from '@/utils/extensionRelations'
import { clusterApi } from '@/api'
import type { ClusterCrd, CrdInstance, CrdInstancePage, K8sComponentStatus } from '@/types'
import { fmtDate } from '@/utils/format'
import { webhookCategory, webhookStatuses } from '@/utils/webhookStatus'
import EmptyState from '@/components/EmptyState.vue'
import YamlBlock from '@/components/YamlBlock.vue'

const props = defineProps<{
  clusterId: string
  components: K8sComponentStatus[]
  inventory?: ClusterExtensions
}>()
const emit = defineEmits<{ related: [row: ClusterCrd] }>()
const inventory = props.inventory ?? useClusterExtensions(() => props.clusterId)
const { items: definitions, loading, failed } = inventory.crds
const states = { ESTABLISHED: '已建立', PENDING: '待建立', TERMINATING: '删除中', CONFLICT: '名称冲突' }
const search = ref('')
const scope = ref('')
const issuesOnly = ref(false)
const current = ref(1)
const pageSize = 20
function describe(item: ClusterCrd) {
  const release = releaseKey(item)
  const component = extensionComponents(item, props.components).find(link => link.owner)?.component
  const links = extensionOperators(item, inventory.operators.items.value)
  const owner = links.find(link => link.owner)?.operator
  const hint = links.filter(link => !link.owner).map(link => link.operator.name + ' Operator').join('、')
  const source = component?.name || (owner && owner.name + ' Operator') || item.component || item.releaseName || item.managedBy || item.owner || '未标注'
  const status = item.conversionStatus
  const conversion = status ? webhookStatuses[status] : undefined
  const category = status && webhookCategory({ status })
  const warnings = links.map(link => link.warning).filter(Boolean)
  if (item.state !== 'ESTABLISHED') warnings.push(states[item.state])
  if (category === 'issue') warnings.push('转换 Webhook ' + conversion?.[0])
  if (component?.state === 'NOT_INSTALLED') warnings.push('对应组件未探测到，请核实是否为卸载残留')
  return { ...item, release, source, hint, conversion, category, warning: warnings.join('。') }
}
type Row = ReturnType<typeof describe>
const rows = computed(() => definitions.value.map(describe).sort((a, b) =>
  Number(!!b.warning) - Number(!!a.warning) || a.name.localeCompare(b.name)))
const issueCount = computed(() => rows.value.filter(row => row.warning).length)
const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  return rows.value.filter(row => (!scope.value || row.scope === scope.value)
    && (!issuesOnly.value || row.warning)
    && (!q || [row.name, row.group, row.kind, row.source, row.hint, row.release, row.owner, row.conversionTarget]
      .join(' ').toLowerCase().includes(q)))
})
const visible = computed(() => filtered.value.slice((current.value - 1) * pageSize, current.value * pageSize))
watch([scope, issuesOnly, search], () => { current.value = 1 })

const selected = ref<Row>()
const namespace = ref('')
const page = ref<CrdInstancePage>()
const instanceError = ref(false)
const instanceLoading = ref(false)
const previous = ref<(string | undefined)[]>([])
const token = ref<string>()
const yaml = ref('')
const yamlTitle = ref('')
const yamlLoading = ref(false)
const yamlFailed = ref(false)
let pageSeq = 0
let yamlSeq = 0
function closeYaml() {
  yamlSeq++
  yamlTitle.value = yaml.value = ''
}
function close() {
  closeYaml()
  pageSeq++
  selected.value = undefined
  page.value = undefined
  namespace.value = ''
  previous.value = []
  token.value = undefined
}
function refresh() {
  close()
  current.value = 1
  inventory.operators.refreshIfUsed()
  return inventory.crds.load(true)
}
function openLinked(item: ClusterCrd) {
  open(describe(item))
}
function related(item: ClusterCrd) {
  close()
  emit('related', item)
}
async function loadPage(direction: 'first' | 'next' | 'prev' = 'first') {
  const crd = selected.value
  if (!crd) return
  const id = ++pageSeq
  const cursor = direction === 'first' ? undefined : direction === 'next' ? page.value?.continueToken : previous.value.at(-1)
  instanceLoading.value = true
  instanceError.value = false
  page.value = undefined
  try {
    const result = await clusterApi.crdInstances(props.clusterId, crd.name, namespace.value.trim() || undefined, cursor)
    if (id !== pageSeq) return
    if (!Array.isArray(result?.items)) throw new Error('未返回实例列表')
    if (direction === 'first') previous.value = []
    if (direction === 'next') previous.value.push(token.value)
    if (direction === 'prev') previous.value.pop()
    token.value = cursor
    page.value = result
  } catch {
    if (id === pageSeq) instanceError.value = true
  } finally {
    if (id === pageSeq) instanceLoading.value = false
  }
}
watch(() => inventory.operators.items.value, () => {
  if (selected.value) selected.value = describe(selected.value)
})
function open(row: Row) {
  close()
  selected.value = row
  void loadPage()
}
async function showYaml(row: Row, item?: CrdInstance) {
  const id = ++yamlSeq
  yamlTitle.value = item ? '实例 YAML · ' + item.name : '定义 YAML · ' + row.name
  yaml.value = ''
  yamlFailed.value = false
  yamlLoading.value = true
  try {
    const result = await clusterApi.crdYaml(props.clusterId, row.name, item?.name, item?.namespace)
    if (!result) throw new Error('未返回 YAML')
    if (id === yamlSeq) yaml.value = result
  } catch {
    if (id === yamlSeq) yamlFailed.value = true
  } finally {
    if (id === yamlSeq) yamlLoading.value = false
  }
}
watch(() => props.clusterId, () => {
  search.value = scope.value = ''
  issuesOnly.value = false
  close()
  current.value = 1
  void inventory.crds.load()
}, { immediate: true })
defineExpose({ refresh, openLinked })
</script>

<template>
  <section v-loading="loading" class="crds">
    <div class="toolbar">
      <h3>自定义资源定义 <small v-if="!failed">共 {{ rows.length }} 项</small></h3>
      <el-checkbox v-model="issuesOnly">只看需核查（{{ issueCount }}）</el-checkbox>
      <el-select v-model="scope" style="width: 132px" aria-label="作用域">
        <el-option label="全部作用域" value="" />
        <el-option label="命名空间级" value="Namespaced" />
        <el-option label="集群级" value="Cluster" />
      </el-select>
      <el-input v-model="search" clearable :prefix-icon="Search" placeholder="搜索名称、Kind、API 组或组件" style="width: 288px" />
      <el-button :icon="Refresh" :disabled="loading" @click="refresh">刷新</el-button>
    </div>
    <EmptyState v-if="failed" title="无法读取 CRD" description="请检查集群连接和自定义资源定义读取权限后刷新。" />
    <template v-else>
      <p class="hint">点击名称查看实例。组件归属依据 Helm 发布信息和资源元数据推断，需核查的资源排在前面。</p>
      <el-table :data="visible" :empty-text="rows.length ? '没有符合筛选条件的定义' : '暂无自定义资源定义'">
        <el-table-column label="名称 / Kind" min-width="262">
          <template #default="{ row }">
            <el-button link type="primary" class="link" @click="open(row)">{{ row.name }}</el-button>
            <div class="hint">{{ row.kind }}</div>
            <div v-if="row.warning" class="warning">{{ row.warning }}</div>
          </template>
        </el-table-column>
        <el-table-column label="作用域" width="110">
          <template #default="{ row }">{{ row.scope === 'Cluster' ? '集群级' : '命名空间级' }}</template>
        </el-table-column>
        <el-table-column label="服务版本" min-width="128">
          <template #default="{ row }">{{ row.servedVersions.join('、') || '无' }}</template>
        </el-table-column>
        <el-table-column label="组件 / 来源" min-width="155">
          <template #default="{ row }">
            <div>{{ row.source }}</div>
            <div v-if="row.hint" class="hint">关联 · {{ row.hint }}</div>
            <el-button link type="primary" @click="related(row)">关联资源</el-button>
          </template>
        </el-table-column>
        <el-table-column label="定义状态" width="105">
          <template #default="{ row }: { row: Row }">
            <el-tag :type="row.state === 'ESTABLISHED' ? 'success' : 'warning'">{{ states[row.state] }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="转换 Webhook" min-width="150">
          <template #default="{ row }">
            <el-tooltip v-if="row.conversion" :content="row.conversion[1]">
              <el-tag :type="row.category === 'issue' ? 'danger' : row.category === 'ready' ? 'success' : 'info'">
                {{ row.conversion[0] }}
              </el-tag>
            </el-tooltip>
            <span v-else class="hint">未配置</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" width="163">
          <template #default="{ row }">{{ fmtDate(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column fixed="right" width="134" label="查看">
          <template #default="{ row }">
            <el-button link type="primary" @click="open(row)">实例</el-button>
            <el-button link type="primary" @click="showYaml(row)">YAML</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination v-model:current-page="current" :total="filtered.length" :page-size="pageSize"
        hide-on-single-page layout="total, prev, pager, next" class="pager" />
    </template>

    <el-drawer :model-value="!!selected" title="自定义资源详情" size="min(900px, 94vw)" append-to-body @close="close">
      <template v-if="selected">
        <div class="toolbar">
          <h3>{{ selected.name }}</h3>
          <el-button @click="related(selected)">关联资源</el-button>
          <el-button @click="showYaml(selected)">定义 YAML</el-button>
        </div>
        <el-alert v-if="selected.warning" :title="selected.warning" :closable="false" show-icon type="warning" />
        <dl>
          <dt>API 组 / Kind</dt><dd>{{ selected.group }} / {{ selected.kind }}</dd>
          <dt>定义状态</dt><dd>{{ states[selected.state] }} · {{ selected.reason || '—' }}</dd>
          <dt>服务版本</dt><dd>{{ selected.servedVersions.join('、') || '无' }}</dd>
          <dt>当前存储版本</dt><dd>{{ selected.storageVersion || '—' }}</dd>
          <dt>存储版本记录</dt><dd>{{ selected.storedVersions?.join('、') || '—' }}</dd>
          <dt>组件 / 管理方</dt><dd>{{ selected.source }} · {{ selected.managedBy || '未标注' }}</dd>
          <dt>Helm 发布</dt><dd>{{ selected.release || selected.releaseName || '未标注' }}</dd>
          <template v-if="controllerHint(selected)"><dt>控制器线索</dt><dd>{{ controllerHint(selected) }}</dd></template>
          <dt>所属资源</dt><dd>{{ selected.owner || '无 ownerReferences' }}</dd>
          <dt>转换 Webhook</dt>
          <dd>{{ selected.conversionTarget || '未配置' }}
            <div v-if="selected.conversion" class="hint">{{ selected.conversion[1] }}</div>
          </dd>
        </dl>
        <div class="toolbar">
          <h3>资源实例</h3>
          <el-input v-if="selected.scope === 'Namespaced'" v-model="namespace" :disabled="instanceLoading" clearable style="width: 256px"
            placeholder="命名空间全名，留空查询全部" @keyup.enter="loadPage()" @clear="loadPage()" @input="page = undefined" />
          <el-button :disabled="instanceLoading" @click="loadPage()">{{ instanceError ? '重新加载' : '查询' }}</el-button>
        </div>
        <div v-loading="instanceLoading" class="instances">
          <EmptyState v-if="instanceError" title="实例查询失败" description="请检查读取权限或转换 Webhook。分页过期时请重新加载。" />
          <template v-else-if="page">
            <el-table :data="page.items" empty-text="当前范围没有资源实例">
              <el-table-column prop="name" label="名称" min-width="170" />
              <el-table-column v-if="selected.scope === 'Namespaced'" prop="namespace" label="命名空间" min-width="130" />
              <el-table-column label="所属资源" min-width="130">
                <template #default="{ row }">{{ row.owner || '—' }}</template>
              </el-table-column>
              <el-table-column label="创建时间" width="164">
                <template #default="{ row }">{{ fmtDate(row.createdAt) }}</template>
              </el-table-column>
              <el-table-column width="82">
                <template #default="{ row }"><el-button link type="primary" @click="showYaml(selected!, row)">YAML</el-button></template>
              </el-table-column>
            </el-table>
            <div class="pager">
              <span>第 {{ previous.length + 1 }} 页 · 本页 {{ page.items.length }} 项<span v-if="page.remaining != null"> · 剩余 {{ page.remaining }} 项</span></span>
              <el-button :disabled="!previous.length" @click="loadPage('prev')">上一页</el-button>
              <el-button :disabled="!page.continueToken" @click="loadPage('next')">下一页</el-button>
            </div>
          </template>
          <p v-else-if="!instanceLoading" class="hint">点击查询加载实例。</p>
        </div>
      </template>
    </el-drawer>

    <el-dialog :model-value="!!yamlTitle" :title="yamlTitle" width="min(980px, 94vw)" append-to-body @close="closeYaml">
      <div v-loading="yamlLoading" class="instances">
        <EmptyState v-if="yamlFailed" title="无法读取 YAML" description="请检查资源是否存在以及访问权限。" />
        <template v-else-if="yaml">
          <p class="hint">只读展示，已隐藏注解、托管字段和常见敏感字段。自定义内容仍可能涉及隐私，请勿直接对外分享。</p>
          <YamlBlock v-if="yaml.length < 120000" :yaml="yaml" />
          <pre v-else>{{ yaml }}</pre>
        </template>
      </div>
    </el-dialog>
  </section>
</template>

<style scoped>
.crds, .instances { min-height: 150px; }
.toolbar, .pager { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.toolbar { margin-bottom: 14px; }
h3 { margin: 0 auto 0 0; font-size: 15px; overflow-wrap: anywhere; }
.hint, small, .pager { color: var(--text-3); font-size: 13px; font-weight: 400; }
small { margin-left: 8px; }
.warning { color: var(--warning); font-size: 13px; }
.link { white-space: normal; height: auto; text-align: left; line-height: 1.5; overflow-wrap: anywhere; }
.pager { justify-content: flex-end; margin: 16px 0; }
.pager :deep(.el-button) { margin-left: 0; }
dl { display: grid; grid-template-columns: 118px minmax(0, 1fr); gap: 8px; margin: 16px 0 26px; line-height: 1.6; }
dt { color: var(--text-2); }
dd { margin: 0; overflow-wrap: anywhere; }
pre { overflow: auto; max-height: 60vh; font-size: 13px; }
</style>

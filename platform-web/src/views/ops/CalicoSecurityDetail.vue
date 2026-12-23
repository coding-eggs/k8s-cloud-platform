<script setup lang="ts">
import { useClusterCapability } from '@/composables/useClusterCapability'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Refresh } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import KvTags from '@/components/KvTags.vue'
import YamlBlock from '@/components/YamlBlock.vue'
import { calicoApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { usePermission } from '@/stores/permission'
import { calicoPages, matchSummary, policyMode, readOnlyReason, ruleDirections } from '@/utils/calicoSecurity'
import { fmtDate } from '@/utils/format'
import type { CalicoSecurityKind, CalicoSecurityResource } from '@/types'

const props = defineProps<{ kind: CalicoSecurityKind }>()
const router = useRouter()
const route = useRoute()
const perm = usePermission()
const page = computed(() => calicoPages[props.kind])
const clusterId = computed(() => String(route.query.clusterId ?? ''))
const { policyReason, policyNotice } = useClusterCapability(clusterId)
const name = computed(() => String(route.query.name ?? ''))
const row = ref<CalicoSecurityResource>()
const tab = ref('detail')
const yaml = ref('')
const loading = ref(false)
const directions = computed(() => ruleDirections(row.value?.spec ?? {}).map(dir => ({
  label: dir === 'Ingress' ? '入站' : '出站',
  rules: (dir === 'Ingress' ? row.value?.spec.ingress : row.value?.spec.egress) ?? [],
})))

let seq = 0
async function load() {
  const ticket = ++seq
  yaml.value = ''
  if (tab.value === 'detail') row.value = undefined
  loading.value = true
  try {
    if (!clusterId.value || !name.value) return
    const api = calicoApi[props.kind]
    if (tab.value === 'yaml') {
      const data = await api.getYaml(name.value, clusterId.value)
      if (ticket === seq) yaml.value = data
    } else {
      const data = await api.get(name.value, clusterId.value)
      if (ticket === seq) row.value = data
    }
  } catch { /* 拦截器已提示 */ } finally { if (ticket === seq) loading.value = false }
}

watch([clusterId, name, () => props.kind], () => {
  tab.value = 'detail'
  void load()
}, { immediate: true })
</script>

<template>
  <div v-loading="loading" class="security-detail">
    <PageHeader :title="page.name + '详情'" :description="page.kind + ' · ' + name">
      <el-button :icon="Refresh" aria-label="刷新详情" circle @click="load" />
      <el-button v-if="row && !readOnlyReason(row) && perm.has(pageCodes.ops[kind].edit) && perm.has(apiCodes.clusterManage)"
                 type="primary" :disabled="!!policyReason" @click="router.push({ path: page.path + '/editor', query: { clusterId, name } })">编辑</el-button>
      <el-button @click="router.push({ path: page.path, query: { clusterId } })">返回列表</el-button>
    </PageHeader>
    <el-alert v-if="policyNotice" :title="policyNotice" type="warning" :closable="false" show-icon />
    <div v-if="row" class="detail">
      <el-tabs v-model="tab" @tab-change="load">
        <el-tab-pane label="详情" name="detail">
          <el-alert v-if="readOnlyReason(row)" :title="readOnlyReason(row) + ' · 只读'" type="info" :closable="false" show-icon />
          <dl>
            <dt>名称</dt><dd>{{ row.name }}</dd>
            <dt>创建时间</dt><dd>{{ fmtDate(row.creationTime) }}</dd>
            <dt>API 版本</dt><dd>{{ row.apiVersion || '—' }}</dd>
            <dt>资源版本</dt><dd>{{ row.resourceVersion || '—' }}</dd>
            <template v-if="kind === 'globalNetworkPolicy'">
              <dt>层级 / 顺序</dt><dd>{{ row.spec.tier || 'default' }} / {{ row.spec.order ?? '—' }}</dd>
              <dt>模式</dt><dd>{{ policyMode(row.spec) }} · {{ row.spec.applyOnForward ? '包含' : '不含' }}转发流量</dd>
              <dt>端点选择器</dt><dd><code>{{ row.spec.selector || 'all()' }}</code></dd>
              <dt>命名空间选择器</dt><dd><code>{{ row.spec.namespaceSelector || '—' }}</code></dd>
            </template>
            <template v-else>
              <dt>节点</dt><dd>{{ row.spec.node }}</dd>
              <dt>接口</dt><dd>{{ row.spec.interfaceName || '按 IP 匹配' }}</dd>
              <dt>预期 IP</dt><dd>{{ row.spec.expectedIPs?.join(', ') || '—' }}</dd>
              <dt>配置文件</dt><dd>{{ row.spec.profiles?.join(', ') || '—' }}</dd>
            </template>
            <dt>标签</dt><dd class="wide"><KvTags wide title="标签" :data="row.labels" /></dd>
            <dt>注解</dt><dd class="wide"><KvTags wide title="注解" :data="row.annotations" /></dd>
          </dl>
          <template v-if="kind === 'globalNetworkPolicy'">
            <div v-for="dir in directions" :key="dir.label">
              <h3>{{ dir.label }}规则（{{ dir.rules.length }}）</h3>
              <el-table :data="dir.rules" stripe empty-text="该方向没有规则">
                <el-table-column type="index" label="#" width="50" />
                <el-table-column prop="action" label="动作" width="105" />
                <el-table-column label="协议" width="110">
                  <template #default="{ row: rule }">{{ rule.protocol ?? '不限' }}</template>
                </el-table-column>
                <el-table-column label="来源" min-width="210">
                  <template #default="{ row: rule }">{{ matchSummary(rule.source) }}</template>
                </el-table-column>
                <el-table-column label="目标" min-width="210">
                  <template #default="{ row: rule }">{{ matchSummary(rule.destination) }}</template>
                </el-table-column>
              </el-table>
            </div>
            <p class="muted">表格展示主要匹配条件，完整规则请查看 YAML。</p>
          </template>
          <template v-else>
            <h3>命名端口</h3>
            <el-table :data="row.spec.ports ?? []" stripe>
              <el-table-column prop="name" label="名称" />
              <el-table-column prop="protocol" label="协议" />
              <el-table-column prop="port" label="端口" />
            </el-table>
          </template>
        </el-tab-pane>
        <el-tab-pane label="YAML" name="yaml">
          <YamlBlock v-if="yaml" :yaml="yaml" max-height="70vh" />
          <EmptyState v-else-if="!loading" title="YAML 加载失败"><el-button @click="load">重试</el-button></EmptyState>
        </el-tab-pane>
      </el-tabs>
    </div>
    <EmptyState v-else-if="!loading" title="加载失败" description="请核对集群、名称及访问权限后重试。" />
  </div>
</template>

<style scoped>
.detail { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 8px 18px 18px; }
dl { display: grid; gap: 14px; grid-template-columns: 118px 1fr 118px 1fr; font-size: 13px; }
dt, .muted { color: var(--text-3); }
dd { margin: 0; min-width: 0; overflow-wrap: anywhere; }
.wide { grid-column: 2 / -1; }
h3 { font-size: 14px; margin: 24px 0 10px; }
.muted { font-size: 12px; }
@media (max-width: 950px) { dl { grid-template-columns: 118px 1fr; } }
</style>

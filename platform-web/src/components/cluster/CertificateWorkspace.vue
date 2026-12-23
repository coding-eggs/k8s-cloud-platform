<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { clusterCertificateApi, tenantCertificateApi } from '@/api/certificates'
import type {
  CertificateIssue, CertificatePolicy, CertificateQuery, CertificateStatus, CertificateView, IssuerSetup,
} from '@/api/certificates'
import { fmtDate } from '@/utils/format'
import { useClusterComponents } from '@/composables/useClusterComponents'
import type { CertificateMode } from '@/utils/certificates'
import CertificateUsageDialog from './CertificateUsageDialog.vue'
import CertificateIssueDialog from './CertificateIssueDialog.vue'
import CertificateIssuerDialog from './CertificateIssuerDialog.vue'
import CertificatePolicyForm from './CertificatePolicyForm.vue'

const props = defineProps<{ mode: CertificateMode; query: CertificateQuery; canWrite: boolean; canInspect?: boolean }>()
const platform = props.mode !== 'tenant'
const api = platform ? clusterCertificateApi : tenantCertificateApi
const view = ref<CertificateView>()
const loading = ref(false)
const saving = ref(false)
const tab = ref('certificates')
const dialog = ref<'issue' | 'issuer' | null>(null)
const editing = ref<CertificateStatus | null>(null)
const inspecting = ref<CertificateStatus | null>(null)
const policy = computed(() => view.value?.policy)
const busy = computed(() => saving.value || !!dialog.value || !!inspecting.value)
const components = useClusterComponents(computed(() => props.query.clusterId))
const blocked = computed(() => components.unavailableReason('gateway-tls'))
const warning = computed(() => components.warning('gateway-tls'))
const canIssue = computed(() => !blocked.value && props.canWrite && (platform || policy.value?.enabled)
  && view.value?.issuers.some(i => i.ready))
let current = true
let revision = 0

// 父页面按集群、命名空间和权限重新挂载。旧页面的查询、确认和写请求都不再更新当前页面。
onBeforeUnmount(() => { current = false })
onMounted(() => refresh(false))
defineExpose({ refresh, loading, busy })

async function refresh(recheck = true): Promise<void> {
  if (!current || loading.value || dialog.value) return
  loading.value = true
  try {
    if (recheck) await components.load()
    if (!current) return
    const result = await api.list(props.query)
    if (current) {
      revision++
      view.value = result
    }
  } catch { view.value = undefined }
  finally { loading.value = false }
}

async function submit(task: () => Promise<string>, confirmation?: string): Promise<void> {
  if (!current || saving.value || loading.value || !props.canWrite) return
  saving.value = true
  try {
    if (confirmation) await ElMessageBox.confirm(confirmation, '确认操作', { type: 'warning' })
    if (!current) return
    const message = await task()
    if (!current) return
    dialog.value = null
    ElMessage.info(message)
    await refresh()
  } catch { /* 取消确认，或由请求拦截器提示错误 */ }
  finally { saving.value = false }
}

function openIssue(row: CertificateStatus | null): void {
  editing.value = row
  dialog.value = 'issue'
}

function saveCertificate(body: CertificateIssue): void {
  void submit(async () => {
    if (editing.value) await api.update(body)
    else await api.issue(body)
    return '已提交证书申请。请刷新查看签发进度，证书就绪后再引用 Secret。'
  })
}

function action(row: CertificateStatus, operation: 'renew' | 'delete'): void {
  const remove = operation === 'delete'
  void submit(async () => {
    await api[operation]({ ...props.query, name: row.name, resourceVersion: row.resourceVersion })
    return remove ? '已提交证书删除请求' : '已提交续期请求，请刷新查看最新状态'
  }, remove
    ? `确认删除证书「${row.name}」？平台只删除 Certificate。若 Secret「${row.secretName}」受其所有者引用控制，集群可能同时回收该 Secret。请先核对使用方。`
    : `确认立即申请续期「${row.name}」？${row.rotateKey ? '本次续期将更换私钥。' : ''}新证书就绪后，请通过「查看挂载」核对使用方，确认应用已热加载新证书或自行滚动重启服务。`)
}

function createIssuer(body: IssuerSetup): void {
  void submit(async () => {
    const issuer = await clusterCertificateApi.createIssuer(body)
    if (issuer.ready) return '签发者已就绪'
    return '已提交创建请求，请刷新查看签发者状态'
  })
}

function setPolicy(body: CertificatePolicy): void {
  void submit(async () => {
    await clusterCertificateApi.setPolicy(body)
    return body.enabled ? '签发策略已保存' : '已撤销租户签发授权'
  }, body.enabled
    ? `确认保存「${props.query.namespace}」的签发策略？启用后准入策略将限制其他渠道写入 cert-manager 资源。`
    : '确认撤销签发授权？已有证书仍会自动续期，命名空间准入保护将保留。')
}
</script>

<template>
  <section v-loading="loading || (saving && !dialog)" class="panel cert-panel">
    <el-alert v-if="blocked" :type="components.loading.value ? 'info' : 'warning'" :closable="false" show-icon
              :title="'暂时无法签发或续期证书：' + blocked" />
    <el-alert v-else-if="!view && !loading" type="warning" :closable="false" title="无法读取证书，请核对命名空间、cert-manager 安装状态和访问权限后刷新。" />
    <el-alert v-else-if="warning" type="warning" :closable="false" show-icon :title="warning" />
    <template v-if="view">
      <el-tabs v-if="mode === 'cluster'" v-model="tab">
        <el-tab-pane label="证书列表" name="certificates" />
        <el-tab-pane label="签发者" name="issuers" />
        <el-tab-pane label="签发策略" name="policy" />
      </el-tabs>
      <div v-else-if="mode === 'admin'" class="scope">
        <el-tag size="small" type="warning">平台管理员</el-tag>
        <span>当前以平台权限管理「{{ query.namespace }}」的证书。请到平台视图「集群 → 证书管理」配置签发者和签发策略。</span>
      </div>
      <template v-else>
        <div v-if="policy?.enabled" class="scope">
          <strong>当前授权</strong>
          <span>{{ policy.issuerKind }}/{{ policy.issuerName }}</span>
          <span>最长 {{ policy.maxDurationDays }} 天</span>
          <span>{{ policy.allowWildcard ? '允许申请已授权的通配符证书' : '禁止申请通配符证书' }}</span>
          <div>DNS　{{ policy.dnsPatterns.join('、') || '未授权' }}</div>
          <div>IP　{{ policy.ipAddresses.join('、') || '未授权' }}</div>
        </div>
        <el-alert v-else type="info" :closable="false" title="当前命名空间未获得签发授权，请联系平台管理员配置签发策略。" />
      </template>

      <template v-if="tab === 'certificates'">
        <div class="toolbar">
          <span v-if="!view.issuers.some(i => i.ready) && (platform || policy?.enabled)">
            {{ platform ? '暂无就绪的签发者，请在平台视图「证书管理」中查看或创建。' : (view.issuers[0]?.message || '授权签发者未就绪，请联系平台管理员。') }}
          </span>
          <span v-else>签发和续期由 cert-manager 异步处理。请刷新查看状态。</span>
          <el-button v-if="canWrite" type="primary" :disabled="!canIssue" @click="openIssue(null)">申请证书</el-button>
        </div>
        <el-table stripe :data="view.certificates" empty-text="当前命名空间暂无可查看的证书">
          <el-table-column label="证书 / Secret" min-width="176">
            <template #default="{ row }">
              <strong>{{ row.name }}</strong>
              <div class="sub">Secret · {{ row.secretName }}</div>
              <el-button v-if="platform || canInspect" link type="primary" size="small" @click="inspecting = row">查看挂载</el-button>
              <div v-if="!row.editable" class="sub">只读</div>
            </template>
          </el-table-column>
          <el-table-column label="DNS / IP" min-width="206">
            <template #default="{ row }">
              <div class="wrap">{{ [...(row.dnsNames ?? []), ...(row.ipAddresses ?? [])].join('、') || '—' }}</div>
            </template>
          </el-table-column>
          <el-table-column label="签发者" min-width="152">
            <template #default="{ row }">
              {{ row.issuerName }}<div class="sub">{{ row.issuerKind }}</div>
            </template>
          </el-table-column>
          <el-table-column label="状态 / 说明" min-width="236">
            <template #default="{ row }">
              <el-tag :type="row.ready ? 'success' : 'warning'" size="small">{{ row.ready ? '已就绪' : '未就绪' }}</el-tag>
              <div v-if="row.message" class="sub wrap">{{ row.message }}</div>
              <div v-if="row.editable && row.ready && !row.hasCa" class="sub">无 ca.crt，使用私有 CA 时请另行提供信任证书。</div>
            </template>
          </el-table-column>
          <el-table-column label="到期 / 预计续期" min-width="160">
            <template #default="{ row }">
              {{ fmtDate(row.notAfter) }}<div class="sub">{{ fmtDate(row.renewalTime) }}</div>
            </template>
          </el-table-column>
          <el-table-column v-if="canWrite" label="操作" fixed="right" width="164">
            <template #default="{ row }">
              <template v-if="row.editable">
                <el-button link type="primary" :disabled="!canIssue" @click="openIssue(row)">编辑</el-button>
                <el-button link type="primary" :disabled="!canIssue" @click="action(row, 'renew')">续期</el-button>
                <el-button link type="danger" @click="action(row, 'delete')">删除</el-button>
              </template>
              <span v-else>—</span>
            </template>
          </el-table-column>
        </el-table>
      </template>

      <template v-if="mode === 'cluster' && tab === 'issuers'">
        <div class="toolbar">
          <span>当前命名空间的 Issuer 和集群级 ClusterIssuer。集群级 CA Secret 位于 {{ view.clusterResourceNamespace }}。</span>
          <el-button type="primary" :disabled="!canWrite || !!blocked" @click="dialog = 'issuer'">新建签发者</el-button>
        </div>
        <el-table :data="view.issuers" stripe empty-text="暂无签发者">
          <el-table-column label="名称" prop="name" min-width="180" />
          <el-table-column label="范围" prop="kind" min-width="138" />
          <el-table-column label="类型" prop="type" min-width="130" />
          <el-table-column label="状态" width="105">
            <template #default="{ row }"><el-tag size="small" :type="row.ready ? 'success' : 'warning'">{{ row.ready ? '已就绪' : '未就绪' }}</el-tag></template>
          </el-table-column>
          <el-table-column label="说明" prop="message" min-width="280" />
        </el-table>
      </template>
      <CertificatePolicyForm v-if="mode === 'cluster' && tab === 'policy'" :key="revision" :query="query" :view="view"
                             :busy="saving || !canWrite" :blocked="!!blocked" @save="setPolicy" />
      <CertificateUsageDialog v-if="inspecting" :platform="platform" :query="query" :row="inspecting" @close="inspecting = null" />
      <CertificateIssueDialog v-if="dialog === 'issue'" :row="editing" :query="query" :view="view" :platform="platform"
                              :busy="saving" @close="dialog = null" @save="saveCertificate" />
      <CertificateIssuerDialog v-if="mode === 'cluster' && dialog === 'issuer'" :query="query" :view="view"
                               :busy="saving" @close="dialog = null" @save="createIssuer" />
    </template>
  </section>
</template>

<style scoped>
.cert-panel { min-height: 128px; padding: 14px 16px; }
.toolbar, .scope { display: flex; align-items: center; gap: 8px 18px; font-size: 13px; }
.toolbar { justify-content: space-between; color: var(--text-2); margin: 6px 0 14px; }
.scope { flex-wrap: wrap; border-bottom: 1px solid var(--el-border-color-lighter); padding: 4px 0 14px; margin-bottom: 14px; }
.scope div { flex-basis: 100%; overflow-wrap: anywhere; }
.sub { color: var(--text-3); font-size: 12px; margin-top: 4px; }
.wrap { overflow-wrap: anywhere; white-space: pre-wrap; }
</style>

<script setup lang="ts">
import { useClusterCapability } from '@/composables/useClusterCapability'
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import LabelEditor from '@/components/workload/LabelEditor.vue'
import StringMapEditor from '@/components/workload/StringMapEditor.vue'
import CalicoPolicyRules from './CalicoPolicyRules.vue'
import { calicoApi, clusterApi, nodeApi } from '@/api'
import { calicoPages, endpointWarning, policyWarning, readOnlyReason, securityDraft, securityRequest, transportProtocols } from '@/utils/calicoSecurity'
import type { CalicoSecurityResource, CalicoSecurityKind, K8sCluster, NodeAddress } from '@/types'

const props = defineProps<{ kind: CalicoSecurityKind }>()
const route = useRoute()
const router = useRouter()
const page = computed(() => calicoPages[props.kind])
const name = computed(() => String(route.query.name ?? ''))
const policy = computed(() => props.kind === 'globalNetworkPolicy')
const id = computed(() => String(route.query.clusterId ?? ''))
const { policyReason, policyNotice } = useClusterCapability(id)
const cluster = ref<K8sCluster>()
const nodes = ref<NodeAddress[]>([])
const draft = ref(securityDraft())
const current = ref<CalicoSecurityResource>()
const loading = ref(false)
const busy = ref(false)
const failed = ref(false)
const readOnly = computed(() => current.value ? readOnlyReason(current.value) : '')
const reservedLabels = computed(() => [
  'projectcalico.org/created-by', 'platform.coding/managed-by', ...(policy.value ? ['projectcalico.org/tier'] : []),
])
const selectedNode = computed(() => nodes.value.find(node => node.name === draft.value.node))
const title = computed(() => (name.value ? '编辑' : '创建') + page.value.name)
const policyModes = ['普通', 'preDNAT', 'doNotTrack']
let seq = 0

async function load() {
  const ticket = ++seq
  current.value = undefined
  draft.value = securityDraft()
  nodes.value = []
  cluster.value = undefined
  failed.value = false
  loading.value = true
  try {
    if (!id.value) throw new Error()
    const [clusters, row] = await Promise.all([
      clusterApi.list(), name.value ? calicoApi[props.kind].get(name.value, id.value) : undefined,
    ])
    if (ticket !== seq) return
    cluster.value = clusters.find(c => c.clusterId === id.value && c.enabled === 1)
    if (!cluster.value || (name.value && (row?.name !== name.value || row?.clusterId !== id.value))) throw new Error()
    current.value = row
    draft.value = securityDraft(row)
    if (!policy.value && !readOnly.value) {
      nodeApi.addresses(id.value).then(list => {
        if (ticket === seq) nodes.value = list.filter(n => n.name)
      }).catch(() => { /* 由管理员手动填写节点名 */ })
    }
  } catch {
    if (ticket === seq) failed.value = true
  } finally {
    if (ticket === seq) loading.value = false
  }
}
watch([id, name, () => props.kind], load, { immediate: true })

function back() {
  void router.push({ path: page.value.path, query: { clusterId: id.value || undefined } })
}
function changeMode() {
  if (draft.value.mode === 'preDNAT') draft.value.types = ['Ingress']
}

async function save() {
  if (policyReason.value) { ElMessage.warning(policyReason.value); return }
  if (busy.value || failed.value || !cluster.value || readOnly.value || loading.value) return
  const ticket = seq
  let body
  try {
    body = securityRequest(props.kind, id.value, draft.value, current.value)
  } catch (e) {
    ElMessage.warning((e as Error).message)
    return
  }
  const { spec } = body
  const impact = policy.value
    ? '端点选择器为「' + spec.selector + '」，入站 ' + (spec.ingress?.length ?? 0) + ' 条，出站 '
      + (spec.egress?.length ?? 0) + ' 条。' + policyWarning
    : '目标节点「' + spec.node + '」，接口「' + (spec.interfaceName || spec.expectedIPs?.join(', ')) + '」。' + endpointWarning
  busy.value = true
  try {
    await ElMessageBox.confirm('即将在集群「' + cluster.value.clusterName + '」' + title.value + '「' + body.name
      + '」。' + impact, '确认' + title.value, { type: 'warning', confirmButtonText: '确认提交', cancelButtonText: '返回核对' })
    if (ticket !== seq) return
    const api = calicoApi[props.kind]
    if (name.value) await api.update(name.value, id.value, body)
    else await api.create(id.value, body)
    if (ticket === seq) {
      ElMessage.success('已保存')
      back()
    }
  } catch { /* 对话框取消或拦截器已提示 */ } finally { busy.value = false }
}
</script>

<template>
  <div v-loading="loading" class="editor">
    <PageHeader :title="title" :description="page.kind + ' · ' + (cluster?.clusterName || id)">
      <el-button @click="back">返回列表</el-button>
    </PageHeader>
    <el-alert v-if="policyNotice" :title="policyNotice" type="warning" :closable="false" show-icon />
    <EmptyState v-if="failed" title="无法打开编辑器" description="请核对目标集群和资源名称。为避免误操作，不会自动切换到其他集群。">
      <el-button @click="load">重新加载</el-button>
    </EmptyState>
    <EmptyState v-else-if="readOnly" title="此资源只读" :description="readOnly" />
    <div v-else-if="!loading && cluster" class="panel">
      <el-alert type="warning" :closable="false" show-icon :title="policy ? policyWarning : endpointWarning" />
      <el-form label-position="left" label-width="146px" class="fields" :disabled="busy || !!policyReason" @submit.prevent>
        <el-form-item label="名称" required>
          <el-input v-model="draft.name" :disabled="!!name" placeholder="小写字母、数字、连字符和英文句点" />
          <div v-if="policy && !name && draft.tier === 'default'" class="hint">默认层级由平台处理名称前缀，请勿手动添加「default.」。</div>
        </el-form-item>
        <template v-if="policy">
          <el-form-item label="层级与顺序" required>
            <el-input v-model="draft.tier" :disabled="!!name" placeholder="层级" style="width: 230px" />
            <el-input-number v-model="draft.order" :controls="false" placeholder="顺序（可选）" style="margin-left: 10px" />
            <div class="hint">使用已存在的层级。同一层级内数值越小，策略越先执行。</div>
          </el-form-item>
          <el-form-item label="端点选择器" required>
            <el-input v-model="draft.selector" placeholder="例如 has(edge) 或 role == 'gateway'" />
            <div class="hint">匹配端点标签。all() 会选中全部端点，请谨慎使用。</div>
          </el-form-item>
          <el-form-item label="命名空间选择器">
            <el-input v-model="draft.namespaceSelector" placeholder="可选，进一步限定命名空间" />
          </el-form-item>
          <el-form-item label="服务账号选择器">
            <el-input v-model="draft.serviceAccountSelector" placeholder="可选，进一步限定服务账号" />
          </el-form-item>
          <el-form-item label="策略模式">
            <el-radio-group v-model="draft.mode" @change="changeMode">
              <el-radio-button v-for="mode in policyModes" :key="mode" :value="mode"
                               :disabled="mode === 'preDNAT' && !!draft.egress.length">{{ mode }}</el-radio-button>
            </el-radio-group>
            <div v-if="draft.mode === 'preDNAT'" class="hint">在目标地址转换前匹配主机端点的入站流量。限制 NodePort 时填写转换前的目标端口。</div>
            <div v-else-if="draft.mode === 'doNotTrack'" class="hint">在连接跟踪前处理主机流量。iptables 和 nftables 下的通配接口不支持此模式。</div>
            <div v-else-if="draft.egress.length" class="hint">preDNAT 只支持入站。如需切换，请先移除出站规则。</div>
          </el-form-item>
          <el-form-item label="包含转发流量">
            <el-switch :model-value="draft.mode !== '普通' || draft.forward" :disabled="draft.mode !== '普通'"
                       @update:model-value="draft.forward = !!$event" />
            <span class="inline-hint">applyOnForward</span>
          </el-form-item>
          <el-form-item label="流量方向" required>
            <el-checkbox-group v-model="draft.types">
              <el-checkbox value="Ingress" :disabled="draft.mode === 'preDNAT' || !!draft.ingress.length">入站</el-checkbox>
              <el-checkbox value="Egress" :disabled="draft.mode === 'preDNAT' || !!draft.egress.length">出站</el-checkbox>
            </el-checkbox-group>
            <div class="hint">规则从上到下执行。来源和目标留空表示不限制，多个网络或端口用逗号分隔。</div>
          </el-form-item>
          <CalicoPolicyRules v-if="draft.types.includes('Ingress')" title="入站" :rules="draft.ingress" />
          <CalicoPolicyRules v-if="draft.types.includes('Egress')" title="出站" :rules="draft.egress" />
        </template>
        <template v-else>
          <el-form-item label="所在节点" required>
            <el-select v-model="draft.node" filterable allow-create default-first-option placeholder="选择或输入节点名称">
              <el-option v-for="n in nodes" :key="n.name!" :value="n.name!"
                         :label="n.name + (n.internalIp ? ' · ' + n.internalIp : '')" />
            </el-select>
          </el-form-item>
          <el-form-item label="接口名称">
            <el-input v-model="draft.iface" placeholder="如 eth0，留空时用预期 IP 匹配接口" />
            <div class="hint">填写 * 会覆盖节点所有接口。请先确认该节点没有重叠的自动端点。</div>
          </el-form-item>
          <el-form-item label="预期 IP">
            <el-input v-model="draft.ips" placeholder="IPv4 或 IPv6 地址，多个用逗号分隔" />
            <el-button v-if="selectedNode?.internalIp" link type="primary"
                       @click="draft.ips = selectedNode?.internalIp || ''">填入节点内网 IP（{{ selectedNode.internalIp }}）</el-button>
          </el-form-item>
          <el-form-item label="配置文件">
            <el-input v-model="draft.profiles" placeholder="Profile 名称，多个用逗号分隔" />
            <div class="hint">若要在无其他策略时默认放行，可显式填写 projectcalico-default-allow。请先核对集群中的配置文件。</div>
          </el-form-item>
          <el-form-item label="命名端口">
            <div v-for="(p, i) in draft.ports" :key="i" class="port">
              <el-input v-model="p.name" placeholder="名称" />
              <el-select v-model="p.protocol" style="width: 125px">
                <el-option v-for="proto in transportProtocols" :key="proto" :value="proto" />
              </el-select>
              <el-input-number v-model="p.port" :min="1" :max="65535" :precision="0" />
              <el-button type="danger" link @click="draft.ports.splice(i, 1)">删除</el-button>
            </div>
            <el-button :icon="Plus" @click="draft.ports.push({ name: '', protocol: 'TCP', port: 80 })">添加命名端口</el-button>
          </el-form-item>
        </template>
        <el-divider content-position="left">元数据</el-divider>
        <el-form-item label="标签">
          <LabelEditor v-model="draft.labels" :exclude-keys="reservedLabels" />
        </el-form-item>
        <el-form-item label="注解">
          <StringMapEditor v-model="draft.annotations" />
        </el-form-item>
      </el-form>
      <div class="footer">
        <el-button @click="back">取消</el-button>
        <el-button type="primary" :loading="busy" :disabled="!!policyReason" @click="save">{{ name ? '保存修改' : '创建' }}</el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.editor { display: flex; flex-direction: column; height: 100%; }
.panel { flex: 1; min-height: 0; overflow-y: auto; padding: 18px 22px 0; border: 1px solid var(--border); border-radius: 10px; background: var(--panel); }
.fields { width: min(1040px, 100%); margin: 24px 0; }
.hint, .inline-hint { color: var(--text-3); font-size: 12px; line-height: 1.65; }
.hint { width: 100%; margin-top: 5px; }
.inline-hint { margin-left: 10px; }
.port { display: flex; gap: 10px; width: 100%; align-items: center; margin-bottom: 8px; }
.port > .el-input { flex: 1; }
.footer { position: sticky; bottom: 0; background: var(--panel); border-top: 1px solid var(--border); display: flex; justify-content: flex-end; padding: 14px 0; z-index: 3; }
</style>

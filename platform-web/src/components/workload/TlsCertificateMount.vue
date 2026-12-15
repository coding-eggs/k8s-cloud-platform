<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Lock, Refresh } from '@element-plus/icons-vue'
import { listMountableCertificates, type MountableCertificate } from '@/api/certificates'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type { VolumeDef } from '@/types/workload'
import { fmtDate } from '@/utils/format'
import { planTlsMount, usableCertificate, type TlsMountChange, type TlsMountTarget } from '@/utils/tlsMount'

const props = defineProps<{
  context: { clusterId?: string | null; tenantId?: string | null; namespace?: string | null }
  targets: TlsMountTarget[]
  volumes?: VolumeDef[] | null
  reservedNames?: string[]
  disabled?: boolean
}>()
const emit = defineEmits<{ apply: [TlsMountChange] }>()
const perm = usePermission()
const canList = computed(() => perm.has(apiCodes.secretList))
const open = ref(false)
const loading = ref(false)
const failed = ref(false)
const rows = ref<MountableCertificate[]>([])
const selected = ref('')
const index = ref(0)
const path = ref('/etc/tls')
const cert = computed(() => rows.value.find(r => r.name === selected.value))
const change = computed(() => cert.value
  ? planTlsMount(cert.value, path.value, index.value, props.targets, props.volumes ?? [], props.reservedNames)
  : null)
const problem = computed(() => typeof change.value === 'string' ? change.value : '')
let sequence = 0

async function load(): Promise<void> {
  const id = ++sequence
  const { clusterId, namespace, tenantId } = props.context
  selected.value = ''
  failed.value = loading.value = false
  rows.value = []
  if (!open.value || !canList.value || props.disabled || !props.targets.length || !clusterId || !namespace) return
  loading.value = true
  try {
    const result = await listMountableCertificates({ clusterId, namespace, tenantId: tenantId ?? '' })
    if (id === sequence) rows.value = result
  } catch {
    if (id === sequence) failed.value = true
  } finally {
    if (id === sequence) loading.value = false
  }
}

function show(): void {
  path.value = '/etc/tls'
  index.value = 0
  open.value = true
  void load()
}

function apply(): void {
  if (!open.value || !canList.value || props.disabled || !change.value || typeof change.value === 'string') return
  emit('apply', change.value)
  open.value = false
}

function reset(): void {
  sequence++
  open.value = false
  selected.value = ''
  rows.value = []
}
watch([() => props.context.clusterId, () => props.context.namespace, () => props.context.tenantId,
  () => props.disabled, canList, () => props.targets.map(t => t.label).join('\n')], reset, { flush: 'sync' })
onBeforeUnmount(() => { sequence++ })
</script>

<template>
  <el-button type="primary" plain :icon="Lock" :disabled="disabled" @click="show">挂载 TLS 证书</el-button>
  <el-dialog v-model="open" append-to-body destroy-on-close :close-on-click-modal="false"
             title="挂载 TLS 证书" width="min(920px, 94vw)" top="8vh" @closed="reset">
    <el-alert v-if="!canList" type="info" :closable="false" title="当前账号缺少 Secret 列表权限，请联系管理员授权。" />
    <el-alert v-else-if="!context.clusterId || !context.namespace" type="info" :closable="false" title="请先选择集群和命名空间。" />
    <el-alert v-else-if="!targets.length" type="info" :closable="false" title="请先添加容器。" />
    <template v-else>
      <div class="tls-toolbar">
        <span>命名空间　<strong>{{ context.namespace }}</strong></span>
        <el-button :icon="Refresh" size="small" :loading="loading" @click="load">刷新</el-button>
      </div>
      <el-alert v-if="failed" type="warning" :closable="false" title="证书列表加载失败，请检查权限和集群连接后刷新。" />
      <el-table v-else v-loading="loading" :data="rows" max-height="310" class="tls-table"
                empty-text="当前命名空间暂无可挂载的证书，请先申请并等待签发。"
                @row-click="(row: MountableCertificate) => { if (usableCertificate(row)) selected = row.name }">
        <el-table-column label="证书 / Secret" min-width="218">
          <template #default="{ row }">
            <el-radio v-model="selected" :value="row.name" :disabled="!usableCertificate(row)">
              <span>{{ row.name }}</span><div class="secondary">{{ row.secretName || '—' }}</div>
            </el-radio>
          </template>
        </el-table-column>
        <el-table-column label="域名 / IP" min-width="182">
          <template #default="{ row }">{{ [...(row.dnsNames ?? []), ...(row.ipAddresses ?? [])].join('、') || '—' }}</template>
        </el-table-column>
        <el-table-column label="签发者" min-width="138">
          <template #default="{ row }">{{ row.issuerName }}<div class="secondary">{{ row.issuerKind }}</div></template>
        </el-table-column>
        <el-table-column label="状态" min-width="114">
          <template #default="{ row }">
            <el-tag :type="usableCertificate(row) ? 'success' : 'warning'" size="small">{{ usableCertificate(row) ? '已就绪' : '未就绪' }}</el-tag>
            <div v-if="!usableCertificate(row)" class="secondary">{{ row.message || '等待签发' }}</div>
          </template>
        </el-table-column>
        <el-table-column label="预计续期 / 到期" min-width="154">
          <template #default="{ row }">{{ fmtDate(row.renewalTime) }}<div class="secondary">{{ fmtDate(row.notAfter) }}</div></template>
        </el-table-column>
      </el-table>
      <el-form v-if="rows.length" label-width="88px" class="tls-fields" label-position="left" @submit.prevent>
        <el-form-item label="目标容器">
          <el-select v-if="targets.length > 1" v-model="index">
            <el-option v-for="(target, i) in targets" :key="i" :value="i" :label="target.label" />
          </el-select>
          <span v-else>{{ targets[0]?.label }}</span>
        </el-form-item>
        <el-form-item label="挂载目录" :error="problem">
          <el-input v-model="path" placeholder="/etc/tls" maxlength="255">
            <template #append>只读</template>
          </el-input>
        </el-form-item>
      </el-form>
      <div v-if="change && typeof change !== 'string'" class="tls-preview">
        <div>{{ change.volume ? '新增卷' : '复用卷' }} <strong>{{ change.mount.name }}</strong>，挂载到 {{ change.mount.mountPath }}</div>
        <div>目录包含 tls.crt、tls.key{{ cert?.hasCa ? '、ca.crt' : '' }}。请在应用中配置证书路径。</div>
        <div>cert-manager 会自动续期。请配置应用热加载，或在续期后手动滚动重启工作负载。</div>
      </div>
      <div v-else-if="rows.length" class="secondary">选择已就绪的证书后，系统会将整个 Secret 只读挂载到目标目录。请先确认该目录中没有需要保留的文件。</div>
    </template>
    <template #footer>
      <el-button @click="open = false">取消</el-button>
      <el-button type="primary" :disabled="!change || !!problem || loading || disabled" @click="apply">添加挂载</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.tls-toolbar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.tls-table :deep(.el-radio) { margin: 0; height: auto; max-width: 100%; white-space: normal; }
.tls-table :deep(.el-radio__label) { overflow-wrap: anywhere; line-height: 1.5; min-width: 0; }
.tls-fields { margin-top: 20px; }
.tls-fields :deep(.el-form-item) { margin-bottom: 24px; }
.secondary { font-size: 12px; color: var(--text-3); line-height: 1.6; }
.tls-preview { padding: 12px 14px; background: var(--el-fill-color-light); border-radius: 6px; font-size: 13px; line-height: 1.8; overflow-wrap: anywhere; }
</style>

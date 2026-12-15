<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { CertificateIssue, CertificateQuery, CertificateStatus, CertificateView } from '@/api/certificates'
import { issueError, splitNames } from '@/utils/certificates'
import { appendDnsNames, type CertificateNames, type DnsSource } from '@/utils/certificateDns'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import CertificateDnsPicker from './CertificateDnsPicker.vue'

const props = defineProps<{
  query: CertificateQuery
  view: CertificateView
  platform: boolean
  row: CertificateStatus | null
  busy: boolean
}>()
const emit = defineEmits<{ close: []; save: [CertificateIssue] }>()
const { row, view, platform } = props
const policy = platform ? undefined : (view.policy ?? null)
const name = ref(row?.name ?? '')
const secret = ref(row?.secretName ?? '')
const dns = ref(row?.dnsNames?.join('\n') ?? '')
const ips = ref(row?.ipAddresses?.join('\n') ?? '')
const issuerRef = platform ? row : policy
const selected = ref(issuerRef ? issuerRef.issuerKind + '/' + issuerRef.issuerName : '')
const issuer = computed(() => view.issuers.find(i => i.kind + '/' + i.name === selected.value))
const duration = ref(row?.durationDays ?? Math.min(90, policy?.maxDurationDays ?? 90))
const renew = ref(row?.renewBeforeDays ?? Math.min(30, Math.floor(duration.value / 3) || 1))
const rotate = ref(row?.rotateKey ?? true)

const perm = usePermission()
const tenantId = computed(() => platform ? '' : perm.currentTenant?.tenantId || '')
const dnsSource = ref<DnsSource>()
const sources = computed(() => {
  const result: { key: DnsSource; label: string }[] = []
  if (!perm.has(apiCodes.serviceList) || (!platform && !tenantId.value)) return result
  if (perm.has(apiCodes.applicationRead)) result.push({ key: 'app', label: '从应用' })
  if (perm.has(apiCodes.workloadList)) result.push({ key: 'workload', label: '从工作负载' })
  result.push({ key: 'service', label: '从 Service ' })
  return result
})

function applySelection(additions: string[], names?: CertificateNames): void {
  if (!row && names) {
    name.value = names.name
    secret.value = names.secretName
  }
  if (additions.length) dns.value = appendDnsNames(dns.value, additions)
  dnsSource.value = undefined
}

function save(): void {
  if (!issuer.value?.ready) { ElMessage.warning('请选择已就绪的签发者'); return }
  const body: CertificateIssue = {
    ...props.query, name: name.value.trim(), secretName: secret.value.trim() || name.value.trim(),
    issuerKind: issuer.value.kind, issuerName: issuer.value.name, dnsNames: splitNames(dns.value),
    ipAddresses: splitNames(ips.value), durationDays: duration.value, renewBeforeDays: renew.value,
    rotateKey: rotate.value, ...(row ? { resourceVersion: row.resourceVersion } : {}),
  }
  const problem = issueError(body, policy)
  if (problem) { ElMessage.warning(problem); return }
  emit('save', body)
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body width="min(660px, 94vw)" top="6vh" :close-on-click-modal="false"
             :title="(row ? '编辑证书' : '申请证书') + ' · ' + query.namespace" @close="emit('close')">
    <el-form label-width="116px" :disabled="busy" @submit.prevent>
      <el-form-item v-if="!row && sources.length" label="快速填写">
        <div class="fill-sources">
          <el-button v-for="item in sources" :key="item.key" type="primary" plain
                     @click="dnsSource = item.key">{{ item.label }}填写</el-button>
        </div>
        <div class="form-tip">按所选 Service 补齐证书和 Secret 名称，追加 DNS，保留已填内容。</div>
      </el-form-item>
      <el-form-item label="证书名称" required>
        <el-input v-model.trim="name" :disabled="!!row" placeholder="Certificate 名称" maxlength="253" />
      </el-form-item>
      <el-form-item label="Secret 名称">
        <el-input v-model.trim="secret" :disabled="!!row" :placeholder="name || '默认与证书同名，创建后不可修改'" maxlength="253" />
      </el-form-item>
      <el-form-item label="签发者" required>
        <el-select v-model="selected" filterable :disabled="!platform" placeholder="选择已就绪的签发者">
          <el-option v-for="i in view.issuers" :key="i.kind + '/' + i.name" :value="i.kind + '/' + i.name"
                     :disabled="!i.ready" :label="i.kind + '/' + i.name + ' · ' + i.type + (i.ready ? '' : '（未就绪）')" />
        </el-select>
        <div v-if="issuer && !issuer.ready" class="form-tip">{{ issuer.message || '签发者未就绪' }}</div>
      </el-form-item>
      <el-form-item label="DNS 名称">
        <el-input v-model="dns" type="textarea" :autosize="{ minRows: 2, maxRows: 5 }" placeholder="每行一个，例如 api.example.com" />
        <div v-if="row && sources.length" class="dns-sources">
          <el-button v-for="item in sources" :key="item.key" type="primary" link
                     @click="dnsSource = item.key">{{ item.label }}添加</el-button>
        </div>
      </el-form-item>
      <el-form-item label="IP 地址">
        <el-input v-model="ips" type="textarea" :rows="2" placeholder="每行一个，支持 IPv4 和 IPv6" />
        <div class="form-tip">DNS 和 IP 至少填一项，均不带协议、端口和路径。</div>
      </el-form-item>
      <el-form-item label="有效期" required>
        <el-input-number v-model="duration" :min="2" :max="policy?.maxDurationDays ?? 3650" :precision="0" />　天
      </el-form-item>
      <el-form-item label="提前续期" required>
        <el-input-number v-model="renew" :min="1" :max="Math.max(1, duration - 1)" :precision="0" />　天
      </el-form-item>
      <el-form-item label="续期更换私钥"><el-switch v-model="rotate" /></el-form-item>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button type="primary" :loading="busy" @click="save">{{ row ? '保存修改' : '提交申请' }}</el-button>
    </template>
  </el-dialog>
  <CertificateDnsPicker v-if="dnsSource && sources.some(item => item.key === dnsSource)" :source="dnsSource"
                        :query="query" :tenant-id="tenantId" :policy="policy" :existing="dns"
                        :new-names="row ? undefined : { name, secretName: secret }"
                        @close="dnsSource = undefined" @add="applySelection" />
</template>

<style scoped>
.fill-sources, .dns-sources { display: flex; flex-wrap: wrap; gap: 8px; }
.fill-sources .el-button, .dns-sources .el-button { margin: 0; }
.dns-sources { column-gap: 18px; margin-top: 8px; }
.dns-sources .el-button { padding: 0; font-size: 13px; }
.form-tip { width: 100%; color: var(--text-3); font-size: 12px; line-height: 1.6; margin-top: 6px; }
</style>

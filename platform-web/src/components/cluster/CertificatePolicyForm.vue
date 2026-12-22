<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import type { CertificatePolicy, CertificateQuery, CertificateView } from '@/api/certificates'
import { policyError, splitNames } from '@/utils/certificates'

const props = defineProps<{ query: CertificateQuery; view: CertificateView; busy: boolean; blocked: boolean }>()
const emit = defineEmits<{ save: [CertificatePolicy] }>()
const policy = props.view.policy
const selected = ref(policy?.issuerName ? policy.issuerKind + '/' + policy.issuerName : '')
const issuers = computed(() => props.view.issuers.filter(i => i.type !== 'SelfSigned'))
const dns = ref(policy?.dnsPatterns?.join('\n') ?? '')
const ips = ref(policy?.ipAddresses?.join('\n') ?? '')
const wildcard = ref(policy?.allowWildcard ?? false)
const duration = ref(policy?.maxDurationDays || 90)

function save(enabled: boolean): void {
  const issuer = issuers.value.find(i => i.kind + '/' + i.name === selected.value)
  if (enabled && !issuer?.ready) { ElMessage.warning('请选择已就绪的签发者'); return }
  const body: CertificatePolicy = {
    ...props.query, enabled, issuerName: issuer?.name ?? '', issuerKind: issuer?.kind ?? 'ClusterIssuer',
    dnsPatterns: splitNames(dns.value), ipAddresses: splitNames(ips.value),
    maxDurationDays: duration.value, allowWildcard: wildcard.value,
  }
  const problem = policyError(body)
  if (problem) { ElMessage.warning(problem); return }
  emit('save', !enabled && policy ? { ...policy, ...props.query, enabled } : body)
}
</script>

<template>
  <div class="policy">
    <el-alert type="info" :closable="false" show-icon :title="'租户签发授权 · ' + query.namespace + (policy?.enabled ? '（已启用）' : '（未启用）')">
      仅可授权已分配租户的命名空间。启用时平台会配置 Kubernetes ValidatingAdmissionPolicy，限制通过其他方式写入 cert-manager 资源。撤销授权后已有证书仍会自动续期，准入保护也会保留。
      <p>策略只保护当前命名空间。使用 ClusterIssuer 时，请另行限制其他命名空间对该签发者的访问。</p>
    </el-alert>
    <el-form label-width="138px" :disabled="busy" @submit.prevent>
      <el-form-item label="授权签发者" required>
        <el-select v-model="selected" filterable placeholder="选择已就绪的签发者，建议使用 ClusterIssuer">
          <el-option v-for="i in issuers" :key="i.kind + '/' + i.name" :value="i.kind + '/' + i.name" :disabled="!i.ready"
                     :label="i.kind + '/' + i.name + ' · ' + i.type + (i.ready ? '' : '（未就绪）')" />
        </el-select>
      </el-form-item>
      <el-form-item label="允许的 DNS">
        <el-input v-model="dns" type="textarea" :rows="3" placeholder="每行一个，例如 api.example.com 或 *.example.com" />
        <div class="hint">*.example.com 只匹配一层子域名。留空表示不允许申请 DNS 名称。</div>
      </el-form-item>
      <el-form-item label="允许通配符证书">
        <el-switch v-model="wildcard" />
        <span class="hint">允许申请与已授权通配符规则相同的证书</span>
      </el-form-item>
      <el-form-item label="允许的 IP">
        <el-input v-model="ips" type="textarea" :rows="2" placeholder="每行一个完整 IP 地址，留空禁止申请 IP" />
      </el-form-item>
      <el-form-item label="最长有效期" required>
        <el-input-number v-model="duration" :min="2" :max="3650" :precision="0" />　天
      </el-form-item>
      <el-form-item>
        <el-button type="primary" :loading="busy" :disabled="blocked" @click="save(true)">{{ policy?.enabled ? '保存策略' : '启用策略' }}</el-button>
        <el-button v-if="policy?.enabled" type="danger" plain @click="save(false)">撤销授权</el-button>
      </el-form-item>
    </el-form>
  </div>
</template>

<style scoped>
.policy { max-width: 760px; }
.el-form { margin-top: 24px; }
.hint { color: var(--text-3); font-size: 12px; }
.el-switch + .hint { margin-left: 10px; }
</style>

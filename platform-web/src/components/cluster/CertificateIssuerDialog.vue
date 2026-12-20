<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { CertificateQuery, CertificateView, IssuerSetup } from '@/api/certificates'
import { validResourceName } from '@/utils/certificates'

const props = defineProps<{ query: CertificateQuery; view: CertificateView; busy: boolean }>()
const emit = defineEmits<{ close: []; save: [IssuerSetup] }>()
const form = reactive<IssuerSetup>({
  ...props.query, kind: props.view.localCaBlockedReason ? 'ClusterIssuer' : 'Issuer',
  type: 'Bootstrap', name: '', secretName: '',
})
const confirmed = ref(false)
const cluster = computed(() => form.kind === 'ClusterIssuer')
const target = computed(() => cluster.value ? props.view.clusterResourceNamespace : props.query.namespace)
const ca = computed(() => cluster.value && form.type !== 'SelfSigned' ? props.view.clusterCa : null)
const blocked = computed(() => form.type === 'SelfSigned' ? null
  : cluster.value ? ca.value?.blockedReason : props.view.localCaBlockedReason)
const disabled = computed(() => !!blocked.value || (!!ca.value?.binding && !confirmed.value))
watch([() => form.kind, () => form.type, () => ca.value?.binding], () => { confirmed.value = false })

function submit(): void {
  if (props.busy || disabled.value) return
  if (!validResourceName(form.name) || (form.type === 'Bootstrap' && form.name.length > 50)) {
    ElMessage.warning('请填写有效的 DNS 子域名，初始化内部 CA 时名称最多 50 个字符')
    return
  }
  if (form.type === 'CA' && !validResourceName(form.secretName)) {
    ElMessage.warning('请填写有效的 CA Secret 名称')
    return
  }
  emit('save', {
    ...form, secretName: form.type === 'CA' ? form.secretName : '',
    caBinding: confirmed.value ? ca.value?.binding : undefined,
  })
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body width="min(620px, 94vw)" :close-on-click-modal="false"
             title="新建签发者" @close="emit('close')">
    <el-form label-width="122px" :disabled="busy" @submit.prevent>
      <el-form-item label="适用范围">
        <el-radio-group v-model="form.kind">
          <el-radio-button value="Issuer">当前命名空间</el-radio-button>
          <el-radio-button value="ClusterIssuer">集群</el-radio-button>
        </el-radio-group>
      </el-form-item>
      <el-form-item label="签发者名称" required>
        <el-input v-model.trim="form.name" :placeholder="form.kind + ' 名称'" maxlength="253" />
      </el-form-item>
      <el-form-item label="签发方式">
        <el-select v-model="form.type">
          <el-option value="Bootstrap" label="初始化内部根 CA" />
          <el-option value="CA" label="使用已有 CA Secret" />
          <el-option value="SelfSigned" label="自签名（SelfSigned）" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="form.type === 'CA'" required label="CA Secret">
        <el-input v-model.trim="form.secretName" :placeholder="'输入 ' + target + ' 下已有的 CA Secret 名称'" maxlength="253" />
      </el-form-item>
    </el-form>
    <el-alert v-if="form.type === 'SelfSigned'" type="info" :closable="false"
              title="自签名适用于测试，不能用作租户授权的签发者。" />
    <el-alert v-else-if="blocked" type="error" :closable="false" show-icon
              :title="'无法在 ' + target + ' 中使用 CA 密钥'" :description="blocked" />
    <template v-else>
      <el-alert :type="ca?.binding ? 'warning' : 'info'" :closable="false" show-icon
                :title="ca?.binding ? 'CA 密钥保存在 ' + target + '，归属租户「' + ca.tenantName + '」' : 'CA 密钥保存在 ' + target">
        <p v-if="form.type === 'Bootstrap'">cert-manager 将生成根证书和私钥，写入 Secret「{{ form.name || '签发者名称' }}-root」。</p>
        <p v-else>已有 Secret 需包含 CA 证书和对应私钥。首次搭建可选择「初始化内部根 CA」。</p>
        <p v-if="ca?.binding">能读取 Secret 或部署 Pod 的人员可能取得 CA 私钥。请核对权限。</p>
      </el-alert>
      <el-checkbox v-if="ca?.binding" v-model="confirmed" class="confirm-storage" :disabled="busy">
        确认 {{ target }} 仅供平台管理，业务用户无法访问 CA 私钥
      </el-checkbox>
    </template>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button type="primary" :disabled="disabled" :loading="busy" @click="submit">创建签发者</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.confirm-storage { margin-top: 14px; height: auto; white-space: normal; }
.confirm-storage :deep(.el-checkbox__label) { line-height: 1.6; overflow-wrap: anywhere; }
</style>

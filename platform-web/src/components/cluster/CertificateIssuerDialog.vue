<script setup lang="ts">
import { computed, reactive } from 'vue'
import { ElMessage } from 'element-plus'
import type { CertificateQuery, IssuerSetup } from '@/api/certificates'
import { validResourceName } from '@/utils/certificates'

const props = defineProps<{ query: CertificateQuery; clusterResourceNamespace: string; busy: boolean }>()
const emit = defineEmits<{ close: []; save: [IssuerSetup] }>()
const form = reactive<IssuerSetup>({ ...props.query, kind: 'Issuer', type: 'CA', name: '', secretName: '' })
const target = computed(() => form.kind === 'ClusterIssuer' ? props.clusterResourceNamespace : props.query.namespace)
function submit(): void {
  if (!validResourceName(form.name) || (form.type === 'Bootstrap' && form.name.length > 50)) {
    ElMessage.warning('请填写有效的 DNS 子域名，初始化内部 CA 时名称最多 50 个字符')
    return
  }
  if (form.type === 'CA' && !validResourceName(form.secretName)) {
    ElMessage.warning('请填写有效的 CA Secret 名称')
    return
  }
  emit('save', { ...form, secretName: form.type === 'CA' ? form.secretName : '' })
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
          <el-option value="CA" label="使用已有 CA Secret" />
          <el-option value="Bootstrap" label="初始化内部根 CA" />
          <el-option value="SelfSigned" label="自签名（SelfSigned）" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="form.type === 'CA'" required label="CA Secret">
        <el-input v-model.trim="form.secretName" :placeholder="'输入 ' + target + ' 下已有的 CA Secret 名称'" maxlength="253" />
      </el-form-item>
    </el-form>
    <el-alert v-if="form.type === 'SelfSigned'" type="info" :closable="false"
              title="自签名适用于测试，不能用作租户授权的签发者。" />
    <el-alert v-else type="warning" :closable="false" show-icon
              :title="'CA 私钥所在命名空间为 ' + target + '，该空间不能分配给租户。'">
      <p v-if="form.type === 'Bootstrap'">
        将在此生成根证书、私钥和辅助签发者。提交后请刷新查看签发者状态。若创建过程意外中断，可使用相同名称继续初始化。
      </p>
      <p v-else>请确认已有 Secret 包含 CA 证书和对应私钥。为租户业务签发时建议使用 ClusterIssuer。</p>
    </el-alert>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button type="primary" :loading="busy" @click="submit">创建签发者</el-button>
    </template>
  </el-dialog>
</template>

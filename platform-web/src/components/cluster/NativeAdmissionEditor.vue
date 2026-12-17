<script setup lang="ts">
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { clusterApi } from '@/api'
import type { NativeChange, NativeEntry, NativeKind, NativePreview, NativeSpec } from '@/types'
import { formSpec, validateSpec, type NativeForm } from '@/utils/nativeAdmission'
import NativeAdmissionGuide from './NativeAdmissionGuide.vue'
import YamlBlock from '@/components/YamlBlock.vue'

const props = defineProps<{
  clusterId: string
  row?: NativeEntry
  kind: NativeKind
  policies: NativeEntry[]
  policyName?: string
}>()
const emit = defineEmits<{ close: []; changed: [] }>()
const binding = props.kind === 'ValidatingAdmissionPolicyBinding'
const label = binding ? '绑定' : '策略'
const name = ref(props.row?.name ?? '')
const advanced = ref(!!props.row)
const raw = ref(JSON.stringify(props.row?.spec ?? {}, null, 2))
const busy = ref(false)
const confirmation = ref('')
const checked = ref<{ request: NativeChange; result: NativePreview }>()
const verbs = { CREATE: '创建', UPDATE: '更新', DELETE: '删除' }
const form = reactive<NativeForm>({
  group: '', version: 'v1', resource: 'pods', operations: ['CREATE', 'UPDATE'],
  expression: '', message: '', failurePolicy: 'Fail',
  policyName: props.policyName || '', actions: ['Warn', 'Audit'], namespace: '',
})
function toJson() {
  raw.value = JSON.stringify(formSpec(form, binding), null, 2)
  advanced.value = true
}
function readSpec(): NativeSpec {
  if (advanced.value) return JSON.parse(raw.value)
  if (binding && !form.namespace.trim()) throw Error('请指定目标命名空间')
  if (!binding && (!form.version.trim() || !form.resource.trim() || !form.operations.length || !form.expression.trim())) {
    throw Error('请填写版本、资源、操作和 CEL 表达式')
  }
  return formSpec(form, binding)
}
async function preview(remove = false) {
  if (!name.value.trim()) return ElMessage.warning('请填写' + label + '名称')
  const request: NativeChange = {
    clusterId: props.clusterId, kind: props.kind, name: name.value.trim(),
    action: remove ? 'DELETE' : props.row ? 'UPDATE' : 'CREATE',
    uid: props.row?.uid, resourceVersion: props.row?.resourceVersion,
  }
  if (!remove) {
    try {
      request.spec = readSpec()
      const error = validateSpec(request.spec, binding)
      if (error) return ElMessage.warning(error)
    } catch (e) {
      return ElMessage.warning(e instanceof SyntaxError ? 'spec JSON 格式错误' : (e as Error).message)
    }
  }
  busy.value = true
  confirmation.value = ''
  try {
    checked.value = { request, result: await clusterApi.previewPolicy(request) }
  } catch { /* API 统一提示，保留输入 */ } finally { busy.value = false }
}
async function submit() {
  if (!checked.value || confirmation.value !== checked.value.request.name || busy.value) return
  busy.value = true
  try {
    const { request, result } = checked.value
    await clusterApi.changePolicy({ ...request, previewId: result.previewId, confirmation: confirmation.value })
    ElMessage.success(label + '变更已提交')
    emit('changed')
  } catch {
    checked.value = undefined
  } finally { busy.value = false }
}
</script>

<template>
  <el-dialog :model-value="true" :title="(checked ? '确认' + verbs[checked.request.action] : row ? '维护' : '新建') + label"
    append-to-body width="min(760px, 94vw)" :close-on-click-modal="false" :show-close="!busy"
    :close-on-press-escape="!busy" @close="emit('close')">
    <template v-if="checked">
      <el-alert v-if="checked.request.action === 'DELETE'" type="warning" :closable="false"
        :title="binding ? '删除后此绑定将停止执行，其他绑定保持不变。' : '将删除以下策略。'" />
      <el-alert v-else :type="checked.result.deny ? 'error' : 'info'" :closable="false"
        :title="checked.result.deny ? '含 Deny 动作，校验失败时可能拒绝匹配的请求。' : '请核对匹配范围及动作。'"
        :description="binding ? '' : checked.result.bindings.length ? '关联绑定 · ' + checked.result.bindings.join('、') : '当前无关联绑定，策略暂不执行。'" />
      <p>API Server 预检通过。预检只验证此次配置变更，实际业务请求仍需单独测试。</p>
      <div class="preview"><YamlBlock :yaml="checked.result.yaml" /></div>
      <p>输入 <strong>{{ checked.request.name }}</strong> 确认{{ verbs[checked.request.action] }}</p>
      <el-input v-model="confirmation" :disabled="busy" placeholder="输入完整资源名称" />
    </template>
    <el-form v-else label-width="122px" :disabled="busy" @submit.prevent>
      <el-form-item :label="label + '名称'" required>
        <el-input v-model="name" :disabled="!!row" maxlength="253" placeholder="例如 require-app-label.example.com" />
      </el-form-item>
      <el-form-item v-if="advanced" label="spec（JSON）" required>
        <el-input v-model="raw" type="textarea" :rows="17" spellcheck="false" />
        <div class="hint">填写完整 spec，保留需要的字段。名称与元数据由平台维护。</div>
      </el-form-item>
      <template v-else-if="binding">
        <el-form-item label="关联策略" required>
          <el-select v-model="form.policyName" filterable placeholder="请选择策略">
            <el-option v-for="item in policies" :key="item.uid" :label="item.name" :value="item.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="命名空间" required>
          <el-input v-model="form.namespace" placeholder="输入一个命名空间的完整名称" />
          <div class="hint">只匹配该命名空间内、同时满足策略条件的资源。</div>
        </el-form-item>
        <el-form-item label="校验失败动作" required>
          <el-checkbox-group v-model="form.actions">
            <el-checkbox value="Warn" :disabled="form.actions.includes('Deny')">告警 Warn</el-checkbox>
            <el-checkbox value="Audit">审计 Audit</el-checkbox>
            <el-checkbox value="Deny" :disabled="form.actions.includes('Warn')">拒绝 Deny</el-checkbox>
          </el-checkbox-group>
          <div class="hint">开启拒绝前先取消告警。审计记录取决于集群审计配置。</div>
        </el-form-item>
      </template>
      <template v-else>
        <el-form-item label="API 组"><el-input v-model="form.group" placeholder="核心组留空，例如 Deployment 填 apps" /></el-form-item>
        <el-form-item label="API 版本" required><el-input v-model="form.version" /></el-form-item>
        <el-form-item label="资源" required>
          <el-input v-model="form.resource" placeholder="例如 pods 或 deployments" />
          <div class="hint">仅匹配命名空间级资源。集群级资源或多条规则请使用 JSON 编辑。</div>
        </el-form-item>
        <el-form-item label="操作" required>
          <el-checkbox-group v-model="form.operations">
            <el-checkbox value="CREATE">创建</el-checkbox><el-checkbox value="UPDATE">更新</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
        <el-form-item label="CEL 表达式" required>
          <el-input v-model="form.expression" type="textarea" :rows="3" placeholder="例如 has(object.metadata.labels) && 'app' in object.metadata.labels" />
          <div class="hint">表达式返回 true 时通过校验。 <NativeAdmissionGuide /></div>
        </el-form-item>
        <el-form-item label="失败提示"><el-input v-model="form.message" placeholder="例如 请填写 app 标签" /></el-form-item>
        <el-form-item label="执行出错时">
          <el-radio-group v-model="form.failurePolicy">
            <el-radio value="Fail">按绑定动作处理</el-radio><el-radio value="Ignore">忽略错误</el-radio>
          </el-radio-group>
        </el-form-item>
      </template>
      <el-form-item v-if="!advanced"><el-button link type="primary" @click="toJson">转为 JSON 编辑完整 spec</el-button></el-form-item>
    </el-form>
    <template #footer>
      <template v-if="checked">
        <el-button :disabled="busy" @click="checked = undefined">返回编辑</el-button>
        <el-button :type="checked.request.action === 'DELETE' || checked.result.deny ? 'danger' : 'primary'"
          :loading="busy" :disabled="confirmation !== checked.request.name" @click="submit">确认{{ verbs[checked.request.action] }}</el-button>
      </template>
      <template v-else>
        <el-button v-if="row" class="remove" type="danger" plain :disabled="busy" @click="preview(true)">预检删除</el-button>
        <el-button :disabled="busy" @click="emit('close')">取消</el-button>
        <el-button type="primary" :loading="busy" @click="preview()">预检变更</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint, p { color: var(--el-text-color-secondary); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.hint { width: 100%; margin-top: 5px; }
.preview { max-height: 42vh; overflow: auto; }
strong { color: var(--el-text-color-primary); }
.remove { float: left; }
</style>

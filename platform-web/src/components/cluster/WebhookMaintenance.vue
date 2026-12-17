<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { clusterApi } from '@/api'
import type { AdmissionWebhook, WebhookChange, WebhookPreview } from '@/types'
import { webhookTypeLabels } from '@/utils/webhookStatus'
import YamlBlock from '@/components/YamlBlock.vue'

const props = defineProps<{ clusterId: string; row: AdmissionWebhook; canManage: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const row = props.row
// 父组件按集群、UID、资源版本及条目名重新挂载，确认期间始终使用同一快照。
const target = {
  clusterId: props.clusterId, configuration: row.configuration, type: row.type,
  name: row.name, uid: row.uid, resourceVersion: row.resourceVersion,
}
const preview = ref<WebhookPreview>()
const loading = ref(false)
const editing = ref(false)
const saving = ref(false)
const yamlVisible = ref(false)
const titles = { PAUSE: '临时停用', RESUME: '恢复', UPDATE: '修改策略', CLEANUP: '清理残留' }
const action = ref<WebhookChange['action']>('UPDATE')
const failure = ref(row.failurePolicy)
const timeout = ref(row.timeoutSeconds)
const confirmation = ref('')
const scope = computed(() => {
  const data = preview.value
  if (!data) return ''
  const list = data.namespaces
  const ns = list == null ? '命名空间查询受阻' : list.length ? '候选命名空间（' + list.length + '）' + list.join('、') : '无候选命名空间'
  return data.clusterScope ? '可能匹配集群级资源。' + ns : ns
})
const impact = computed(() => row.rules.map(r => r.operations.join('、') + ' ' + r.resources.join('、')).join(' · ') || '无匹配规则')
const valid = computed(() => props.canManage && !row.protectedHook && !!preview.value && !!row.uid
  && !!row.resourceVersion && confirmation.value === row.name
  && (action.value !== 'UPDATE' || (Number.isInteger(timeout.value) && timeout.value >= 1 && timeout.value <= 30
    && (failure.value !== row.failurePolicy || timeout.value !== row.timeoutSeconds))))

async function load() {
  loading.value = true
  try {
    preview.value = await clusterApi.webhookPreview(target)
  } catch {
    preview.value = undefined
  } finally {
    loading.value = false
  }
}
onMounted(load)
function open(next: WebhookChange['action']) {
  action.value = next
  failure.value = row.failurePolicy
  timeout.value = row.timeoutSeconds
  confirmation.value = ''
  editing.value = true
}
async function submit() {
  if (saving.value || !valid.value) return
  saving.value = true
  try {
    await clusterApi.changeWebhook({
      ...target, action: action.value, confirmation: confirmation.value,
      ...(action.value === 'UPDATE' ? { failurePolicy: failure.value, timeoutSeconds: timeout.value } : {}),
    })
    ElMessage.success('Webhook 变更已提交')
    editing.value = false
    emit('changed')
  } catch {
    // 网络中断时写入结果可能未知。重新取得实况后再决定是否重试。
    editing.value = false
    emit('changed')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <section class="maintenance" v-loading="loading">
    <div class="heading">
      <h3>影响范围</h3>
      <el-tag v-if="row.paused" type="warning">已停用</el-tag>
      <el-button v-if="preview" link type="primary" @click="yamlVisible = true">查看 YAML</el-button>
    </div>
    <template v-if="preview">
      <p class="scope">{{ scope }}</p>
      <p class="hint">依据规则作用域和命名空间选择器估算。具体请求还受资源类型、对象选择器及附加条件限制。</p>
      <p v-if="row.protectedHook" class="hint">由平台 GPU 准入流程维护，请在对应命名空间管理。</p>
      <div v-else-if="canManage" class="actions">
        <el-button @click="open('UPDATE')">修改策略</el-button>
        <el-button v-if="row.paused" type="primary" plain @click="open('RESUME')">恢复</el-button>
        <el-button v-else type="warning" plain @click="open('PAUSE')">临时停用</el-button>
        <el-button v-if="row.status === 'MISSING_SERVICE'" type="danger" plain @click="open('CLEANUP')">清理残留</el-button>
      </div>
    </template>
    <p v-else-if="!loading" class="hint">无法获取最新配置，请刷新列表后重新查看。</p>
  </section>
  <el-dialog v-model="yamlVisible" title="当前 Webhook · 只读 YAML" width="min(880px, 94vw)" append-to-body>
    <p class="hint">仅展示当前条目。已隐藏 CA、回调路径、请求参数和条件表达式，不能用于恢复配置。</p>
    <YamlBlock v-if="preview && yamlVisible" :yaml="preview.yaml" />
  </el-dialog>
  <el-dialog v-model="editing" :title="titles[action] + ' · ' + row.name" width="min(650px, 94vw)" append-to-body
    :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving">
    <div v-if="preview" class="confirm">
      <el-alert :type="action === 'CLEANUP' ? 'error' : 'warning'" :closable="false" show-icon>
        <template #title>
          <template v-if="action === 'PAUSE'">停用后将跳过此条目的{{ row.type === 'Validating' ? '校验' : '自动变更' }}。停用持续到手动恢复，请安排恢复时间。</template>
          <template v-else-if="action === 'RESUME'">恢复后匹配请求会重新调用此 Webhook。请先确认回调可用，避免阻塞资源操作。</template>
          <template v-else-if="action === 'CLEANUP'">
            {{ preview.hookCount === 1 ? '这是唯一条目，将删除整份配置。' : '将移除此条目，保留同一配置中的其他条目。' }}
            操作不可撤销。Service 缺失也可能是临时故障，请先确认组件已经卸载。
          </template>
          <template v-else>回调异常时，Fail 会拒绝请求，Ignore 会跳过此条目。超时过长可能拖慢资源操作。</template>
        </template>
      </el-alert>
      <p>{{ webhookTypeLabels[row.type] }} · {{ row.configuration }} · {{ row.target }}</p>
      <p class="scope">{{ impact }}<br />{{ scope }}</p>
      <p class="hint">组件或 Operator 可能自动覆盖手工修改。当前策略为 {{ row.failurePolicy }}，超时 {{ row.timeoutSeconds }} 秒。</p>
      <div v-if="action === 'UPDATE'" class="settings">
        <span>失败策略</span>
        <el-radio-group v-model="failure" :disabled="saving">
          <el-radio-button value="Fail">Fail</el-radio-button>
          <el-radio-button value="Ignore">Ignore</el-radio-button>
        </el-radio-group>
        <span>超时（秒）</span>
        <el-input-number v-model="timeout" :min="1" :max="30" :precision="0" :disabled="saving" style="width: 130px" />
      </div>
      <label for="webhook-confirm">输入完整的 Webhook 名称以确认操作</label>
      <strong>{{ row.name }}</strong>
      <el-input id="webhook-confirm" v-model="confirmation" :disabled="saving" autocomplete="off" placeholder="Webhook 名称" />
    </div>
    <template #footer>
      <el-button :disabled="saving" @click="editing = false">取消</el-button>
      <el-button :type="action === 'CLEANUP' ? 'danger' : 'primary'" :disabled="!valid" :loading="saving" @click="submit">
        确认{{ titles[action] }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.maintenance { min-height: 56px; margin: 20px 0; }
.heading, .actions, .settings { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.heading h3 { margin: 0 auto 0 0; font-size: 15px; }
.actions { margin-top: 14px; }
.actions :deep(.el-button) { margin-left: 0; }
.hint { color: var(--text-3); font-size: 13px; line-height: 1.6; margin: 8px 0; }
.scope { max-height: 108px; overflow: auto; overflow-wrap: anywhere; line-height: 1.7; margin: 8px 0; }
.confirm { overflow-wrap: anywhere; line-height: 1.6; }
.confirm p { margin: 12px 0; }
.confirm strong { display: block; margin: 4px 0 8px; }
.settings { margin: 14px 0 18px; }
</style>

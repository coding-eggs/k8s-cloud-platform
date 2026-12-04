<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { applicationApi, configMapApi, pvcApi, secretApi, storageClassApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type { AppCopyItem, AppCopyStatus, ApplicationView } from '@/types'
import { errMsg } from './releaseUtil'
import { copyChecklistRows, isCopyDependency } from './applicationCopy'

const props = defineProps<{ app: ApplicationView; tenantId?: string; status: AppCopyStatus; editable: boolean }>()
const emit = defineEmits<{ dependency: [item: AppCopyItem]; edit: [item: AppCopyItem]; saved: [] }>()
const labels: Record<string, string> = {
  DEPENDENCY: '中间件依赖', EXTERNAL: '外部连接', ENTRY_PORT: '入口端口', SECRET: 'Secret',
  CONFIG_MAP: 'ConfigMap', PVC: '已有 PVC', STORAGE_CLASS: 'StorageClass', IMAGE_PULL_SECRET: '镜像拉取凭据',
  CLUSTER_TRUST_BUNDLE: '集群信任包',
  IMAGE_TAG: '镜像缺少摘要', ENV_LITERAL: '环境变量值', CONFIG_FILE: '配置文件正文', REVIEW: '环境配置',
}
const canBind = (item: AppCopyItem) => !!item.slotId && ['SECRET', 'CONFIG_MAP', 'PVC', 'STORAGE_CLASS', 'IMAGE_PULL_SECRET', 'CLUSTER_TRUST_BUNDLE'].includes(item.kind)
const rows = computed(() => copyChecklistRows(props.status.items))
const perm = usePermission()
const binding = ref<AppCopyItem>()
const visible = ref(false)
const options = ref<string[]>([])
const targetValue = ref('')
const error = ref('')
const loading = ref(false)
const saving = ref(false)
async function openBinding(item: AppCopyItem) {
  binding.value = item
  targetValue.value = ''
  options.value = []
  error.value = ''
  visible.value = true
  loading.value = true
  const ctx = { clusterId: props.app.clusterId, namespace: props.app.namespace, tenantId: props.app.tenantId ?? props.tenantId ?? '' }
  try {
    let names: string[] = []
    if (item.kind === 'PVC' && perm.has(apiCodes.pvcList)) names = (await pvcApi.list(ctx)).map(p => p.name)
    if (item.kind === 'CONFIG_MAP' && perm.has(apiCodes.configmapList)) names = (await configMapApi.list(ctx)).map(c => c.name)
    if (item.kind === 'STORAGE_CLASS' && perm.has(apiCodes.clusterManage)) names = (await storageClassApi.list(ctx)).map(s => s.name)
    if ((item.kind === 'SECRET' || item.kind === 'IMAGE_PULL_SECRET') && perm.has(apiCodes.secretList)) {
      names = (await secretApi.list(ctx)).filter(s => item.kind === 'SECRET' ||
        s.type === 'kubernetes.io/dockerconfigjson' || s.type === 'kubernetes.io/dockercfg').map(s => s.name)
    }
    if (binding.value === item) options.value = names.sort()
  } catch (e) {
    if (binding.value === item) error.value = errMsg(e, '候选资源加载失败，可填写目标名称')
  } finally {
    if (binding.value === item) loading.value = false
  }
}
async function saveBinding() {
  const item = binding.value
  if (!item?.slotId || !targetValue.value.trim() || saving.value) return
  saving.value = true
  error.value = ''
  try {
    await applicationApi.bindCopyResource({ appId: props.app.id, tenantId: props.app.tenantId ?? props.tenantId,
      serviceKey: item.serviceKey, path: item.path, slotId: item.slotId, targetValue: targetValue.value.trim() })
    visible.value = false
    ElMessage.success('目标资源已绑定')
    emit('saved')
  } catch (e) {
    error.value = errMsg(e, '绑定失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <section class="panel copy-checklist">
    <h3>复制来源与目标配置</h3>
    <p>来自 <router-link :to="`/applications/${status.sourceAppId}`">源应用 {{ status.sourceAppId }}</router-link>
      的线上版本 <strong>#{{ status.sourceReleaseNo }}</strong>，目标位置为 {{ app.clusterName || app.clusterId }} / {{ app.namespace }}。</p>
    <el-table v-if="rows.length" :data="rows" size="small">
      <el-table-column label="配置项" min-width="150">
        <template #default="{ row }">
          <strong>{{ labels[row.item.kind] || row.item.kind }}</strong>
          <div v-if="row.item.logicalName && row.item.logicalName !== labels[row.item.kind]">{{ row.item.logicalName }}</div>
          <div v-if="row.item.kind === 'DEPENDENCY'">{{ row.item.productType || '待选择类型' }}</div>
        </template>
      </el-table-column>
      <el-table-column label="服务与字段" min-width="220">
        <template #default="{ row }"><div v-for="loc in row.locations" :key="loc" class="copy-location">{{ loc }}</div></template>
      </el-table-column>
      <el-table-column label="状态" width="105">
        <template #default="{ row }">{{ row.required ? '发布前配置' : isCopyDependency(row.item) ? '可选绑定' : '建议核对' }}</template>
      </el-table-column>
      <el-table-column label="操作" width="108">
        <template #default="{ row }">
          <el-button v-if="isCopyDependency(row.item)" link type="primary" :disabled="!editable" @click="emit('dependency', row.item)">配置依赖</el-button>
          <el-button v-else-if="canBind(row.item)" link type="primary" :disabled="!editable" @click="openBinding(row.item)">绑定资源</el-button>
          <el-button v-else link type="primary" @click="emit('edit', row.item)">{{ row.item.kind === 'ENTRY_PORT' ? '配置入口' : '查看配置' }}</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog v-model="visible" title="绑定目标资源" width="min(480px, 94vw)" :close-on-click-modal="false"
               :show-close="!saving" :close-on-press-escape="!saving">
      <el-form v-if="binding" label-width="90px" :disabled="saving">
        <el-form-item label="目标位置">{{ app.clusterName || app.clusterId }} / {{ app.namespace }}</el-form-item>
        <el-form-item label="引用字段">{{ binding.serviceKey }} · {{ binding.path }}</el-form-item>
        <el-form-item :label="labels[binding.kind]" required>
          <el-select v-model="targetValue" filterable allow-create default-first-option :loading="loading" placeholder="选择或输入目标资源名称">
            <el-option v-for="name in options" :key="name" :value="name" />
          </el-select>
        </el-form-item>
      </el-form>
      <el-alert v-if="error" type="error" :title="error" :closable="false" />
      <template #footer>
        <el-button :disabled="saving" @click="visible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!targetValue.trim()" @click="saveBinding">确认绑定</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.copy-checklist { padding: 14px 16px; margin-bottom: 16px; }
.copy-checklist h3 { margin: 0; font-size: 15px; }
.copy-checklist p { margin: 8px 0 12px; color: var(--el-text-color-secondary); }
.copy-checklist a { color: var(--el-color-primary); }
.copy-location { overflow-wrap: anywhere; }
</style>

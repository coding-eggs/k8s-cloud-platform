<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { clusterCertificateApi, tenantCertificateApi } from '@/api/certificates'
import type { CertificateQuery, CertificateStatus, CertificateUsage } from '@/api/certificates'
import { fmtDate } from '@/utils/format'

const props = defineProps<{ platform: boolean; query: CertificateQuery; row: CertificateStatus }>()
defineEmits<{ close: [] }>()
const rows = ref<CertificateUsage[]>([])
const loading = ref(false)
const failed = ref(false)
let current = true
onBeforeUnmount(() => { current = false })
onMounted(load)

async function load(): Promise<void> {
  if (loading.value) return
  loading.value = true
  failed.value = false
  try {
    const api = props.platform ? clusterCertificateApi : tenantCertificateApi
    const result = await api.usages({ ...props.query, name: props.row.name })
    if (current) rows.value = result
  } catch {
    if (current) failed.value = true
  } finally {
    if (current) loading.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body width="min(940px, 94vw)" top="9vh"
             :title="'证书挂载 · ' + row.name" @close="$emit('close')">
    <div class="summary">
      <span>Secret　<strong>{{ query.namespace }}/{{ row.secretName }}</strong></span>
      <span>预计续期　{{ fmtDate(row.renewalTime) }}</span>
      <el-button size="small" :loading="loading" @click="load">刷新挂载</el-button>
    </div>
    <el-alert v-if="failed" type="warning" :closable="false" title="挂载信息读取失败，请核对工作负载和 Pod 读取权限后重试。" />
    <template v-else>
      <el-table v-loading="loading" :data="rows" max-height="380" empty-text="当前命名空间未发现工作负载挂载此 Secret">
        <el-table-column label="工作负载" min-width="184">
          <template #default="{ row: item }">
            <strong>{{ item.name }}</strong><div class="sub">{{ item.kind }}</div>
          </template>
        </el-table-column>
        <el-table-column label="应用 ID / 服务标识" min-width="160">
          <template #default="{ row: item }">
            {{ item.application || '—' }}<div v-if="item.service" class="sub">{{ item.service }}</div>
          </template>
        </el-table-column>
        <el-table-column label="容器" prop="container" min-width="132" />
        <el-table-column label="挂载路径" prop="mountPath" min-width="174" />
        <el-table-column label="挂载方式" width="138">
          <template #default="{ row: item }">
            <el-tag v-if="item.subPath" type="warning" size="small">subPath</el-tag>
            <span v-else>目录挂载</span>
          </template>
        </el-table-column>
      </el-table>
      <el-alert v-if="rows.some(item => item.subPath)" type="warning" :closable="false"
                title="subPath 挂载不会收到 Secret 文件更新。证书续期后需重建对应 Pod，建议改为目录挂载。" />
    </template>
    <p>cert-manager 续期后会更新 Secret。请确认应用已热加载新证书，或自行滚动重启服务。平台不会自动重启工作负载。</p>
    <p class="sub">依据已发布的工作负载模板和独立 Pod 查询 Secret 卷及投射卷。未发布的配置、环境变量和网关引用不在此列表中。</p>
  </el-dialog>
</template>

<style scoped>
.summary { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 24px; margin-bottom: 16px; }
.summary button { margin-left: auto; }
.sub { color: var(--text-3); font-size: 12px; }
p, .el-alert { margin-top: 14px; line-height: 1.6; }
</style>

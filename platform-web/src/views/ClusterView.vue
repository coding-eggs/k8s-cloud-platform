<script setup lang="ts">
import PageHeader from '@/components/PageHeader.vue'
import { onMounted, reactive, ref } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { ElMessage, ElMessageBox } from 'element-plus'
import { MoreFilled } from '@element-plus/icons-vue'
import { useRouter } from 'vue-router'
import { clusterApi } from '@/api'
import type { K8sCluster } from '@/types'
import { clusterVersion, probeMessage } from '@/utils/clusterVersions'
import { fmtDate } from '@/utils/format'
import { controlPlaneSchedulingChange } from '@/utils/controlPlaneScheduling'
import ClusterComparisonDialog from '@/components/cluster/ClusterComparisonDialog.vue'

import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'

const permission = usePermission()
const router = useRouter()
const loading = ref(false)
const list = ref<K8sCluster[]>([])
const comparing = ref(false)

async function load(): Promise<void> {
  loading.value = true
  try {
    list.value = await clusterApi.list()
  } finally {
    loading.value = false
  }
}

// ---- 创建 / 编辑对话框 ----
const dialogVisible = ref(false)
const saving = ref(false)
const isEdit = ref(false)
const disabledBusiness = ref(false)
const initialControlPlaneScheduling = ref<boolean>()
const controlPlaneWarning = '租户 Pod 可能占用控制面资源，也可能共用控制面出口 IP，导致仅凭 IP 难以识别 API Server 的回调。此开关不会自动为 Pod 添加容忍。'
const IP_STACKS: K8sCluster['ipStack'][] = ['IPV4', 'IPV6', 'IPV4_AND_IPV6']
const form = reactive({
  clusterId: '',
  clusterName: '',
  description: '',
  kubeconfig: '',
  version: '',
  istioVersion: '',
  calicoVersion: '',
  containerRuntime: '',
  ipStack: 'IPV4' as K8sCluster['ipStack'],
  prometheusUrl: '',
  grafanaUrl: '',
  objectStorageUrl: '',
  imageRegistryHost: '',
  imageRegistryProject: '',
  clusterRole: 'BUSINESS' as 'MANAGEMENT' | 'BUSINESS',
  allowTenantControlPlaneScheduling: false,
})

function resetForm(): void {
  form.clusterId = ''
  form.clusterName = ''
  form.description = ''
  form.kubeconfig = ''
  form.version = ''
  form.istioVersion = ''
  form.calicoVersion = ''
  form.containerRuntime = ''
  form.ipStack = 'IPV4'
  form.prometheusUrl = ''
  form.grafanaUrl = ''
  form.objectStorageUrl = ''
  form.imageRegistryHost = ''
  form.imageRegistryProject = ''
  form.clusterRole = 'BUSINESS'
  initialControlPlaneScheduling.value = undefined
  form.allowTenantControlPlaneScheduling = false
}

function openCreate(): void {
  isEdit.value = false
  disabledBusiness.value = false
  resetForm()
  dialogVisible.value = true
}

function openEdit(row: K8sCluster): void {
  isEdit.value = true
  disabledBusiness.value = row.enabled !== 1 && row.clusterRole !== 'MANAGEMENT'
  resetForm()
  form.clusterId = row.clusterId
  form.clusterName = row.clusterName
  form.description = row.description ?? ''
  form.version = row.version ?? ''
  form.istioVersion = row.istioVersion ?? ''
  form.calicoVersion = row.calicoVersion ?? ''
  form.containerRuntime = row.containerRuntime ?? ''
  form.ipStack = row.ipStack ?? 'IPV4'
  form.prometheusUrl = row.prometheusUrl ?? ''
  form.grafanaUrl = row.grafanaUrl ?? ''
  form.imageRegistryHost = row.imageRegistryHost ?? ''
  form.imageRegistryProject = row.imageRegistryProject ?? ''
  form.objectStorageUrl = row.objectStorageUrl ?? ''
  form.clusterRole = row.clusterRole ?? 'BUSINESS'
  initialControlPlaneScheduling.value = row.allowTenantControlPlaneScheduling === true
  form.allowTenantControlPlaneScheduling = initialControlPlaneScheduling.value
  // kubeconfig 留空 = 保留原值
  dialogVisible.value = true
}

function commonPayload() {
  return {
    clusterName: form.clusterName.trim(),
    description: form.description || undefined,
    version: form.version || undefined,
    istioVersion: form.istioVersion || undefined,
    calicoVersion: form.calicoVersion || undefined,
    containerRuntime: form.containerRuntime || undefined,
    ipStack: form.ipStack,
    prometheusUrl: form.prometheusUrl || undefined,
    grafanaUrl: form.grafanaUrl || undefined,
    // 空串 = 显式清空（回到「按组件安装位置推导集群内地址」），所以这里不给 undefined
    objectStorageUrl: form.objectStorageUrl.trim(),
    imageRegistryHost: form.imageRegistryHost.trim(),
    imageRegistryProject: form.imageRegistryProject.trim(),
    clusterRole: form.clusterRole,
    ...controlPlaneSchedulingChange(initialControlPlaneScheduling.value, form.allowTenantControlPlaneScheduling),
  }
}

async function submit(): Promise<void> {
  if (!form.clusterName.trim()) {
    ElMessage.warning('请输入集群名称')
    return
  }
  if (!isEdit.value && !form.kubeconfig.trim()) {
    ElMessage.warning('请粘贴 kubeconfig 内容')
    return
  }
  const payload = commonPayload()
  if (payload.allowTenantControlPlaneScheduling) {
    try {
      await ElMessageBox.confirm(
        controlPlaneWarning,
        `允许「${payload.clusterName}」的租户调度到控制面？`,
        { type: 'warning', confirmButtonText: '确认允许', cancelButtonText: '取消' },
      )
    } catch {
      return
    }
  }
  // 编辑模式下填写了 kubeconfig → 重新探测 + 加密，需确认
  if (isEdit.value && form.kubeconfig.trim()) {
    try {
      await ElMessageBox.confirm(
        '已填写新的 kubeconfig，将重新探测连通性并覆盖加密存储，继续？',
        '修改 kubeconfig',
        { type: 'warning' },
      )
    } catch {
      return
    }
  }
  saving.value = true
  try {
    if (isEdit.value) {
      await clusterApi.update({
        clusterId: form.clusterId,
        ...payload,
        kubeconfig: form.kubeconfig.trim() || undefined, // 留空 = 保留原值
      })
      ElMessage.success('已更新')
    } else {
      await clusterApi.create({
        ...payload,
        kubeconfig: form.kubeconfig,
      })
      ElMessage.success('创建成功，K8s 侧开通完成')
    }
    dialogVisible.value = false
    await load()
  } catch {
    /* 错误已由拦截器提示 */
  } finally {
    saving.value = false
  }
}

async function onToggle(row: K8sCluster, enabled: boolean): Promise<void> {
  const value = enabled ? 1 : 0
  try {
    await clusterApi.toggleEnabled(row.clusterId, value)
    row.enabled = value
    ElMessage.success(enabled ? '已启用' : '已禁用')
  } catch {
    /* 拦截器提示 */
  }
}

async function onProvision(row: K8sCluster): Promise<void> {
  try {
    await clusterApi.provision(row.clusterId)
    ElMessage.success('重新开通完成')
    await load()
  } catch {
    /* 拦截器提示 */
  }
}

const refreshingId = ref('')
async function onProbe(row: K8sCluster) {
  if (refreshingId.value) return
  refreshingId.value = row.clusterId
  try {
    const saved = await clusterApi.refreshComponents(row.clusterId)
    ElMessage(probeMessage(saved ?? []))
    await load()
  } catch {
    // 由请求拦截器显示错误
  } finally {
    refreshingId.value = ''
  }
}
async function onRefreshCapability(row: K8sCluster): Promise<void> {
  refreshingId.value = row.clusterId
  try {
    await clusterApi.refreshCapability(row.clusterId)
    ElMessage.success('集群 API 能力已刷新')
  } catch {
    /* 拦截器提示 */
  } finally {
    refreshingId.value = ''
  }
}

async function onDelete(row: K8sCluster): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确认删除集群「${row.clusterName}」？（软删除，K8s 侧对象保留）`,
      '提示',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await clusterApi.delete(row.clusterId)
    ElMessage.success('已删除')
    await load()
  } catch {
    /* 拦截器提示 */
  }
}

// ---- 行操作下拉（查看 / 编辑 / 重新开通 / 刷新能力 / 删除）----
// 启用 switch 有意保留内联：它是列表页最常用的开关，收进下拉反而多一次点击。
function goDetail(row: K8sCluster): void {
  router.push(`/clusters/detail?clusterId=${encodeURIComponent(row.clusterId)}`)
}

function onCommand(cmd: string, row: K8sCluster): void {
  switch (cmd) {
    case 'view': goDetail(row); break
    case 'edit': openEdit(row); break
    case 'provision': void onProvision(row); break
    case 'probe': void onProbe(row); break
    case 'refresh': void onRefreshCapability(row); break
    case 'delete': void onDelete(row); break
  }
}

function statusTag(status?: K8sCluster['status']): { type: 'success' | 'danger' | 'info' | 'warning'; text: string } {
  switch (status) {
    case 'CONNECTED': return { type: 'success', text: '已连接' }
    case 'ERROR': return { type: 'danger', text: '错误' }
    case 'CONNECTING': return { type: 'warning', text: '连接中' }
    default: return { type: 'info', text: status ?? '未知' }
  }
}

onMounted(load)

// 命令面板（Ctrl+K）页内功能：路由 meta.actions 的落点，条件与页面上对应按钮的禁用条件一致
usePaletteAction({
  create: { run: openCreate },
})
</script>

<template>
  <div>
    <PageHeader title="集群管理">
      <el-button :disabled="list.length < 2" @click="comparing = true">版本与配置对比</el-button>
      <el-button @click="load">刷新</el-button>
      <el-button type="primary" plain @click="router.push('/clusters/new')">新建集群</el-button>
      <el-button type="primary" @click="openCreate">接入集群</el-button>
    </PageHeader>

    <el-table v-loading="loading" :data="list" stripe>
      <el-table-column label="集群名称" min-width="140">
        <template #default="{ row }">
          <code class="res-name name-link" @click="goDetail(row)">{{ row.clusterName }}</code>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="150">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status).type">{{ statusTag(row.status).text }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="启用" width="90">
        <template #default="{ row }">
          <el-tooltip v-if="row.clusterRole === 'MANAGEMENT' && row.enabled === 1" content="管理集群不可停用">
            <span><el-switch :model-value="true" disabled aria-label="管理集群不可停用" /></span>
          </el-tooltip>
          <el-switch v-else :model-value="row.enabled === 1" @change="(v: boolean) => onToggle(row, v)" />
        </template>
      </el-table-column>
      <el-table-column label="Kubernetes 版本" min-width="155">
        <template #default="{ row }">
          <el-tooltip :content="clusterVersion(row, 'version').tip">
            <span>{{ clusterVersion(row, 'version').value ?? '—' }}</span>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column label="集群角色" width="110">
        <template #default="{ row }">
          <el-tag size="small" :type="row.clusterRole === 'MANAGEMENT' ? 'warning' : 'info'">
            {{ row.clusterRole === 'MANAGEMENT' ? '管理集群' : '业务集群' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="description" label="描述" min-width="160" show-overflow-tooltip />
      <el-table-column label="创建时间" width="160">
        <template #default="{ row }">{{ fmtDate(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column width="64" fixed="right">
        <template #default="{ row }">
          <el-dropdown trigger="click" @command="(cmd: string) => onCommand(cmd, row)">
            <el-button link type="primary" :icon="MoreFilled" :loading="refreshingId === row.clusterId" />
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="view">
                  <el-button link type="primary">查看</el-button>
                </el-dropdown-item>
                <el-dropdown-item command="edit">
                  <el-button link type="primary">编辑</el-button>
                </el-dropdown-item>
                <el-dropdown-item command="provision">
                  <el-button link type="warning">重新开通</el-button>
                </el-dropdown-item>
                <el-dropdown-item command="probe" :disabled="row.enabled !== 1 || !!refreshingId">
                  重新探测并保存版本
                </el-dropdown-item>
                <el-dropdown-item command="refresh" :disabled="!!refreshingId">
                  <el-button link type="success">刷新能力</el-button>
                </el-dropdown-item>
                <el-dropdown-item divided command="delete">
                  <el-button link type="danger">删除</el-button>
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </template>
      </el-table-column>
    </el-table>

    <ClusterComparisonDialog v-model="comparing" :clusters="list" />
    <el-dialog v-model="dialogVisible" :title="isEdit ? '编辑集群' : '接入集群'" width="680px">
      <el-form label-width="100px">
        <el-divider content-position="left">基本信息</el-divider>
        <el-form-item label="集群名称" required>
          <el-input v-model="form.clusterName" placeholder="例如 prod-cluster-1" />
        </el-form-item>
        <el-form-item label="kubeconfig" :required="!isEdit">
          <el-input
            v-model="form.kubeconfig"
            type="textarea"
            :rows="6"
            :placeholder="isEdit ? '留空 = 保留原值；填写新内容将重新探测并覆盖加密存储' : '粘贴 .kube/config 文件全部内容（将加密存储）'"
            class="kubeconfig-input"
          />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="form.description" type="textarea" :rows="2" />
        </el-form-item>

        <el-divider content-position="left">手工登记（优先展示探测结果）</el-divider>
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="集群版本">
              <el-input v-model="form.version" placeholder="例如 v1.29.0" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="容器运行时">
              <el-input v-model="form.containerRuntime" placeholder="例如 containerd" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="Istio 版本">
              <el-input v-model="form.istioVersion" placeholder="例如 1.21.0" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="Calico 版本">
              <el-input v-model="form.calicoVersion" placeholder="例如 3.27.0" />
            </el-form-item>
          </el-col>
        </el-row>

        <el-divider content-position="left">集群画像</el-divider>
        <el-form-item label="集群角色">
          <el-select v-model="form.clusterRole" style="width: 240px">
            <el-option label="业务集群（默认）" value="BUSINESS" />
            <el-option :label="disabledBusiness ? '管理集群（请先启用）' : '管理集群（平台自身所在）'" value="MANAGEMENT" :disabled="disabledBusiness" />
          </el-select>
        </el-form-item>

        <el-form-item label="租户调度">
          <el-switch v-model="form.allowTenantControlPlaneScheduling"
                     active-text="允许租户调度到控制面" aria-label="允许租户调度到控制面" />
          <el-alert v-if="form.allowTenantControlPlaneScheduling" class="control-plane-warning"
                    type="warning" :closable="false" show-icon :title="controlPlaneWarning" />
          <div v-else class="form-hint">
            租户默认不能容忍控制面污点。关闭此开关不会自动驱逐已运行的 Pod。
          </div>
        </el-form-item>

        <el-divider content-position="left">网络</el-divider>
        <el-form-item label="IP 栈">
          <el-select v-model="form.ipStack" style="width: 200px">
            <el-option v-for="s in IP_STACKS" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>

        <el-divider content-position="left">监控接入（仅记录，本监控功能不用）</el-divider>
        <el-form-item label="Prometheus">
          <el-input v-model="form.prometheusUrl" placeholder="例如 http://prometheus.monitor:9090" />
        </el-form-item>
        <el-form-item label="Grafana">
          <el-input v-model="form.grafanaUrl" placeholder="例如 http://grafana.monitor:3000" />
        </el-form-item>

        <el-divider content-position="left">镜像仓库</el-divider>
        <el-form-item label="镜像仓库地址">
          <el-input v-model="form.imageRegistryHost"
                    placeholder="留空 = 用 Harbor 组件的安装地址（如 harbor.ackcp.cloud）" />
          <div class="form-hint">
            组件/中间件的镜像从这个仓库拉。<b>一般留空</b>：按「本集群 Harbor 安装记录 →
            管理集群上的 Harbor → 平台默认」解析 —— 业务集群装不了 Harbor，会自动用管理集群那一个。
            只有要指向<u>别的</u>仓库时才填（<b>不带 http://</b>）
          </div>
        </el-form-item>
        <el-form-item label="镜像项目">
          <el-input v-model="form.imageRegistryProject" placeholder="留空 = 一上游一项目（推荐）" />
        </el-form-item>

        <el-divider content-position="left">对象存储</el-divider>
        <el-form-item label="对象存储地址">
          <el-input v-model="form.objectStorageUrl"
                    placeholder="留空 = 推导为集群内 http://seaweedfs-s3.platform-storage:8333" />
          <div class="form-hint">
            平台（platform-api → k8s-server）访问本集群 SeaweedFS S3 的地址。
            平台在集群外、或本集群够不着 ClusterIP 时填暴露后的地址（NodePort / port-forward，如
            <code>http://192.168.31.80:38333</code>）；留空则按组件安装位置推导集群内地址。
            与组件安装表单里的「S3 对外地址」是两件事：那个是给应用/其它集群用的入口。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.kubeconfig-input :deep(textarea) {
  font-family: 'Consolas', 'Monaco', monospace;
  font-size: 12px;
}
/* 集群名称可点进概览 */
.res-name { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 13px; }
.name-link { cursor: pointer; color: var(--accent); }
.name-link:hover { text-decoration: underline; }
/* 表单项下的说明文字（字段含义比标签长，放输入框下面，不挤占标签宽度） */
.control-plane-warning { margin-top: 6px; line-height: 1.5; }
.form-hint {
  width: 100%;
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-3);
}
</style>

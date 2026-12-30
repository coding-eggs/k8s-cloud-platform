<script setup lang="ts">
import ManagedOwnerTag from '@/components/ManagedOwnerTag.vue'
import { isManaged, managedReason } from '@/utils/managedResource'
import { computed, onMounted, ref, watch } from 'vue'
import { usePaletteAction } from '@/composables/usePaletteAction'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { secretApi } from '@/api'
import { certificateOf, platformCertificateSecret } from '@/utils/certificates'
import { protectedSecret } from '@/utils/secretUsage'
import type { K8sSecret } from '@/types'
import { useResourceContext } from '@/stores/context'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import { fmtDate } from '@/utils/format'
import {MoreFilled, Search} from "@element-plus/icons-vue";
import YamlBlock from '@/components/YamlBlock.vue'

const { state, ready, currentTenant, currentCluster, load } = useResourceContext()
const router = useRouter()
const route = useRoute()
const perm = usePermission()
/** 「创建 Secret」= 进入编辑器页，门禁与路由 requiresPerm 同源（只读角色没有它 → 按钮不渲染） */
const canCreate = computed(() => perm.has(pageCodes.secret.edit) && perm.has(apiCodes.secretCreate))
/** ?open=<name> 只消费一次（避免每次刷新都重新弹详情） */
let autoOpened = false

const loading = ref(false)
const list = ref<K8sSecret[]>([])
/** 名称模糊搜索（前端过滤） */
const keyword = ref('')
const filtered = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return list.value
  return list.value.filter((r) => (r.name ?? '').toLowerCase().includes(kw))
})

const ctxParams = computed(() => ({
  tenantId: state.tenantId!,
  clusterId: state.clusterId!,
  namespace: state.namespace!,
}))

async function refresh(): Promise<void> {
  if (!ready.value) return
  loading.value = true
  try {
    const request = ctxParams.value
    const result = await secretApi.list(request)
    if (request !== ctxParams.value) return
    list.value = result
    // ?open=<name>：从中间件详情等外部入口直达该 Secret 的详情抽屉；首次加载后清掉参数
    if (!autoOpened && route.query.open) {
      autoOpened = true
      const target = list.value.find((s) => s.name === route.query.open)
      if (target) await openDetail(target)
      const q = { ...route.query }
      delete q.open
      await router.replace({ query: q })
    }
  } finally {
    loading.value = false
  }
}

// ---------- 跳转编辑器（新建 / 编辑独立页） ----------
function goEditor(name: string | null): void {
  router.push(name ? `/resources/secrets/editor?name=${encodeURIComponent(name)}` : '/resources/secrets/editor')
}

/** Secret 类型 → tag 颜色 */
function typeTag(type?: string | null): 'primary' | 'success' | 'warning' | 'info' | 'danger' {
  switch (type) {
    case 'kubernetes.io/tls': return 'success'
    case 'kubernetes.io/dockerconfigjson':
    case 'kubernetes.io/dockercfg': return 'warning'
    case 'kubernetes.io/ssh-auth': return 'danger'
    case 'kubernetes.io/basic-auth':
    case 'kubernetes.io/service-account-token':
    case 'bootstrap.kubernetes.io/token': return 'primary'
    default: return 'info' // Opaque / 其它
  }
}

// ---------- 删除 ----------
async function onDelete(row: K8sSecret): Promise<void> {
  try {
    await ElMessageBox.confirm(`确认删除 Secret「${row.name}」？`, '提示', { type: 'warning' })
  } catch {
    return
  }
  try {
    await secretApi.delete(row.name, ctxParams.value)
    ElMessage.success('已删除')
    await refresh()
  } catch {
    /* 拦截器已提示 */
  }
}

// 原值只在用户主动查看时请求，关闭抽屉和切换上下文时清空。
const drawerVisible = ref(false)
const detail = ref<K8sSecret | null>(null)
const yamlText = ref('')
const detailTab = ref('data')
const canGet = computed(() => perm.has(apiCodes.secretGet))
const canYaml = computed(() => perm.has(apiCodes.secretYaml))
const canReveal = computed(() => perm.has(apiCodes.secretReveal) && detail.value?.purpose === 'GENERAL')
const plain = ref<Record<string, string> | null>(null)
const revealing = ref(false)
let requestId = 0
const detailRows = computed(() => (detail.value?.keys ?? []).map(key => ({ key, value: plain.value?.[key] })))

function clearValues() {
  requestId++
  plain.value = null
  revealing.value = false
}

async function togglePlain() {
  if (plain.value) { clearValues(); return }
  if (!canReveal.value || !detail.value || revealing.value) return
  const id = ++requestId
  revealing.value = true
  try {
    const result = await secretApi.reveal(detail.value.name, ctxParams.value)
    if (id === requestId && drawerVisible.value && canReveal.value) plain.value = result.data ?? {}
  } finally {
    if (id === requestId) revealing.value = false
  }
}

async function openDetail(row: K8sSecret): Promise<void> {
  if (!canGet.value && !canYaml.value) return
  clearValues()
  const id = requestId
  const ctx = ctxParams.value
  const result = canGet.value ? await secretApi.get(row.name, ctx) : row
  if (id !== requestId || ctx !== ctxParams.value) return
  detail.value = result
  yamlText.value = ''
  detailTab.value = canGet.value ? 'data' : 'yaml'
  drawerVisible.value = true
}

watch(drawerVisible, visible => {
  if (!visible) { clearValues(); detail.value = null; yamlText.value = '' }
}, { flush: 'sync' })
watch(canReveal, allowed => { if (!allowed) clearValues() })
watch([detailTab, drawerVisible, detail], async ([tab, visible, row]) => {
  if (tab !== 'yaml' || !visible || !row || !canYaml.value || yamlText.value) return
  clearValues()
  const ctx = ctxParams.value
  const text = await secretApi.getYaml(row.name, ctx)
  if (row === detail.value && ctx === ctxParams.value) yamlText.value = text
})

onMounted(() => {
  void load()
  void refresh()
})
watch(
  [() => [state.tenantId, state.clusterId, state.namespace], ready],
  () => {
    drawerVisible.value = false
    list.value = []
    if (ready.value) void refresh()
  },
)

const contextDesc = computed(() => {
  if (!ready.value) return '请在顶栏选择租户 / 集群 / 命名空间'
  return `${currentTenant.value?.name ?? ''} · ${currentCluster.value?.clusterName ?? ''} / ${state.namespace}`
})

// 命令面板（Ctrl+K）页内功能：路由 meta.actions 的落点，条件与页面上对应按钮的禁用条件一致
usePaletteAction({
  create: { run: () => goEditor(null), ready: () => canCreate.value && ready.value },
})
</script>

<template>
  <div>
    <PageHeader title="Secret" >
      <el-button @click="refresh" :disabled="!ready">刷新</el-button>
      <el-button v-if="canCreate" type="primary" :disabled="!ready" @click="goEditor(null)">创建 Secret</el-button>
    </PageHeader>

    <EmptyState
      v-if="ready && list.length === 0 && !loading"
      title="该命名空间下暂无 Secret"
      :description="
        canCreate
          ? '点击右上「创建 Secret」新建，或到顶栏切换上下文查看其他命名空间。'
          : '当前账号在该租户内没有创建 Secret 的权限，只能查看。'
      "
    />

    <div v-else class="panel table-panel">
      <div class="search-bar">
        <el-input v-model="keyword" placeholder="按名称搜索…" clearable :prefix-icon="Search" class="search-input" />
      </div>
      <el-table v-loading="loading || !ready" :data="filtered" stripe>
        <el-table-column label="名称" width="500">
          <template #default="{ row }">
            <code v-if="canGet || canYaml" class="res-name name-link" @click="openDetail(row)">{{ row.name }}</code>
            <code v-else class="res-name">{{ row.name }}</code>
            <el-tag v-if="platformCertificateSecret(row) || certificateOf(row)" size="small" effect="plain" class="ml-2">
              cert-manager · {{ certificateOf(row) || '托管证书' }}
            </el-tag>
            <ManagedOwnerTag v-if="!platformCertificateSecret(row)" :row="row" :cluster-id="state.clusterId" :tenant-id="state.tenantId" />
          </template>
        </el-table-column>
        <el-table-column label="类型" min-width="190">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" :type="typeTag(row.type)">{{ row.type || 'Opaque' }}</el-tag>
          </template>
        </el-table-column>

        <el-table-column label="可编辑" min-width="150">
          <template #default="{ row }">
            <el-tag v-if="platformCertificateSecret(row)" type="info">证书托管</el-tag>
            <el-tag v-else-if="row.purpose === 'REFERENCE'" type="info">仅可引用</el-tag>
            <el-tag v-else-if="protectedSecret(row)" type="info">受保护</el-tag>
            <el-tag v-else :type="row.immutable ? 'warning' : 'success'">{{ !row.immutable }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="数据项" min-width="100">
          <template #default="{ row }">{{ row.keyCount ?? 0 }} 项</template>
        </el-table-column>
        <el-table-column label="创建时间" min-width="170">
          <template #default="{ row }">{{ fmtDate(row.creationTime) }}</template>
        </el-table-column>


        <el-table-column width="64" fixed="right">
          <template #default="{ row }">
            <el-tooltip v-if="platformCertificateSecret(row)" content="由 cert-manager 维护，请通过对应证书管理" placement="top">
              <el-button link :icon="MoreFilled" disabled />
            </el-tooltip>
            <el-dropdown v-else-if="!protectedSecret(row)" trigger="click">
              <el-button link type="primary" :icon="MoreFilled" />
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="isManaged(row)" disabled>{{ managedReason(row) }}</el-dropdown-item>
                  <el-dropdown-item :disabled="isManaged(row) || !perm.has(pageCodes.secret.edit) || !perm.has(apiCodes.secretUpdate)" @click="goEditor(row.name)">编辑</el-dropdown-item>
                  <el-dropdown-item divided :disabled="isManaged(row) || !perm.has(apiCodes.secretDelete)" style="color: var(--el-color-danger)" @click="onDelete(row)">删除</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>

      </el-table>
    </div>

    <!-- 详情 -->
    <el-drawer v-model="drawerVisible" :title="`Secret · ${detail?.name ?? ''}`" size="640px">
      <template v-if="detail && canGet && platformCertificateSecret(detail)">
        <el-alert type="info" :closable="false" title="此 Secret 由 cert-manager 维护，证书和私钥内容不可查看。"/>
        <el-descriptions :column="1" class="mt-4">
          <el-descriptions-item label="关联证书">{{ certificateOf(detail) || '—' }}</el-descriptions-item>
          <el-descriptions-item label="数据项">{{ (detail.keys ?? []).join('、') || '—' }}</el-descriptions-item>
        </el-descriptions>
      </template>
      <el-tabs v-else v-model="detailTab">
        <el-tab-pane v-if="canGet" label="数据项" name="data">
          <div class="mask-bar">
            <el-button v-if="canReveal" :loading="revealing" @click="togglePlain">
              {{ plain ? '隐藏原值' : '查看原值（记录审计）' }}
            </el-button>
            <span v-else-if="detail?.purpose === 'REFERENCE'" class="muted">可用于环境变量或文件挂载，不显示原值。</span>
            <span v-else class="muted">{{ detail?.purpose === 'GENERAL' ? '没有查看原值的权限' : '该凭据不提供原值查看' }}</span>
          </div>
          <el-table :data="detailRows" stripe>
            <el-table-column prop="key" label="Key" min-width="160">
              <template #default="{ row }"><code class="res-name">{{ row.key }}</code></template>
            </el-table-column>
            <el-table-column prop="value" label="Value" min-width="240">
              <template #default="{ row }">
                <span class="kv-value">{{ plain ? row.value : '••••••••' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>
        <el-tab-pane v-if="canYaml" label="YAML（已脱敏）" name="yaml">
          <YamlBlock v-if="yamlText" :yaml="yamlText" />
          <div v-else class="muted">加载中…</div>
        </el-tab-pane>
      </el-tabs>
    </el-drawer>
  </div>
</template>

<style scoped>
.search-bar {
  margin-bottom: 10px;
}
.search-input {
  width: 260px;
}
.res-name {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 13px;
  color: var(--text-1);
}
.muted {
  color: var(--text-3);
}
.mask-bar {
  margin-bottom: 10px;
}
.name-link {
  cursor: pointer;
  color: var(--accent);
}
.name-link:hover {
  text-decoration: underline;
}
.kv-value {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12.5px;
  word-break: break-all;
  white-space: pre-wrap;
}
/* docker config 排开后的样子：等宽、保留缩进、过长时在格子里滚动而不是把表格撑开 */
.kv-json {
  margin: 0;
  padding: 4px 0;
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12.5px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 320px;
  overflow: auto;
}
</style>

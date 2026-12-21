<script setup lang="ts">
/**
 * 租户详情面板（Task 20）：概览 + 命名空间分配 + 成员与角色 三个 tab。
 * 复用于两处（组件复用，靠 props + 权限位区分能力面）：
 *   1. TenantView（/tenants，代管轨）：admin 从列表选租户，drawer 内使用，delegate=true；
 *   2. 租户视图总览（自管轨，原 /tenants/detail 并入）：tenantId 取当前租户上下文，delegate=false；
 *      管理页签按 `manageTabs` 显示（调用方按 tenant:page:tenant.self 判），概览能力按 `overviewAllowed`。
 *
 * 后端边界（无需前端重复判定）：
 * - /tenant/member/*：TenantContextResolver 裁决 —— 自管 token 锁定本租户（tenantId 必与 hat 一致，
 *   否则 TENANT_MISMATCH），代管必传 tenantId；
 * - /tenant/namespace/list：服务层按 token 租户强制覆盖入参（自管只见本租户分配）。
 *
 * ⚠️ 自管轨能力缺口（后端 seed/端点未覆盖，前端如实降级，不假装可用）：
 * - 角色目录 /role/list 仅 platform:role:read → 租户管理员拿不到 TENANT 角色列表 ⇒ 授予/回收禁用；
 * - 用户搜索 /user/list 仅 platform:user:manage ⇒ 「添加成员」在自管轨禁用。
 *   roadmap：自管轨解禁须新建服务端按租户过滤的用户搜索端点（限返回字段：username/displayName 级）；
 *   ⚠️ 严禁直接给 /user/list 加 tenant ANY-of 行 —— 那是全平台用户表（含 email 等 PII），
 *   任一租户成员即可拖库 = 跨租户 PII 泄露。/role/list 放宽（补 tenant:member:manage ANY-of）
 *   风险面小得多（角色目录非 PII）但同样是鉴权面变更，需显式安全决策后再动 seed。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { clusterApi, platformUserApi, roleApi, templateApi, tenantApi } from '@/api'
import type { K8sCluster, NamespaceAllocation, PlatformRole, PlatformUser, RbacTemplate, TenantMemberView } from '@/types'
import { fmtDate } from '@/utils/format'
import AllocateNamespaceDialog from '@/components/AllocateNamespaceDialog.vue'
import TenantOverviewPanel from '@/components/tenant/TenantOverviewPanel.vue'
import NamespaceRecoveryDialog from '@/components/tenant/NamespaceRecoveryDialog.vue'
import { canDestroyNamespace, hasNamespaceDestroyPermission, namespaceStates } from '@/utils/namespaceRecovery'
import NamespaceRequests from '@/components/tenant/NamespaceRequests.vue'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'

const props = defineProps<{
  tenantId: string
  tenantName: string
  /** 代管轨（admin）：可分配命名空间/添加成员；自管轨靠权限位自然收敛 */
  delegate?: boolean
  /** 是否显示「命名空间分配 / 成员与角色」两个页签（默认显示；关掉时也不拉这两块数据） */
  manageTabs?: boolean
  /** 能否看概览（默认能；不能时概览页签只显示无权提示，不发请求） */
  overviewAllowed?: boolean
  openRequests?: boolean
}>()
const emit = defineEmits<{ 'overview-loaded': [at: number]; 'overview-failed': [] }>()
const showManage = computed(() => props.manageTabs !== false)
const showOverview = computed(() => props.overviewAllowed !== false)

const perm = usePermission()
const activeTab = ref(props.openRequests && !props.delegate && perm.has('tenant:namespace:request') ? 'requests' : 'overview')

const can = (c: string) => perm.has(c)
const canManageMembers = computed(() =>
  perm.hasAny([apiCodes.memberManage, apiCodes.platformMemberManage]))

// ==================== 命名空间分配 tab ====================
const allocLoading = ref(false)
const allocations = ref<NamespaceAllocation[]>([])
const clusters = ref<K8sCluster[]>([])
const templates = ref<RbacTemplate[]>([])
const allocDialogVisible = ref(false)
const clusterNameMap = computed(() => new Map(clusters.value.map((c) => [c.clusterId, c.clusterName])))
const templateNameMap = computed(() => new Map(templates.value.map((t) => [t.id, t.name])))

function openAllocation(): void {
  allocDialogVisible.value = true
}

function onAllocated(): void {
  activeTab.value = 'ns'
  void loadAllocations()
}

async function loadAllocations(): Promise<void> {
  if (!props.tenantId) return
  allocLoading.value = true
  try {
    allocations.value = await tenantApi.namespaceList({ tenantId: props.tenantId })
    // 集群名/模板名映射尽力而为：自管轨无 platform:cluster:manage / platform:template:manage
    // → 对应端点 403，降级显示原始 id（拦截器提示已由 http.ts 统一弹，两拉取失败均吞）
    if (can('platform:cluster:manage') && !clusters.value.length) {
      try {
        clusters.value = await clusterApi.list()
      } catch {
        /* 降级 clusterId */
      }
    }
    if (can('platform:template:manage') && !templates.value.length) {
      try {
        templates.value = await templateApi.list()
      } catch {
        /* 降级 roleTemplateId */
      }
    }
  } finally {
    allocLoading.value = false
  }
}

const recoveryDialog = ref<InstanceType<typeof NamespaceRecoveryDialog>>()
function openDeletion(row: NamespaceAllocation): void {
  if (!props.delegate || !canDestroyNamespace(perm, row.lifecycle)) return
  void recoveryDialog.value?.open({ ...row, tenantName: props.tenantName,
    clusterName: clusterNameMap.value.get(row.clusterId) }, 'delete')
}

// ==================== 成员与角色 tab ====================
const memberLoading = ref(false)
const members = ref<TenantMemberView[]>([])
/** 该租户还有几个租户管理员 —— 移除/降级最后一名时弹更重的确认（后端 2026-10-31 起不再拦） */
const ownerCount = computed(() => members.value.filter((m) => m.owner).length)
/** TENANT 族角色目录：代管轨可读（admin 有 platform:role:read）；自管轨 403 → null=不可用 */
const tenantRoles = ref<PlatformRole[] | null>([])
const roleCatalogFailed = computed(() => tenantRoles.value === null)
const roleNameMap = computed(() => new Map((tenantRoles.value ?? []).map((r) => [r.id, r.name])))

const addDialogVisible = ref(false)
const userLoading = ref(false)
const userKeyword = ref('')
const userCandidates = ref<PlatformUser[]>([])
const memberBusy = ref('')

async function loadMembers(): Promise<void> {
  if (!props.tenantId) return
  memberLoading.value = true
  try {
    members.value = await tenantApi.memberList(props.tenantId)
  } catch {
    members.value = []
  } finally {
    memberLoading.value = false
  }
}

async function loadRoleCatalog(): Promise<void> {
  // 权限位短路：/role/list 只有 platform:role:read（平台管理面）。自管轨租户管理员没有它，
  // 不短路就会在进本页时弹一条与自己操作无关的"无权访问"红条（越权清单第 1 项）。
  if (!can(apiCodes.roleRead)) {
    tenantRoles.value = null // 无权 = 不可用，沿用既有降级：授予角色禁用（见文件头缺口说明）
    return
  }
  try {
    const all = await roleApi.list()
    tenantRoles.value = all.filter((r) => r.scope === 'TENANT' && r.status !== 0)
  } catch {
    tenantRoles.value = null
  }
}

/** 搜索平台用户（后端 /user/list 全量返回，客户端按 用户名/邮箱/显示名 过滤） */
async function searchUsers(): Promise<void> {
  // 权限位短路：/user/list 需 platform:user:manage（按钮已 disabled，这里兜住"从别处调用"的情况）。
  // ⚠️ 严禁给 /user/list 加 tenant ANY-of 行 —— 那是全平台用户表（含 email 等 PII），
  // 任一租户成员即可拖库 = 跨租户 PII 泄露。自管轨要解禁须另建按租户过滤、限返回字段的搜索端点。
  if (!can('platform:user:manage')) {
    userCandidates.value = []
    return
  }
  userLoading.value = true
  try {
    const k = userKeyword.value.trim().toLowerCase()
    const all = await platformUserApi.list()
    userCandidates.value = (k
      ? all.filter(
          (u) =>
            u.username.toLowerCase().includes(k) ||
            (u.email ?? '').toLowerCase().includes(k) ||
            (u.displayName ?? '').toLowerCase().includes(k),
        )
      : all
    )
      .filter((u) => !members.value.some((m) => m.userId === u.id))
      .slice(0, 50)
  } catch {
    userCandidates.value = []
  } finally {
    userLoading.value = false
  }
}

function openAddDialog(): void {
  addDialogVisible.value = true
  void searchUsers()
}

async function onAddMember(u: PlatformUser): Promise<void> {
  memberBusy.value = u.id
  try {
    await tenantApi.memberAdd({ tenantId: props.tenantId, userId: u.id })
    // 后端加入成员时已默认授予内置「租户成员」（租户内只读边界），额外权限再显式授予
    ElMessage.success(`已加入成员 ${u.username}（默认角色：租户成员）`)
    addDialogVisible.value = false
    await loadMembers()
  } catch {
    /* 拦截器提示 */
  } finally {
    memberBusy.value = ''
  }
}

const grantPicker = reactive<Record<string, string>>({})
const permissionEffectiveHint = '权限将在缓存刷新后生效，默认约 30 秒内。'

async function onGrantRole(row: TenantMemberView): Promise<void> {
  const roleId = grantPicker[row.userId]
  if (!roleId) {
    ElMessage.warning('请先选择角色')
    return
  }
  memberBusy.value = row.userId
  try {
    await tenantApi.memberRoleGrant({ tenantId: props.tenantId, userId: row.userId, roleId })
    ElMessage.success({ message: `已授予角色。${permissionEffectiveHint}`, duration: 6000 })
    grantPicker[row.userId] = ''
    await loadMembers()
  } catch {
    /* 拦截器提示 */
  } finally {
    memberBusy.value = ''
  }
}

async function onRevokeRole(row: TenantMemberView, roleId: string): Promise<void> {
  // 前端不知道哪个 roleId 是 tenant-admin，只知道"这个人是不是 owner" ——
  // 最后一名 owner 回收任意角色都提醒一次，措辞把前提说清，不假装知道回收的是哪一个。
  if (row.owner && ownerCount.value <= 1) {
    try {
      await ElMessageBox.confirm(
        `「${row.username ?? row.userId}」是该租户唯一的租户管理员。\n\n若回收的是管理员角色，该租户将没有任何管理员，只能由平台代管。继续？`,
        '注意',
        { type: 'warning', confirmButtonText: '继续回收' },
      )
    } catch {
      return
    }
  }
  memberBusy.value = row.userId
  try {
    await tenantApi.memberRoleRevoke({ tenantId: props.tenantId, userId: row.userId, roleId })
    ElMessage.success({ message: `已回收角色。${permissionEffectiveHint}`, duration: 6000 })
    await loadMembers()
  } catch {
    /* 拦截器提示 */
  } finally {
    memberBusy.value = ''
  }
}

async function onRemoveMember(row: TenantMemberView): Promise<void> {
  const who = row.username ?? row.userId
  const lastAdmin = row.owner && ownerCount.value <= 1
  // 移除会级联删除其在本租户的全部角色，不必先一个个回收
  const roleCount = (row.roleIds ?? []).length
  const cascade = roleCount ? `\n\n将同时删除其在本租户的 ${roleCount} 个角色。` : ''
  try {
    await ElMessageBox.confirm(
      lastAdmin
        ? `「${who}」是该租户唯一的租户管理员。\n\n移除后这个租户将没有任何管理员，只能由平台代管 —— 租户自己的成员将无法再管理成员与角色。确定移除？${cascade}`
        : `确认将成员「${who}」移出租户「${props.tenantName}」？${cascade}`,
      lastAdmin ? '该租户将没有管理员' : '提示',
      { type: 'warning', confirmButtonText: lastAdmin ? '仍然移除' : '确定' },
    )
  } catch {
    return
  }
  memberBusy.value = row.userId
  try {
    await tenantApi.memberRemove({ tenantId: props.tenantId, userId: row.userId })
    ElMessage.success('已移除成员')
    await loadMembers()
  } catch {
    /* 拦截器提示 */
  } finally {
    memberBusy.value = ''
  }
}

function refreshAll(): void {
  if (!showManage.value) return
  if (!props.delegate || can(apiCodes.allocationList)) void loadAllocations()
  if (!props.delegate || canManageMembers.value || can(apiCodes.tenantOverviewView)) void loadMembers()
}

// tenantId 变化（切租户 / 列表换行）→ 重拉两个 tab 数据
watch(() => props.tenantId, refreshAll, { immediate: true })
const overviewRef = ref<{ reloadAll: () => void } | null>(null)
/** 总览页头的刷新 / 自动刷新：只重拉概览（命名空间、成员两页签各有自己的刷新按钮） */
function reloadOverview(): boolean {
  if (!overviewRef.value) return false
  overviewRef.value.reloadAll()
  return true
}
defineExpose({ reloadOverview, openAllocation })

watch(activeTab, (t) => {
  if (t === 'members') void loadRoleCatalog()
})
</script>

<template>
  <div class="panel px-2.5">
    <el-tabs v-model="activeTab" class="ov-tabs">
      <el-tab-pane v-if="can(delegate ? 'platform:namespace:review' : 'tenant:namespace:request')" label="空间申请与回收" name="requests" lazy>
        <NamespaceRequests :key="tenantId" :tenant-id="tenantId" :admin="!!delegate"/>
      </el-tab-pane>
      <!-- 概览（首个 tab，lazy）：进面板即拉快照/明细/曲线；tenantId 变化自动重拉 -->
      <el-tab-pane label="概览" name="overview" lazy>
        <TenantOverviewPanel
          v-if="showOverview"
          ref="overviewRef"
          :can-request-space="!delegate && can('tenant:namespace:request')"
          @request-space="activeTab = 'requests'"
          :tenant-id="tenantId"
          @loaded="(at: number) => emit('overview-loaded', at)"
          @failed="emit('overview-failed')"
        />
        <div v-else class="no-perm">当前角色没有查看租户概览的权限。</div>
      </el-tab-pane>

      <el-tab-pane v-if="showManage" label="命名空间分配" name="ns">
        <div class="toolbar">
          <el-button v-if="!delegate && can(apiCodes.allocationManage)" type="primary" @click="openAllocation">
            分配命名空间
          </el-button>
          <el-button @click="loadAllocations">刷新</el-button>
        </div>
        <el-table v-loading="allocLoading" :data="allocations" stripe>
          <el-table-column label="集群" min-width="140">
            <template #default="{ row }">{{ clusterNameMap.get(row.clusterId) ?? row.clusterId }}</template>
          </el-table-column>
          <el-table-column prop="namespace" label="命名空间" min-width="140" />
          <el-table-column label="RBAC 模板" min-width="160">
            <template #default="{ row }">
              <el-tag size="small" type="info">{{ templateNameMap.get(row.roleTemplateId ?? '') ?? row.roleTemplateId ?? '-' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="分配时间" width="160">
            <template #default="{ row }">{{ fmtDate(row.createTime) }}</template>
          </el-table-column>
          <el-table-column label="状态" min-width="100">
            <template #default="{ row }">{{ namespaceStates[row.lifecycle] || row.lifecycle || '—' }}</template>
          </el-table-column>
          <el-table-column v-if="delegate && hasNamespaceDestroyPermission(perm)" label="操作" width="140" fixed="right">
            <template #default="{ row }">
              <el-button v-if="canDestroyNamespace(perm, row.lifecycle)" link type="danger" :disabled="allocLoading"
                @click="openDeletion(row)">删除命名空间</el-button>
              <span v-else>—</span>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane v-if="showManage" label="成员与角色" name="members">
        <div class="toolbar">
          <el-tooltip
            :disabled="canManageMembers && can('platform:user:manage')"
            content="自管轨暂无法读取平台用户目录（/user/list 需 platform:user:manage），无法搜索并添加成员"
            placement="top"
          >
            <span>
              <el-button
                type="primary"
                :disabled="!canManageMembers || !can('platform:user:manage')"
                @click="openAddDialog"
                >添加成员</el-button
              >
            </span>
          </el-tooltip>
          <el-button @click="loadMembers">刷新</el-button>
          <el-alert
            v-if="canManageMembers && roleCatalogFailed && activeTab === 'members'"
            class="inline-alert"
            type="warning"
            :closable="false"
            show-icon
            title="无法读取角色目录（/role/list 需 platform:role:read）—— 授予/回收角色暂不可用"
          />
        </div>
        <el-table v-loading="memberLoading" :data="members" stripe>
          <el-table-column prop="username" label="用户名" min-width="120" />
          <el-table-column label="显示名" min-width="110">
            <template #default="{ row }">{{ row.displayName || '-' }}</template>
          </el-table-column>
          <el-table-column label="角色" min-width="220">
            <template #default="{ row }">
              <el-tag v-if="row.owner" size="small" type="danger" class="role-tag">租户管理员</el-tag>
              <el-tag
                v-for="rid in row.roleIds ?? []"
                :key="rid"
                size="small"
                type="info"
                class="role-tag"
              >
                {{ roleNameMap.get(rid) ?? rid }}
                <el-button
                  v-if="canManageMembers && !roleCatalogFailed"
                  link
                  type="danger"
                  size="small"
                  class="revoke-btn"
                  :loading="memberBusy === row.userId"
                  @click="onRevokeRole(row, rid)"
                  >回收</el-button
                >
              </el-tag>
              <span v-if="!(row.roleIds ?? []).length && !row.owner" class="no-role">未授予角色</span>
            </template>
          </el-table-column>
          <el-table-column v-if="canManageMembers" label="操作" width="230" fixed="right">
            <template #default="{ row }">
              <el-select
                v-model="grantPicker[row.userId]"
                size="small"
                placeholder="选角色"
                class="grant-select"
                :disabled="roleCatalogFailed"
              >
                <el-option v-for="r in tenantRoles" :key="r.id" :label="r.name" :value="r.id" />
              </el-select>
              <el-button
                link
                type="primary"
                size="small"
                :disabled="roleCatalogFailed || !grantPicker[row.userId]"
                :loading="memberBusy === row.userId"
                @click="onGrantRole(row)"
                >授予</el-button
              >
              <el-button
                link
                type="danger"
                size="small"
                :loading="memberBusy === row.userId"
                @click="onRemoveMember(row)"
                >移出</el-button
              >
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <NamespaceRecoveryDialog v-if="delegate" :key="tenantId" ref="recoveryDialog" @saved="loadAllocations" />
    <AllocateNamespaceDialog v-model="allocDialogVisible" :tenant-id="tenantId" append-to-body @success="onAllocated" />

    <!-- 添加成员：搜索平台用户（用户名/邮箱/显示名 客户端过滤，排除已在成员） -->
    <el-dialog v-model="addDialogVisible" title="添加成员" width="560px">
      <div class="toolbar">
        <el-input
          v-model="userKeyword"
          placeholder="搜索用户名 / 显示名 / 邮箱"
          clearable
          class="search"
          @keyup.enter="searchUsers"
        />
        <el-button @click="searchUsers">搜索</el-button>
      </div>
      <el-table v-loading="userLoading" :data="userCandidates" stripe max-height="360">
        <el-table-column prop="username" label="用户名" min-width="120" />
        <el-table-column label="显示名" min-width="100">
          <template #default="{ row }">{{ row.displayName || '-' }}</template>
        </el-table-column>
        <el-table-column label="邮箱" min-width="140">
          <template #default="{ row }">{{ row.email || '-' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="80" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" :loading="memberBusy === row.id" @click="onAddMember(row)">添加</el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="addDialogVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
/* el-tabs 内容区默认 overflow: hidden：概览状态卡悬浮时上移 1px + 阴影，顶边和两侧会被裁掉。面板是 v-show 切换，放开不影响隐藏 */
.ov-tabs > :deep(.el-tabs__content) {
  overflow: visible;
}
.no-perm {
  padding: 18px 4px;
  font-size: 13px;
  color: var(--text-3);
}
.toolbar {
  margin-bottom: 12px;
  display: flex;
  gap: 10px;
  align-items: center;
}
.search {
  width: 260px;
}
.inline-alert {
  margin-left: auto;
  max-width: 460px;
}
.role-tag {
  margin-right: 6px;
}
.revoke-btn {
  margin-left: 4px;
  font-size: 11px;
}
.no-role {
  color: var(--text-3);
  font-size: 12px;
}
.grant-select {
  width: 120px;
  margin-right: 6px;
}
</style>

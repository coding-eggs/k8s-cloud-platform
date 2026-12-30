import { computed, reactive } from 'vue'
import {
  getAccessToken,
  getCurrentTenant,
  onTokenChanged,
  switchTenant,
  type TenantContext,
} from '@/auth/oauth'
import { apiCodes, visiblePermissions } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { userApi } from '@/api'


/** 平台管理员角色 code（platform_role.code，内置 admin；代管主态，spec §4.4） */
const ADMIN_ROLE = 'admin'
/** platform_tenant.status：1 正常 0 禁用（禁用租户不可进入） */
const TENANT_ENABLED = 1

const state = reactive({
  /** 当前身份的 /user/me 请求是否已完成，路由守卫据此等待 */
  ready: false,
  canSwitchToPlatform: false,
  canManageRestrictedResources: false,
  canUseAppHostPath: false,
  permissions: [] as string[],
  platformRoles: [] as string[],
  /** 当前租户上下文（与 token 成对，null = 平台视图） */
  tenant: null as TenantContext | null,
  bootstrapping: false,
})

let generation = 0
let pending: Promise<boolean> | null = null

function refreshPermission(): void {
  ++generation
  pending = null
  state.permissions = []
  state.platformRoles = []
  state.canSwitchToPlatform = false
  state.canManageRestrictedResources = false
  state.canUseAppHostPath = false
  state.tenant = getCurrentTenant()
  state.ready = !getAccessToken()
}

// 多个终端同时断开时共用一次查询。切换身份后不复用旧请求或采纳旧结果。
function load(): Promise<boolean> {
  if (!getAccessToken()) {
    refreshPermission()
    return Promise.resolve(false)
  }
  return pending ??= loadCurrent(generation)
}

async function loadCurrent(request: number): Promise<boolean> {
  try {
    const me = await userApi.me()
    if (request !== generation) return false
    // 菜单、快捷入口和路由共用同一份可用页面集合，缺少读取权限时不进入空页面。
    state.permissions = visiblePermissions(me.permissions ?? [], pageCodes)
    state.platformRoles = me.platformRoles ?? []
    state.canSwitchToPlatform = !!me.canSwitchToPlatform || state.platformRoles.length > 0
    // 旧版 API 只给应用 hostPath 单独授权。能切回平台不代表可以编辑受限配置。
    state.canManageRestrictedResources = me.canManageRestrictedResources
      ?? (!state.tenant && state.platformRoles.includes(ADMIN_ROLE))
    state.canUseAppHostPath = me.canManageRestrictedResources ?? me.canUseAppHostPath ?? state.canManageRestrictedResources
    return true
  } catch {
    if (request === generation) {
      state.canManageRestrictedResources = false
      state.canUseAppHostPath = false
    }
    // 新身份的权限已清空。后台复核失败时保留页面，不视为本次授权成功。
    return false
  } finally {
    if (request === generation) {
      state.ready = true
      pending = null
    }
  }
}

let bootstrapped = false

// Accounts without platform roles start in their first enabled tenant.
async function bootstrap(): Promise<void> {
  if (bootstrapped || state.bootstrapping) return
  state.bootstrapping = true
  try {
    await load()
    if (getAccessToken()) {
      if (!state.platformRoles.length && !getCurrentTenant()) {
        try {
          const tenants = await userApi.myTenants()
          const first = tenants.find((t) => t.status === TENANT_ENABLED)
          // 失败（invalid_grant/网络）→ 不自动切，后续 401 流程兜底
          if (first && await switchTenant(first.id, first.name)) await load()
        } catch {
          /* 拉不到（会话失效等）→ 不自动切，后续 401 流程兜底 */
        }
      }
    }
    bootstrapped = true
  } finally {
    state.bootstrapping = false
  }
}

export function usePermission() {
  // 与 memory「Vue store ref 解包坑」同源：reactive 包装，属性访问即解包值，
  // 模板/守卫直接 perm.isAdmin / perm.has(...)，无需 .value、也不要把对象丢进 v-for。
  return reactive({
    ready: computed(() => state.ready),
    permissions: computed(() => state.permissions),
    platformRoles: computed(() => state.platformRoles),
    canSwitchToPlatform: computed(() => state.canSwitchToPlatform),
    canManageRestrictedResources: computed(() => state.canManageRestrictedResources),
    canUseAppHostPath: computed(() => state.canUseAppHostPath),
    isAdmin: computed(() => state.platformRoles.includes(ADMIN_ROLE)),
    /** 当前租户上下文；null = 平台视图（base token） */
    currentTenant: computed(() => state.tenant),
    canExecPod: (tenantId?: string) => !!tenantId && state.tenant?.tenantId === tenantId
      && state.permissions.includes(apiCodes.podExec),
    canExecClusterPod: computed(() => !state.tenant && state.platformRoles.includes(ADMIN_ROLE)
      && state.permissions.includes(apiCodes.platformPodExec)),
    refreshOnOpen: (visible: boolean) => { if (visible) void load() },
    has: (code: string) => state.permissions.includes(code),
    /** ANY-of：命中任一权限点即通过（与后端 seed 的端点多行 ANY-of 语义对齐，Task 18 裁定） */
    hasAny: (codes: string[]) => codes.some((c) => state.permissions.includes(c)),
    load,
    bootstrap,
  })
}

// 首屏和身份变化时先清空旧权限，只从 /user/me 加载当前权限。
refreshPermission()
onTokenChanged(() => {
  refreshPermission()
  if (bootstrapped && getAccessToken()) void load()
})

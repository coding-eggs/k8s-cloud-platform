import { computed, reactive } from 'vue'
import {
  getAccessToken,
  getCurrentTenant,
  onTokenChanged,
  switchTenant,
  type TenantContext,
} from '@/auth/oauth'
import { visiblePermissions } from '@/apiCodes'
import { pageCodes } from '@/pageCodes'
import { userApi } from '@/api'


/** 平台管理员角色 code（platform_role.code，内置 admin；代管主态，spec §4.4） */
const ADMIN_ROLE = 'admin'
/** platform_tenant.status：1 正常 0 禁用（禁用租户不可进入） */
const TENANT_ENABLED = 1

const state = reactive({
  /** 权限数据是否已可用（decode 成功或 /user/me 兜底完成；路由守卫据此等待） */
  ready: false,
  canSwitchToPlatform: false,
  permissions: [] as string[],
  platformRoles: [] as string[],
  /** 当前租户上下文（与 token 成对，null = 平台视图） */
  tenant: null as TenantContext | null,
  bootstrapping: false,
})

let generation = 0

function refreshPermission(): void {
  ++generation
  state.permissions = []
  state.platformRoles = []
  state.canSwitchToPlatform = false
  state.tenant = getCurrentTenant()
  state.ready = !getAccessToken()
}

// Never grant from embedded JWT roles. Ignore a late /me response from a previous view.
async function load(): Promise<void> {
  if (!getAccessToken()) {
    refreshPermission()
    return
  }
  const request = ++generation
  try {
    const me = await userApi.me()
    if (request !== generation) return
    // 菜单、快捷入口和路由共用同一份可用页面集合，缺少读取权限时不进入空页面。
    state.permissions = visiblePermissions(me.permissions ?? [], pageCodes)
    state.platformRoles = me.platformRoles ?? []
    state.canSwitchToPlatform = !!me.canSwitchToPlatform || state.platformRoles.length > 0
  } catch {
    if (request !== generation) return
    state.permissions = []
    state.platformRoles = []
    state.canSwitchToPlatform = false
  } finally {
    if (request === generation) state.ready = true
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
    canManageRestrictedResources: computed(() => !state.tenant && state.platformRoles.includes(ADMIN_ROLE)),
    isAdmin: computed(() => state.platformRoles.includes(ADMIN_ROLE)),
    /** 当前租户上下文；null = 平台视图（base token） */
    currentTenant: computed(() => state.tenant),
    has: (code: string) => state.permissions.includes(code),
    /** ANY-of：命中任一权限点即通过（与后端 seed 的端点多行 ANY-of 语义对齐，Task 18 裁定） */
    hasAny: (codes: string[]) => codes.some((c) => state.permissions.includes(c)),
    load,
    bootstrap,
  })
}

// 模块加载即恢复一次（router/index.ts 引用本模块 → 首屏守卫前 permissions 已就绪，JWS 路径零异步）
refreshPermission()
onTokenChanged(() => {
  refreshPermission()
  if (bootstrapped && getAccessToken()) void load()
})

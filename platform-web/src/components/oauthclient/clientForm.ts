import type { OAuthClient, OAuthClientRequest } from '@/types/oauthClient'
import { GRANT_AUTH_CODE, GRANT_DEVICE_CODE, GRANT_OPTIONS, GRANT_REFRESH, HMAC, SYM_JWE } from './options.ts'

const PUBLIC_GRANTS = new Set(GRANT_OPTIONS.filter(option => option.publicOk).map(option => option.value))

/** 仅回填请求字段。打开旧记录时保留原有授权项，不能触发新建时的类型切换规则。 */
export function createClientForm(client: OAuthClient | null): OAuthClientRequest {
  return {
    id: client?.id,
    clientId: client?.clientId ?? '',
    clientName: client?.clientName ?? '',
    type: client?.type ?? 'CONFIDENTIAL',
    grantTypes: client ? [...client.grantTypes] : [GRANT_AUTH_CODE],
    clientAuthenticationMethods: client ? [...client.clientAuthenticationMethods] : ['client_secret_basic'],
    scopes: client ? [...client.scopes] : ['openid', 'profile'],
    redirectUris: client ? [...client.redirectUris] : [],
    postLogoutRedirectUris: client ? [...client.postLogoutRedirectUris] : [],
    // 公共客户端只开会话续期时存储的 PKCE 为 false，再勾选授权码时禁用的开关必须处于开启状态。
    requireProofKey: client?.type === 'PUBLIC' || (client?.requireProofKey ?? true),
    requireAuthorizationConsent: client?.requireAuthorizationConsent ?? true,
    accessTokenTimeToLive: client?.accessTokenTimeToLive ?? 3600,
    refreshTokenTimeToLive: client?.refreshTokenTimeToLive ?? 604800,
    jwtType: client?.jwtType ?? 'JWS',
    jwsSigAlg: client?.jwsSigAlg ?? 'RS256',
    jweKeyAlg: client?.jweKeyAlg ?? null,
    jweEncMethod: client?.jweEncMethod ?? 'A256GCM',
    jweJwkUrl: client?.jweJwkUrl ?? null,
  }
}

/** 仅响应新建表单里用户主动切换类型的动作，编辑回显不经过这里。 */
export function applyClientType(form: OAuthClientRequest): void {
  if (form.type === 'CONFIDENTIAL') {
    if (!form.clientAuthenticationMethods.some(method => method !== 'none')) {
      form.clientAuthenticationMethods = ['client_secret_basic']
    }
    return
  }
  // 切到公共客户端时取消机密客户端专用的授权方式和对称算法。
  form.grantTypes = form.grantTypes.filter(grant => PUBLIC_GRANTS.has(grant))
  if (form.grantTypes.length === 0) {
    form.grantTypes = [GRANT_AUTH_CODE]
  }
  form.clientAuthenticationMethods = ['none']
  form.requireProofKey = true
  if (HMAC.includes(form.jwsSigAlg)) {
    form.jwsSigAlg = 'RS256'
  }
  if (SYM_JWE.includes(form.jweKeyAlg ?? '')) {
    form.jweKeyAlg = null
  }
}

/** AUTH 要求刷新令牌与授权码或设备码一起使用。 */
export function supportsRefreshToken(grants: readonly string[]): boolean {
  return grants.includes(GRANT_AUTH_CODE) || grants.includes(GRANT_DEVICE_CODE)
}

/** 仅在用户取消最后一项前置授权时联动取消刷新令牌，返回是否需要提示用户。 */
export function applyGrantTypes(form: OAuthClientRequest, selected: string[]): boolean {
  const removeRefresh = selected.includes(GRANT_REFRESH)
    && supportsRefreshToken(form.grantTypes) && !supportsRefreshToken(selected)
  form.grantTypes = removeRefresh ? selected.filter(grant => grant !== GRANT_REFRESH) : selected
  return removeRefresh
}

/** 私钥认证与非对称 JWE 共用公钥地址，任一项启用时都需填写。 */
export function needsJwkUrl(
  form: Pick<OAuthClientRequest, 'jwtType' | 'jweKeyAlg' | 'clientAuthenticationMethods'>,
): boolean {
  const asymmetric = form.jwtType === 'JWE' && !!form.jweKeyAlg && !SYM_JWE.includes(form.jweKeyAlg)
  return form.clientAuthenticationMethods.includes('private_key_jwt') || asymmetric
}

/** 外部客户端在提交前提示可直接修正的表单错误，服务端仍负责完整校验。 */
export function clientFormError(form: OAuthClientRequest): string | null {
  if (!form.clientName.trim()) {
    return '请填写名称'
  }
  if (form.grantTypes.length === 0) {
    return '请至少选择一种授权方式'
  }
  if (form.grantTypes.includes(GRANT_REFRESH) && !supportsRefreshToken(form.grantTypes)) {
    return '刷新令牌需要搭配授权码或设备码，请补选其中一项或取消刷新令牌'
  }
  if (form.type === 'CONFIDENTIAL' && !form.clientAuthenticationMethods.some(method => method !== 'none')) {
    return '机密客户端至少需要一种非 none 的认证方式'
  }
  if (needsJwkUrl(form) && !form.jweJwkUrl?.trim()) {
    return '请填写对方公钥地址（JWK Set）'
  }
  return null
}

function lines(text: string): string[] {
  return text.split('\n').map(line => line.trim()).filter(Boolean)
}

/** 根据回显值和草稿生成请求，保留草稿以便用户在提交前切回原配置。 */
export function buildClientRequest(
  form: OAuthClientRequest, previous: OAuthClient | null, redirects: string, postLogout: string,
): OAuthClientRequest {
  const body: OAuthClientRequest = {
    ...form, redirectUris: lines(redirects), postLogoutRedirectUris: lines(postLogout),
  }
  // 详情只显示整秒，未修改的时长交给 AUTH 沿用原值，避免丢掉秒以下精度。
  if (previous && !previous.builtin) {
    if (body.accessTokenTimeToLive === previous.accessTokenTimeToLive) {
      delete body.accessTokenTimeToLive
    }
    if (body.refreshTokenTimeToLive === previous.refreshTokenTimeToLive) {
      delete body.refreshTokenTimeToLive
    }
  }
  // 停用最后一项需要公钥的配置时才明确清空地址。
  if (!needsJwkUrl(form)) {
    body.jweJwkUrl = previous && needsJwkUrl(previous) ? '' : previous?.jweJwkUrl ?? null
  }
  return body
}

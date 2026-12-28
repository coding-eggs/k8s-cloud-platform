import assert from 'node:assert/strict'
import { test } from 'node:test'
import type { OAuthClient } from '@/types/oauthClient'
import {
  applyClientType, applyGrantTypes, buildClientRequest, clientFormError, createClientForm, needsJwkUrl,
} from '../clientForm.ts'
import {
  GRANT_AUTH_CODE, GRANT_CLIENT_CREDENTIALS, GRANT_DEVICE_CODE, GRANT_REFRESH, GRANT_SESSION_RENEWAL,
} from '../options.ts'

const jwkUrl = 'https://client.example.invalid/keys'
const redirect = 'https://client.example.invalid/callback'

/** 模拟详情接口的完整回显，避免把详情中的标记或密钥状态提交到管理接口。 */
function client(overrides: Partial<OAuthClient> = {}): OAuthClient {
  return {
    id: 'id', clientId: 'external', clientName: '测试客户端', type: 'CONFIDENTIAL',
    builtin: false, enabled: false, clientAuthenticationMethods: ['private_key_jwt'],
    grantTypes: [GRANT_CLIENT_CREDENTIALS], scopes: ['openid'], redirectUris: [], postLogoutRedirectUris: [],
    requireProofKey: false, requireAuthorizationConsent: true, accessTokenTimeToLive: 3600,
    refreshTokenTimeToLive: 604800, jwtType: 'JWS', jwsSigAlg: 'RS256', jweJwkUrl: jwkUrl,
    jweKeyAlg: null, jweEncMethod: null, hasClientSecret: false, hasJweSecret: false, hasJwsSecret: false,
    jwsSecretKid: null, jweSecretKid: null, clientIdIssuedAt: null,
    ...overrides,
  }
}

test('打开公共客户端保留旧授权项和范围，编辑草稿不更改列表行', () => {
  const saved = client({
    type: 'PUBLIC', clientAuthenticationMethods: ['none'], grantTypes: [GRANT_AUTH_CODE, 'legacy_grant'],
    scopes: ['openid', 'legacy_scope'], redirectUris: [redirect], requireProofKey: true, jweJwkUrl: null,
  })
  const draft = createClientForm(saved)
  const body = buildClientRequest(draft, saved, redirect, '')
  assert.deepEqual(body.grantTypes, saved.grantTypes)
  assert.deepEqual(body.scopes, saved.scopes)
  assert.ok(!('enabled' in body) && !('builtin' in body) && !('hasClientSecret' in body))
  draft.grantTypes.pop()
  draft.scopes.pop()
  assert.deepEqual(saved.grantTypes, [GRANT_AUTH_CODE, 'legacy_grant'])
  assert.deepEqual(createClientForm(saved).scopes, ['openid', 'legacy_scope'])
  assert.deepEqual(buildClientRequest(draft, saved, redirect, '').grantTypes, [GRANT_AUTH_CODE])
})

test('连续编辑只开会话续期的公共客户端，新增授权码总是启用 PKCE', () => {
  const saved = client({
    type: 'PUBLIC', clientAuthenticationMethods: ['none'], grantTypes: [GRANT_SESSION_RENEWAL], jweJwkUrl: null,
  })
  for (const current of [saved, { ...saved, id: 'other' }]) {
    const draft = createClientForm(current)
    draft.grantTypes.push(GRANT_AUTH_CODE)
    assert.equal(draft.requireProofKey, true)
    assert.equal(buildClientRequest(draft, current, redirect, '').requireProofKey, true)
  }
  const confidential = client({ grantTypes: [GRANT_AUTH_CODE], requireProofKey: false })
  assert.equal(createClientForm(confidential).requireProofKey, false)
})

test('仅主动切换新建类型时清理不支持的选项，切回机密恢复默认认证方式', () => {
  const draft = createClientForm(null)
  assert.equal(draft.id, undefined)
  draft.type = 'PUBLIC'
  draft.grantTypes = [GRANT_CLIENT_CREDENTIALS, GRANT_SESSION_RENEWAL]
  draft.requireProofKey = false
  draft.jwsSigAlg = 'HS256'
  draft.jweKeyAlg = 'dir'
  applyClientType(draft)
  assert.deepEqual(draft.grantTypes, [GRANT_SESSION_RENEWAL])
  assert.deepEqual(draft.clientAuthenticationMethods, ['none'])
  assert.equal(draft.requireProofKey, true)
  assert.equal(draft.jwsSigAlg, 'RS256')
  assert.equal(draft.jweKeyAlg, null)
  draft.type = 'CONFIDENTIAL'
  applyClientType(draft)
  assert.deepEqual(draft.clientAuthenticationMethods, ['client_secret_basic'])
})

for (const source of [GRANT_AUTH_CODE, GRANT_DEVICE_CODE]) {
  test(`取消最后一项 ${source} 时同步取消刷新令牌，仅提示一次并保留其他授权项`, () => {
    const others = [GRANT_CLIENT_CREDENTIALS, 'legacy_grant', GRANT_SESSION_RENEWAL]
    const saved = client({ grantTypes: [source, GRANT_REFRESH, ...others], refreshTokenTimeToLive: 7200 })
    const draft = createClientForm(saved)
    assert.equal(applyGrantTypes(draft, [GRANT_REFRESH, ...others]), true)
    assert.deepEqual(draft.grantTypes, others)
    assert.deepEqual(buildClientRequest(draft, saved, '', '').grantTypes, others)
    assert.deepEqual(saved.grantTypes, [source, GRANT_REFRESH, ...others])
    assert.equal(draft.refreshTokenTimeToLive, 7200)
    assert.equal(applyGrantTypes(draft, [...others, source]), false)
    assert.deepEqual(draft.grantTypes, [...others, source])
    assert.equal(applyGrantTypes(draft, [...others]), false)
  })

  test(`仍选中 ${source} 时保留刷新令牌，用户主动取消刷新令牌不提示`, () => {
    const draft = createClientForm(null)
    draft.grantTypes = [GRANT_AUTH_CODE, GRANT_DEVICE_CODE, GRANT_REFRESH]
    assert.equal(applyGrantTypes(draft, [source, GRANT_REFRESH]), false)
    assert.deepEqual(draft.grantTypes, [source, GRANT_REFRESH])
    assert.equal(applyGrantTypes(draft, [source]), false)
    assert.deepEqual(draft.grantTypes, [source])
  })
}

test('自动取消刷新令牌后无其他授权方式时提示重新选择，不默认开启任何授权', () => {
  const draft = createClientForm(null)
  draft.clientName = '新建机密客户端'
  draft.grantTypes = [GRANT_AUTH_CODE, GRANT_REFRESH]
  assert.equal(applyGrantTypes(draft, [GRANT_REFRESH]), true)
  assert.deepEqual(draft.grantTypes, [])
  assert.match(clientFormError(draft) ?? '', /至少选择一种授权方式/)
  assert.equal(applyGrantTypes(draft, [GRANT_CLIENT_CREDENTIALS]), false)
  assert.equal(clientFormError(draft), null)
})

test('回显缺少前置授权的刷新令牌时保留原选择，提示用户修正后再保存', () => {
  const saved = client({ grantTypes: [GRANT_CLIENT_CREDENTIALS, GRANT_REFRESH] })
  const draft = createClientForm(saved)
  assert.deepEqual(draft.grantTypes, saved.grantTypes)
  assert.match(clientFormError(draft) ?? '', /刷新令牌.*授权码或设备码/)
  assert.equal(applyGrantTypes(draft, [GRANT_CLIENT_CREDENTIALS]), false)
  assert.equal(clientFormError(draft), null)
  assert.deepEqual(saved.grantTypes, [GRANT_CLIENT_CREDENTIALS, GRANT_REFRESH])
})

test('机密客户端清空认证方式或只勾选 none 都不得提交，允许旧组合', () => {
  const draft = createClientForm(client())
  for (const methods of [[], ['none']]) {
    draft.clientAuthenticationMethods = methods
    assert.match(clientFormError(draft) ?? '', /认证方式/)
  }
  draft.clientAuthenticationMethods = ['client_secret_post', 'none']
  assert.equal(clientFormError(draft), null)
})

test('私钥认证和非对称 JWE 共用地址，最后一项停用时才提交显式清空', () => {
  const saved = client({ jwtType: 'JWE', jweKeyAlg: 'RSA-OAEP-256' })
  const draft = createClientForm(saved)
  draft.clientAuthenticationMethods = ['client_secret_post']
  assert.equal(needsJwkUrl(draft), true)
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, jwkUrl)
  draft.jweKeyAlg = 'dir'
  assert.equal(needsJwkUrl(draft), false)
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, '')
  assert.equal(draft.jweJwkUrl, jwkUrl)
  draft.clientAuthenticationMethods = ['private_key_jwt']
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, jwkUrl)
  draft.jweJwkUrl = '  '
  assert.match(clientFormError(draft) ?? '', /公钥地址/)
})

test('编辑时保留未变更的可选地址，回调仍按行去空白，公共客户端允许 none', () => {
  const saved = client({ clientAuthenticationMethods: ['client_secret_basic'] })
  const draft = createClientForm(saved)
  const body = buildClientRequest(draft, saved, ` ${redirect} \n\n`, '  ')
  assert.equal(body.jweJwkUrl, jwkUrl)
  assert.deepEqual(body.redirectUris, [redirect])
  assert.deepEqual(body.postLogoutRedirectUris, [])
  const publicClient = client({ type: 'PUBLIC', clientAuthenticationMethods: ['none'] })
  assert.equal(clientFormError(createClientForm(publicClient)), null)
})

test('外部客户端只提交改过的时长，避免把详情中的整秒值写回未修改的配置', () => {
  const saved = client({ accessTokenTimeToLive: 1800, refreshTokenTimeToLive: 172800 })
  const draft = createClientForm(saved)
  draft.clientName = '改名'
  const renamed = buildClientRequest(draft, saved, '', '')
  assert.equal(renamed.accessTokenTimeToLive, undefined)
  assert.equal(renamed.refreshTokenTimeToLive, undefined)
  draft.accessTokenTimeToLive = 7200
  const changed = buildClientRequest(draft, saved, '', '')
  assert.equal(changed.accessTokenTimeToLive, 7200)
  assert.equal(changed.refreshTokenTimeToLive, undefined)
  draft.refreshTokenTimeToLive = 3600
  assert.equal(buildClientRequest(draft, saved, '', '').refreshTokenTimeToLive, 3600)
  assert.equal(draft.accessTokenTimeToLive, 7200)
  assert.equal(saved.accessTokenTimeToLive, 1800)
})

test('连续编辑后重新新建不携带旧标识和公钥地址，新建和内置客户端仍提交有效期', () => {
  const saved = client({ builtin: true, accessTokenTimeToLive: 1800 })
  const draft = createClientForm(saved)
  assert.equal(buildClientRequest(draft, saved, redirect, '').accessTokenTimeToLive, 1800)
  Object.assign(draft, createClientForm(null))
  const body = buildClientRequest(draft, null, '', '')
  assert.equal(body.id, undefined)
  assert.equal(body.clientId, '')
  assert.deepEqual(body.clientAuthenticationMethods, ['client_secret_basic'])
  assert.equal(body.jweJwkUrl, null)
  assert.equal(body.accessTokenTimeToLive, 3600)
  assert.equal(body.refreshTokenTimeToLive, 604800)
})

test('从加密令牌切回签名令牌，是否清空地址取决于私钥认证是否还在使用', () => {
  const saved = client({ jwtType: 'JWE', jweKeyAlg: 'RSA-OAEP-256' })
  const draft = createClientForm(saved)
  draft.jwtType = 'JWS'
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, jwkUrl)
  draft.clientAuthenticationMethods = ['client_secret_post']
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, '')
  draft.jwtType = 'JWE'
  assert.equal(buildClientRequest(draft, saved, '', '').jweJwkUrl, jwkUrl)
})

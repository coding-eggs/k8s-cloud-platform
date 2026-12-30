import { test } from 'node:test'
import assert from 'node:assert/strict'
import { apiCodes, visiblePermissions } from '../../apiCodes.ts'
import { pageCodes } from '../../pageCodes.ts'
import { canCreateHpa, canEditHpa } from '../hpaPermissions.ts'
import { logAccessDenied } from '../logLines.ts'

test('HPA 创建需要编辑页和创建权限，编辑还需读取详情，删除权限不开放编辑器', () => {
  const edit = pageCodes.hpa.edit
  const { hpaCreate, hpaUpdate, hpaGet, hpaDelete } = apiCodes
  function check(codes: string[], create: boolean, update: boolean) {
    const has = (code: string) => codes.includes(code)
    assert.equal(canCreateHpa(has), create)
    assert.equal(canEditHpa(has), update)
  }
  check([hpaGet, hpaDelete], false, false)
  check([edit, hpaGet], false, false)
  check([hpaCreate, hpaGet, hpaUpdate], false, false)
  check([edit, hpaCreate], true, false)
  check([edit, hpaUpdate], false, false)
  check([edit, hpaGet, hpaUpdate], false, true)
  check([edit, hpaGet, hpaUpdate, hpaCreate], true, true)
})

test('租户证书、告警和链路页面同时要求页面和读取权限', () => {
  const pages = [pageCodes.alert, pageCodes.mesh.traceTenant, pageCodes.certificate]
  const reads = [apiCodes.tenantTraceSearch, apiCodes.alertListTenant, apiCodes.certificateRead]
  assert.deepEqual(visiblePermissions(pages, pageCodes), [])
  assert.deepEqual(visiblePermissions(reads, pageCodes), reads)
  assert.deepEqual(visiblePermissions([...pages, ...reads], pageCodes), [...pages, ...reads])
  assert.deepEqual(visiblePermissions([pageCodes.mesh.trace, ...reads], pageCodes), reads)
  const platform = [pageCodes.mesh.trace, apiCodes.platformTraceSearch]
  assert.deepEqual(visiblePermissions(platform, pageCodes), platform)
})

test('日志在认证或授权失败时停止刷新，网络和服务端临时故障可重试', () => {
  for (const status of [401, 403]) assert.equal(logAccessDenied(status), true)
  for (const code of [401, 403, 4003, 10006, 10008]) assert.equal(logAccessDenied(200, code), true)
  for (const status of [200, 429, 500, 502, 504]) assert.equal(logAccessDenied(status), false)
})

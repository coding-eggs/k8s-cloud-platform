import { test } from 'node:test'
import assert from 'node:assert/strict'
import { apiCodes, visiblePermissions } from '../../apiCodes.ts'
import { pageCodes } from '../../pageCodes.ts'
import { logAccessDenied } from '../logLines.ts'

test('告警和链路页面同时要求页面和读取权限', () => {
  const pages = [pageCodes.alert, pageCodes.mesh.traceTenant]
  const reads = [apiCodes.tenantTraceSearch, apiCodes.alertListTenant]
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

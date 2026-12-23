import assert from 'node:assert/strict'
import test from 'node:test'
import { middlewareAvailable, middlewareStorageIssue, operatorNotice } from '../middlewareForms.ts'

const issues = { '': '默认存储类不可用', nfs: '未安装 NFS CSI' }

test('Operator 降级允许创建并显示后端提示，旧接口、无可用副本和免 Operator 的产品各按自身条件判定', () => {
  const item = { code: 'redis', name: 'Redis', chartBacked: false, operatorInstalled: true, operatorReady: false,
    modes: [], versions: [], instanceCount: 0 }
  const partial = { ...item, operatorAvailable: true, operatorMessage: '部分就绪（1/2），仍可创建实例。' }
  assert.equal(middlewareAvailable(partial), true)
  assert.equal(operatorNotice(partial), partial.operatorMessage)
  assert.equal(middlewareAvailable(item), false)
  assert.equal(middlewareAvailable({ ...item, operatorReady: true }), true)
  assert.equal(middlewareAvailable({ ...item, operatorAvailable: false }), false)
  assert.match(operatorNotice(item), /未就绪/)
  assert.equal(middlewareAvailable({ ...item, chartBacked: true }), true)
  assert.equal(operatorNotice({ ...item, chartBacked: true }), '')
})

test('部分就绪的驱动允许创建实例，只在使用该驱动时提示', () => {
  const warnings = { '': '默认驱动部分就绪', nfs: 'NFS CSI 部分就绪' }
  assert.equal(middlewareStorageIssue('mysql', 20, 'nfs', {}), '')
  assert.equal(middlewareStorageIssue('mysql', 20, 'nfs', warnings), warnings.nfs)
  assert.equal(middlewareStorageIssue('mysql', 20, undefined, warnings), warnings[''])
  assert.equal(middlewareStorageIssue('mysql', 20, 'other', warnings), '')
  assert.equal(middlewareStorageIssue('redis', 0, 'nfs', warnings), '')
})

test('无持久卷的 Redis 和 Nacos 不因存储驱动未安装被拦截', () => {
  for (const code of ['redis', 'nacos']) {
    assert.equal(middlewareStorageIssue(code, undefined, 'nfs', issues), '')
    assert.equal(middlewareStorageIssue(code, 0, '', issues), '')
    assert.equal(middlewareStorageIssue(code, 20, '', issues), issues[''])
  }
})

test('创建持久卷仅检查所选存储类，空值检查默认类', () => {
  assert.equal(middlewareStorageIssue('mysql', 5, 'nfs', issues), issues.nfs)
  assert.equal(middlewareStorageIssue('mysql', 5, 'other', issues), '')
  assert.equal(middlewareStorageIssue('milvus', undefined, undefined, issues), issues[''])
  assert.equal(middlewareStorageIssue('milvus', undefined, 'nfs', issues), issues.nfs)
})

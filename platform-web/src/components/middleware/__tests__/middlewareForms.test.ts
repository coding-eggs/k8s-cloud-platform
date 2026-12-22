import assert from 'node:assert/strict'
import test from 'node:test'
import { middlewareStorageIssue } from '../middlewareForms.ts'

const issues = { '': '默认存储类不可用', nfs: '未安装 NFS CSI' }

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

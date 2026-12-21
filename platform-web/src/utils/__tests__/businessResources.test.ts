import test from 'node:test'
import assert from 'node:assert/strict'
import { nodePortError, restrictedVolumeMessage } from '../businessResources.ts'

test('租户不能直接指定主机目录、NFS 或 CSI，平台代管可以', () => {
  for (const type of ['hostPath', 'csi', 'nfs']) {
    assert.match(restrictedVolumeMessage(type, false), /PVC/)
    assert.equal(restrictedVolumeMessage(type, true), '')
  }
})

test('租户可以继续通过 PVC 使用 NFS CSI', () => {
  for (const type of ['persistentVolumeClaim', 'configMap', 'secret', 'projected', 'emptyDir', 'downwardAPI'])
    assert.equal(restrictedVolumeMessage(type, false), '')
})

test('NodePort 空值和端口池边界允许，旧端口仅允许原值', () => {
  for (const port of [null, undefined, 30000, 32767]) assert.equal(nodePortError(port), '')
  for (const port of [29999, 32768, 30000.5]) assert.match(nodePortError(port), /30000/)
  assert.equal(nodePortError(20000, 20000), '')
  assert.match(nodePortError(20001, 20000), /30000/)
})

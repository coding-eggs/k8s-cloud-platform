import test from 'node:test'
import assert from 'node:assert/strict'
import { cloneRules, syncMessage } from '../rbacTemplate.ts'

test('编辑和提交模板时保留原来的资源名称限制及核心 API 组', () => {
  const rules = [{ apiGroups: [''], resources: ['secrets'], verbs: ['get'], resourceNames: ['demo'] }]
  const edited = cloneRules(rules)
  edited[0]!.verbs!.push('list')
  assert.deepEqual(rules[0]!.verbs, ['get'])
  assert.deepEqual(edited[0]!.resourceNames, ['demo'])
  assert.deepEqual(edited[0]!.apiGroups, [''])
})

test('保存成功时单独提示未收到模板的集群', () => {
  assert.match(syncMessage(['offline']), /offline/)
  assert.equal(syncMessage([]), '')
  assert.equal(syncMessage(undefined), '')
})

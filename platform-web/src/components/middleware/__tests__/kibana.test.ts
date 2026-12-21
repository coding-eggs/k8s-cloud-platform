import assert from 'node:assert/strict'
import test from 'node:test'
import { kibanaChange, kibanaStatus } from '../kibana.ts'

const es = { kind: 'Elasticsearch', relatedCrs: [] }
const withKibana = { ...es, relatedCrs: [{ kind: 'Kibana', name: 'es-demo' }] }

test('实时对象可读时，按 Kibana 是否存在回显开关', () => {
  assert.equal(kibanaStatus(es), false)
  assert.equal(kibanaStatus(withKibana), true)
  assert.equal(kibanaStatus({ ...withKibana, unreadableRelatedKinds: ['Other'] }), true)
})

test('Kibana 无权读取、主对象缺失、详情读取失败都保留未知状态', () => {
  assert.equal(kibanaStatus({ ...es, unreadableRelatedKinds: ['Kibana'] }), null)
  assert.equal(kibanaStatus({ ...withKibana, kind: null }), null)
  assert.equal(kibanaStatus(null), null)
  assert.equal(kibanaStatus(undefined), null)
})

test('未知状态下保存规格不会随请求创建或删除 Kibana', () => {
  for (const value of [null, true, false]) {
    assert.equal(kibanaChange(null, value), undefined)
    assert.equal(kibanaChange(value, null), undefined)
  }
  const kibana = kibanaChange(kibanaStatus({ ...es, unreadableRelatedKinds: ['Kibana'] }), false)
  assert.deepEqual(JSON.parse(JSON.stringify({ replicas: 5, kibana })), { replicas: 5 })
})

test('只在明确切换开关时提交 Kibana 的目标状态', () => {
  assert.equal(kibanaChange(true, true), undefined)
  assert.equal(kibanaChange(false, false), undefined)
  assert.equal(kibanaChange(false, true), true)
  assert.equal(kibanaChange(true, false), false)
})

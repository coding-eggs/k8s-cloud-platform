import assert from 'node:assert/strict'
import test from 'node:test'
import { pipelineGate } from '../pipelineGate.ts'

test('Tekton 可用时，降级原因只提示，无运行限制', () => {
  assert.deepEqual(pipelineGate({ available: true, warning: '部分副本未就绪' }), {
    issue: '', warning: '部分副本未就绪',
  })
  assert.deepEqual(pipelineGate({ available: true }), { issue: '', warning: '' })
})

test('Tekton 或工作区不可用时优先提示阻断原因，缺少探测结果时也不能运行', () => {
  assert.deepEqual(pipelineGate({ available: false, reason: '缺少工作区存储', warning: '部分副本未就绪' }), {
    issue: '缺少工作区存储', warning: '',
  })
  assert.match(pipelineGate(null).issue, /重新探测/)
  assert.match(pipelineGate({ available: false }).issue, /重新探测/)
})

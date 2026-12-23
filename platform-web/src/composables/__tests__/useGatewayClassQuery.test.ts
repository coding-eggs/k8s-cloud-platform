import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, ref } from 'vue'
import { useGatewayClassQuery } from '../useGatewayClassQuery.ts'

function mount(t: test.TestContext) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const cluster = ref('A')
  const enabled = ref(false)
  const requests: Array<PromiseWithResolvers<string> & { id: string }> = []
  const query = scope.run(() => useGatewayClassQuery(cluster, enabled, id => {
    const request = { id, ...Promise.withResolvers<string>() }
    requests.push(request)
    return request.promise
  }))!
  return { ...query, cluster, enabled, requests }
}

test('探测中、缺少 Gateway API 时不请求，确认能力后仅查一次，刷新能力使旧结果失效', async t => {
  const { state, data, load, cluster, enabled, requests } = mount(t)
  await load()
  assert.equal(state.value, 'idle')
  assert.equal(requests.length, 0)
  enabled.value = true
  await Promise.resolve()
  assert.equal(state.value, 'loading')
  assert.equal(requests.length, 1)
  requests[0].resolve('A')
  await Promise.resolve()
  assert.equal(data.value, 'A')
  cluster.value = 'B'
  enabled.value = false
  assert.equal(data.value, undefined)
  await load()
  assert.equal(requests.length, 1)
  enabled.value = true
  await Promise.resolve()
  enabled.value = false
  requests[1].resolve('过期的 B')
  await Promise.resolve()
  assert.equal(state.value, 'idle')
  assert.equal(data.value, undefined)
  enabled.value = true
  await Promise.resolve()
  assert.deepEqual(requests.map(r => r.id), ['A', 'B', 'B'])
  requests[2].resolve('新的 B')
  await Promise.resolve()
  assert.equal(data.value, '新的 B')
})

test('切回原集群时忽略旧响应和旧错误，仅当前请求可结束加载', async t => {
  const { state, data, cluster, enabled, requests } = mount(t)
  enabled.value = true
  await Promise.resolve()
  cluster.value = 'B'
  await Promise.resolve()
  cluster.value = 'A'
  await Promise.resolve()
  assert.deepEqual(requests.map(r => r.id), ['A', 'B', 'A'])
  requests[1].reject(new Error('B 读取失败'))
  await Promise.resolve()
  assert.equal(state.value, 'loading')
  requests[2].resolve('新的 A')
  await Promise.resolve()
  requests[0].resolve('过期的 A')
  await Promise.resolve()
  assert.equal(data.value, '新的 A')
  assert.equal(state.value, 'loaded')
})

test('手动刷新失败与空数据区分，重试成功可恢复', async t => {
  const { state, data, load, enabled, requests } = mount(t)
  enabled.value = true
  await Promise.resolve()
  requests[0].reject(new Error('读取失败'))
  await Promise.resolve()
  assert.equal(state.value, 'error')
  const retry = load()
  await Promise.resolve()
  requests[1].resolve('')
  await retry
  assert.equal(state.value, 'loaded')
  assert.equal(data.value, '')
})

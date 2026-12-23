import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, ref } from 'vue'
import { createClusterComponentState } from '../clusterComponentState.ts'

const flush = () => new Promise<void>(resolve => setImmediate(resolve))
const healthy = { ci: { available: true, reason: null, missing: [] } }
const absent = { ci: { available: false, reason: '请先安装 Tekton', missing: ['Tekton'] } }

function mount() {
  const scope = effectScope()
  const id = ref('A')
  const allowed = ref(true)
  const requests: PromiseWithResolvers<typeof healthy | typeof absent>[] = []
  const refresh = Promise.withResolvers<string[]>()
  const state = scope.run(() => createClusterComponentState(id, {
    componentFlags: () => {
      const next = Promise.withResolvers<typeof healthy | typeof absent>()
      requests.push(next)
      return next.promise
    },
    components: async () => [],
    refreshComponents: () => refresh.promise,
  }, () => allowed.value, () => allowed.value))!
  return { id, allowed, state, requests, refresh, scope }
}

test('降级保留操作，硬阻断和重新探测优先于旧警告', async t => {
  const { state, requests, scope, id } = mount()
  t.after(() => scope.stop())
  const warning = 'Tekton 部分就绪（1/2）'
  const partial = { ci: { ...healthy.ci, warning } }
  requests[0]!.resolve(partial)
  await flush()
  assert.equal(state.available('ci'), true)
  assert.equal(state.unavailableReason('ci'), '')
  assert.equal(state.notice('ci'), warning)
  id.value = 'B'
  assert.equal(state.warning('ci'), '')
  assert.match(state.notice('ci'), /正在检查/)
  const blocked = { ci: { ...absent.ci, warning } }
  requests[1]!.resolve(blocked)
  await flush()
  assert.equal(state.available('ci'), false)
  assert.equal(state.warning('ci'), '')
  assert.equal(state.notice('ci'), absent.ci.reason)
})

test('切换 A → B → A 后，早期成功响应不能覆盖最新禁用原因', async t => {
  const { id, state, requests, scope } = mount()
  t.after(() => scope.stop())
  id.value = 'B'
  id.value = 'A'
  assert.match(state.unavailableReason('ci'), /正在检查/)
  requests[2]!.resolve(absent)
  await flush()
  requests[0]!.resolve(healthy)
  requests[1]!.resolve(healthy)
  await flush()
  assert.equal(state.available('ci'), false)
  assert.match(state.unavailableReason('ci'), /安装 Tekton/)
})

test('探测失败可重试，刷新和撤销权限立即禁止使用，迟到响应无效', async t => {
  const { state, requests, refresh, scope, allowed } = mount()
  t.after(() => scope.stop())
  requests[0]!.reject(new Error('timeout'))
  await flush()
  assert.match(state.unavailableReason('ci'), /重新探测/)
  const retry = state.load()
  requests[1]!.resolve(healthy)
  await retry
  assert.equal(state.available('ci'), true)
  const pending = state.refresh()
  assert.equal(state.available('ci'), false)
  assert.match(state.unavailableReason('ci'), /正在检查/)
  refresh.resolve([])
  await flush()
  allowed.value = false
  requests[2]!.resolve(healthy)
  await pending
  assert.equal(state.available('ci'), false)
  assert.match(state.unavailableReason('ci'), /无权/)
  assert.equal(requests.length, 3)
})

test('刷新 API 能力失败时不恢复原有的可用状态', async t => {
  const { state, requests, scope } = mount()
  t.after(() => scope.stop())
  requests[0]!.resolve(healthy)
  await flush()
  assert.equal(state.available('ci'), true)
  const probe = Promise.withResolvers<void>()
  const pending = state.refresh(() => probe.promise)
  assert.equal(state.available('ci'), false)
  probe.reject(new Error('offline'))
  await assert.rejects(pending, /offline/)
  assert.match(state.unavailableReason('ci'), /重新探测/)
})

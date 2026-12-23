import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, ref } from 'vue'
import type { K8sClusterCapability, K8sComponentFlag } from '../../types'
import { createClusterComponentState } from '../clusterComponentState.ts'
import { useCalicoCapability } from '../useCalicoCapability.ts'

const warning = 'Calico 部分节点未就绪'
const ready: K8sComponentFlag = { available: true, missing: [] }
const degraded = { ...ready, warning }
const blocked = { available: false, missing: ['Calico'], reason: '请先安装 Calico' }
const api = { 'projectcalico.org': ['v3'], 'crd.projectcalico.org': ['v1'] }

async function mount(t: test.TestContext, network: K8sComponentFlag, ipam: K8sComponentFlag) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const cluster = ref('A')
  const versions = ref<K8sClusterCapability>(api)
  const loading = ref(false)
  const state = scope.run(() => createClusterComponentState(cluster, {
    componentFlags: async id => id === 'A' ? { network, ipam } : { network: ready, ipam: ready },
    components: async () => [],
    refreshComponents: async () => [],
  }, () => true, () => true))!
  const access = scope.run(() => useCalicoCapability(versions, loading, state))!
  await Promise.resolve()
  return { cluster, versions, loading, access }
}

test('Calico 降级保留网络、策略和 IPAM 操作，同一页面只提示一次', async t => {
  const { access } = await mount(t, degraded, { ...ready, warning: ' ' + warning + ' ' })
  assert.equal(access.hasCalico.value, true)
  assert.equal(access.hasCalicoCrd.value, true)
  assert.equal(access.policyReason.value, '')
  assert.equal(access.calicoNotice.value, warning)
  assert.equal(access.policyNotice.value, warning)
  assert.equal(access.ipamNotice.value, warning)
})

test('可选提示与旧响应兼容，IPAM 独有的提示不影响其他页面', async t => {
  const { access } = await mount(t, { ...ready, warning: null }, degraded)
  assert.equal(access.calicoNotice.value, '')
  assert.equal(access.policyNotice.value, '')
  assert.equal(access.ipamNotice.value, warning)
  assert.equal(access.hasCalicoCrd.value, true)
})

test('仅 IPAM 受限时网络仍可编辑，混合页面显示 IPAM 原因', async t => {
  const { access } = await mount(t, degraded, { ...blocked, reason: 'IPAMBlock 状态未知' })
  assert.equal(access.hasCalico.value, true)
  assert.equal(access.hasCalicoCrd.value, false)
  assert.equal(access.calicoNotice.value, warning)
  assert.match(access.ipamNotice.value, /IPAMBlock 状态未知/)
  assert.ok(!access.ipamNotice.value.includes(warning))
})

test('IPAM 缺少 v1 时使用后端原因，不重复提示或禁用 v3 网络操作', async t => {
  const reason = '未探测到 crd.projectcalico.org/v1，请检查 Calico 安装状态并刷新集群能力'
  const { access, versions, cluster } = await mount(t, degraded, { ...blocked, reason })
  versions.value = { 'projectcalico.org': ['v3'] }
  assert.equal(access.hasCalicoCrd.value, false)
  assert.equal(access.ipamNotice.value, 'IPAM 查询不可用，' + reason)
  assert.equal(access.hasCalico.value, true)
  assert.equal(access.policyReason.value, '')
  assert.equal(access.calicoNotice.value, warning)
  versions.value = api
  assert.equal(access.hasCalicoCrd.value, false)
  cluster.value = 'B'
  await Promise.resolve()
  assert.equal(access.hasCalicoCrd.value, true)
  assert.equal(access.ipamNotice.value, '')
})

test('组件硬拦优先显示原因，不能显示降级提示或开放操作', async t => {
  const { access } = await mount(t, { ...blocked, warning }, blocked)
  assert.equal(access.hasCalico.value, false)
  assert.equal(access.hasCalicoCrd.value, false)
  assert.equal(access.calicoNotice.value, blocked.reason)
  assert.equal(access.policyNotice.value, blocked.reason)
  assert.equal(access.ipamNotice.value, blocked.reason)
})

test('API 探测失败优先提示阻断原因，旧版策略可用，缺 IPAM 接口不锁定地址池', async t => {
  const { versions, loading, access } = await mount(t, degraded, degraded)
  versions.value = { 'crd.projectcalico.org': ['v1'] }
  assert.equal(access.hasCalico.value, false)
  assert.match(access.calicoNotice.value, /projectcalico.org\/v3/)
  assert.equal(access.policyReason.value, '')
  assert.equal(access.policyNotice.value, warning)
  versions.value = { 'projectcalico.org': ['v3'] }
  assert.equal(access.hasCalico.value, true)
  assert.equal(access.hasCalicoCrd.value, false)
  assert.match(access.ipamNotice.value, /crd.projectcalico.org\/v1/)
  assert.ok(!access.ipamNotice.value.includes(warning))
  loading.value = true
  assert.match(access.policyNotice.value, /正在检查/)
  versions.value = {}
  loading.value = false
  assert.match(access.policyNotice.value, /重新探测/)
})

test('切换集群会立即清除旧提示，新集群没有 warning 时恢复普通展示', async t => {
  const { access, cluster } = await mount(t, degraded, degraded)
  cluster.value = 'B'
  assert.match(access.calicoNotice.value, /正在检查/)
  assert.equal(access.hasCalico.value, false)
  await Promise.resolve()
  assert.equal(access.calicoNotice.value, '')
  assert.equal(access.policyNotice.value, '')
  assert.equal(access.ipamNotice.value, '')
  assert.equal(access.hasCalico.value, true)
})

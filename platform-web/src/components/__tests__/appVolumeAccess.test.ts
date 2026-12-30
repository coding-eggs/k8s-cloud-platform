import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import * as codes from '../../apiCodes.ts'
import * as pages from '../../pageCodes.ts'
import * as resources from '../../utils/businessResources.ts'

// 使用实际权限 store 和应用表单校验，模拟 /user/me 及视图切换。
function load(path: string, imports: Record<string, unknown>) {
  const text = readFileSync(new URL(path, import.meta.url), 'utf8')
  const script = ts.transpileModule(text, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const exports: Record<string, any> = {}
  runInNewContext(script, { exports, require: (name: string) => imports[name] ?? {} })
  return exports
}

const { volumeProblems } = load('../app-release/desiredFormUtil.ts', { '@/utils/businessResources': resources })

function session() {
  let changed!: () => void
  let tenant: {tenantId: string} | null = { tenantId: 'tenant' }
  const me = {
    canManageRestrictedResources: undefined as boolean | undefined,
    canUseAppHostPath: undefined as boolean | undefined,
    canSwitchToPlatform: true, platformRoles: [] as string[], permissions: [] as string[],
  }
  const userApi = { me: async () => me }
  const store = load('../../stores/permission.ts', {
    vue, '@/api': { userApi }, '@/apiCodes': codes, '@/pageCodes': pages,
    '@/auth/oauth': {
      getCurrentTenant: () => tenant, getAccessToken: () => 'test',
      onTokenChanged: (callback: () => void) => { changed = callback },
    },
  })
  return { perm: store.usePermission(), me, userApi, toPlatform() { tenant = null; changed() } }
}

test('旧版 API 只开放应用 hostPath，复制、灰度仍校验路径及其他卷类型', async () => {
  const { perm, me } = session()
  const desired = { volumes: [
    { type: 'hostPath', name: 'movie-data', hostPath: { path: '/movie' } },
    { type: 'nfs', name: 'nfs', nfs: { server: 'server', path: '/share' } },
    { type: 'csi', name: 'csi', csi: { driver: 'driver' } },
    { type: 'persistentVolumeClaim', name: 'data', persistentVolumeClaim: { claimName: '@copy-pvc' } },
  ] }
  await perm.load()
  assert.match(volumeProblems(desired, perm)[0], /PVC/)
  me.canUseAppHostPath = true
  await perm.load()
  const [hostPath, nfs, csi, pvc] = volumeProblems(desired, perm, new Set(['@copy-pvc']))
  assert.equal(hostPath, '')
  assert.equal(pvc, '')
  assert.match(nfs, /PVC/)
  assert.match(csi, /PVC/)
  assert.equal(perm.canManageRestrictedResources, false)
  assert.match(resources.restrictedVolumeMessage('hostPath', perm.canManageRestrictedResources), /PVC/)
  desired.volumes[0].hostPath!.path = 'relative'
  assert.match(volumeProblems(desired, perm)[0], /绝对路径/)
})

test('切入租户后的受限配置权限适用于应用和工作负载，不授予平台角色、终端或集群管理权限', async () => {
  const { perm, me } = session()
  const desired = { volumes: [
    { type: 'hostPath', name: 'data', hostPath: { path: '/movie' } },
    { type: 'nfs', name: 'share', nfs: { server: 'server', path: '/share' } },
    { type: 'csi', name: 'driver', csi: { driver: 'driver' } },
  ] }
  me.canManageRestrictedResources = true
  await perm.load()
  assert.equal(perm.isAdmin, false)
  assert.equal(perm.canExecClusterPod, false)
  assert.equal(perm.canExecPod('tenant'), false)
  assert.equal(perm.has(codes.apiCodes.clusterManage), false)
  assert.equal(perm.canManageRestrictedResources, true)
  assert.equal(perm.canUseAppHostPath, true)
  assert.deepEqual([...volumeProblems(desired, perm)], ['', '', ''])
  for (const { type } of desired.volumes) {
    assert.equal(resources.restrictedVolumeMessage(type, perm.canManageRestrictedResources), '')
  }
  desired.volumes[1].nfs!.server = ''
  assert.match(volumeProblems(desired, perm)[1], /NFS/)
  me.canManageRestrictedResources = false
  me.canUseAppHostPath = true
  me.permissions = [codes.apiCodes.podExec]
  await perm.load()
  assert.equal(perm.canExecPod('tenant'), true)
  assert.equal(perm.canExecPod('other'), false)
  assert.equal(perm.canUseAppHostPath, false)
  assert.equal(perm.canManageRestrictedResources, false)
  for (const problem of volumeProblems(desired, perm)) assert.match(problem, /PVC/)
})

test('切换身份和权限复核失败时清除资格，显式拒绝优先于旧版兼容判断', async () => {
  const { perm, me, toPlatform, userApi } = session()
  me.canManageRestrictedResources = true
  await perm.load()
  assert.equal(perm.canUseAppHostPath, true)
  toPlatform()
  assert.equal(perm.canManageRestrictedResources, false)
  assert.equal(perm.canUseAppHostPath, false)
  me.platformRoles = ['admin']
  me.canManageRestrictedResources = false
  await perm.load()
  assert.equal(perm.canManageRestrictedResources, false)
  me.canManageRestrictedResources = undefined
  me.canUseAppHostPath = false
  await perm.load()
  assert.equal(perm.canManageRestrictedResources, true)
  assert.equal(perm.canUseAppHostPath, false)
  me.canUseAppHostPath = undefined
  await perm.load()
  assert.equal(perm.canUseAppHostPath, true)
  userApi.me = async () => { throw new Error('failed') }
  await perm.load()
  assert.equal(perm.canManageRestrictedResources, false)
  assert.equal(perm.canUseAppHostPath, false)
})

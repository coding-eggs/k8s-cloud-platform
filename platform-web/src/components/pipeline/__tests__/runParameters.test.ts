import test from 'node:test'
import assert from 'node:assert/strict'
import type { AppServiceRow, PipelineCanvasNode, PipelineRun } from '../../../types.ts'
import {
  buildParameters, deploymentActive, imageRepo, imageTagError, imageTagPreview, javaOptions, profileError, previewPins, previousParameters, runSummary,
  defaultDeployment, deploymentAfterMask, deploymentPlan, deploymentRows, selectAllServices, imageRegistryIssue, imageRegistryWarnings,
} from '../runParameters.ts'

const git = { id: 'git', type: 'git', config: { revision: 'main', repo: 'https://git.example.com/project' } }
const java = { id: 'java', type: 'java', config: {} }
const image = { id: 'image', type: 'image', config: { imageName: 'backend', registryConnectionId: 'reg' } }
const autoDeploy = { nodeId: image.id, appId: 'app', serviceKey: 'backend' }
const nodes = [git, java, image]
const lastRun = {
  canvasJson: JSON.stringify({ nodes, edges: [] }),
  parametersJson: JSON.stringify({
    revisionOverrides: { git: 'feature/login' }, mavenProfiles: { java: 'ci' }, skipTests: { java: false },
    imageTags: { image: 'v1' }, autoDeploy,
  }),
  sourceJson: JSON.stringify([{ nodeId: 'git', sha: 'a'.repeat(40) }]),
} as PipelineRun

test('只拦截选中且使用失效连接的镜像节点，不影响屏蔽推送或使用另一仓库', () => {
  const managed = { id: 'reg', name: '项目仓库', endpoint: 'harbor', componentIssue: 'Harbor 未就绪' }
  const other = { id: 'other', name: '外部仓库', endpoint: 'other' }
  assert.match(imageRegistryIssue(nodes, [managed, other]), /image.*项目仓库.*Harbor 未就绪/)
  assert.equal(imageRegistryIssue([git, java], [managed]), '')
  assert.equal(imageRegistryIssue([{ ...image, config: { registryConnectionId: 'other' } }], [managed, other]), '')
  assert.match(imageRegistryIssue(nodes, []), /检查配置和授权/)
})

test('Harbor 降级保留镜像推送，只提示本次选用的连接且不会覆盖硬拦截', () => {
  const registry = { id: 'reg', name: '项目仓库', endpoint: 'harbor', componentWarning: '部分副本未就绪' }
  const inactive = { ...registry, id: 'unused', name: '未选中的仓库' }
  const active = [...nodes, { ...image, id: 'second' }]
  assert.equal(imageRegistryIssue(active, [registry]), '')
  assert.deepEqual(imageRegistryWarnings(active, [registry, inactive]), ['仓库「项目仓库」部分副本未就绪'])
  assert.deepEqual(imageRegistryWarnings([git, java], [registry]), [])
  const failed = { ...registry, componentIssue: 'Harbor 已卸载' }
  assert.match(imageRegistryIssue(active, [failed]), /已卸载/)
  assert.deepEqual(imageRegistryWarnings(active, [failed]), [])
})

test('默认 Maven 命令支持 Profile 和测试选项，自定义脚本只开放显式引用的参数', () => {
  assert.deepEqual(javaOptions(java), { profile: true, profileRequired: false, tests: true, defaultSkip: true })
  const node = (command: string): PipelineCanvasNode => ({ ...java, config: { command } })
  const pinned = node('mvn -Pdev -DskipTests package')
  assert.deepEqual(buildParameters([pinned], { mavenProfiles: { java: 'prod' }, skipTests: { java: false } }), {})
  const expectProfile = node('mvn -P${MAVEN_PROFILE} -DskipTests package')
  assert.equal(javaOptions(expectProfile).tests, false)
  assert.equal(profileError(expectProfile, {}), '请填写 Maven Profile')
  const expectSkip = javaOptions(node('mvn -Pdev -DskipTests=${SKIP_TESTS} package'))
  assert.equal(expectSkip.defaultSkip, false)
  assert.equal(expectSkip.profile, false)
  assert.equal(expectSkip.tests, true)
})

test('空分支表示仓库 HEAD，false 表示执行测试，留空和被屏蔽的节点不传参', () => {
  assert.deepEqual(buildParameters(nodes, { revisionOverrides: { git: 'main' }, imageTag: ' ' }), {})
  const params = buildParameters([git, java], {
    revisionOverrides: { git: '', masked: 'develop' }, skipTests: { java: false },
    imageTagMode: 'fixed', imageTag: 'unused', autoDeploy,
  })
  assert.deepEqual(params, { revisionOverrides: { git: '' }, skipTests: { java: false } })
})

test('更换分支或屏蔽节点时不得提交旧 SHA', () => {
  const old = [{ nodeId: git.id, repo: git.config.repo, revision: 'main', sha: 'b'.repeat(40) }]
  assert.deepEqual(previewPins([git], old, {}), { git: 'b'.repeat(40) })
  assert.deepEqual(previewPins([git], old, { revisionOverrides: { git: 'develop' } }), {})
  assert.deepEqual(previewPins([], old, {}), {})
  assert.deepEqual(previewPins([git], [{ ...old[0]!, revision: '' }], { revisionOverrides: { git: '' } }),
    { git: 'b'.repeat(40) })
})

test('复用上次参数保留分支和发布目标，忽略历史 SHA、已换仓库的节点和被屏蔽节点', () => {
  const previous = previousParameters(nodes, lastRun)
  assert.deepEqual(previous.autoDeploy, { appId: 'app', targets: [{ nodeId: image.id, serviceKey: 'backend' }] })
  assert.deepEqual(previous.draft, {
    revisionOverrides: { git: 'feature/login' }, mavenProfiles: { java: 'ci' }, skipTests: { java: false },
    imageTagMode: 'fixed', imageTag: 'v1',
  })
  const changed = previousParameters([
    { ...git, config: { repo: 'other' } },
    java,
    { ...image, config: { imageName: 'other' } },
  ], { ...lastRun, maskedNodesJson: '["java"]' })
  assert.equal(changed.autoDeploy, undefined)
  assert.deepEqual(buildParameters(nodes, changed.draft), {})
})

test('旧运行可从快照恢复分支和固定 Tag，运行序号等动态 Tag 重新生成', () => {
  const fixed = { ...image, config: { ...image.config, tagSource: 'fixed', fixedTag: 'stable' } }
  const { draft } = previousParameters(nodes, {
    ...lastRun, parametersJson: null,
    canvasJson: JSON.stringify({ nodes: [fixed, { ...git, config: { ...git.config, revision: 'staging' } }] }),
  })
  assert.deepEqual(draft.revisionOverrides, { git: 'staging' })
  assert.equal(draft.imageTag, 'stable')
  assert.equal(draft.imageTagMode, 'fixed')
  assert.equal(previousParameters(nodes, { ...lastRun, parametersJson: null }).draft.imageTag, '')
})

test('Profile 可用逗号分隔，不接受空值片段、命令或无效 Tag', () => {
  for (const profile of ['dev,prod', 'ci.test_1', 'one-two']) {
    assert.equal(profileError(java, { mavenProfiles: { java: profile } }), '')
  }
  for (const profile of ['prod -DskipTests', 'a,,b', 'x'.repeat(129)]) {
    assert.ok(profileError(java, { mavenProfiles: { java: profile } }))
  }
  for (const tag of ['.invalid', 'feature/login', 'a'.repeat(129)]) {
    assert.ok(imageTagError(tag))
  }
})

test('按镜像仓库 host、端口与 Harbor 项目段匹配，不重复添加', () => {
  const connections = [{ id: 'reg', name: 'reg', endpoint: 'https://harbor.example:9443/path', project: 'proj' }]
  assert.equal(imageRepo(image, connections), 'harbor.example:9443/proj/backend')
  assert.equal(imageRepo({ ...image, config: { ...image.config, imageName: 'proj/backend' } }, connections),
    'harbor.example:9443/proj/backend')
  assert.equal(imageRepo(image, []), '')
})

test('构建结束后继续跟踪等待或执行中的部署', () => {
  assert.equal(deploymentActive({ ...lastRun, deployStatus: 'WAITING' }), true)
  assert.equal(deploymentActive({ ...lastRun, deployStatus: 'DEPLOYING' }), true)
  assert.equal(deploymentActive({ ...lastRun, deployStatus: 'FAILED' }), false)
  assert.equal(deploymentActive({ ...lastRun, deployStatus: 'SUCCEEDED' }), false)
  assert.equal(deploymentActive(lastRun), false)
})

test('画布摘要展示本次运行的值，原始配置保持不变', () => {
  const draft = buildParameters(nodes, previousParameters(nodes, lastRun).draft)
  assert.equal(runSummary(git, draft), 'feature/login · https://git.example.com/project')
  assert.equal(runSummary(java, draft), 'Profile ci · 执行测试')
  assert.equal(runSummary(image, draft), 'v1 · backend')
  assert.equal(runSummary(git), 'main · https://git.example.com/project')
  assert.equal(runSummary(java), '跳过测试')
  assert.equal(runSummary(image), 'Git 短 SHA · backend')
})

const connections = [{ id: 'reg', name: 'reg', endpoint: 'https://harbor.example', project: 'proj' }]
const worker = { ...image, id: 'worker', config: { ...image.config, imageName: 'worker' } }

test('固定 Tag 必填，只传给本次构建的镜像，切回继承时忽略手填值', () => {
  const draft = { imageTagMode: 'fixed' as const, imageTag: '  v1.8.2  ' }
  assert.equal(imageTagError(draft.imageTag), '')
  assert.ok(imageTagError(' '))
  assert.equal(imageTagError('a'.repeat(128)), '')
  assert.deepEqual(buildParameters([git, java], draft), {})
  assert.deepEqual(buildParameters(nodes, draft), { imageTags: { image: 'v1.8.2' } })
  const all = buildParameters([...nodes, worker], draft)
  assert.deepEqual(all, { imageTags: { image: 'v1.8.2', worker: 'v1.8.2' } })
  assert.equal(runSummary(worker, all), 'v1.8.2 · worker')
  assert.deepEqual(buildParameters([...nodes, worker], { ...draft, imageTagMode: 'inherit' }), {})
})

test('动态 Tag 只覆盖运行中的镜像，画布、部署预览和复用历史保持所选规则', () => {
  const fixed = { ...image, config: { ...image.config, tagSource: 'fixed', fixedTag: 'old' } }
  const active = [git, java, fixed, worker]
  for (const [mode, label] of [['time', '时间戳'], ['git-sha', 'Git 短 SHA'], ['run-id', '本次运行序号']] as const) {
    const draft = { imageTagMode: mode, imageTag: 'unused' }
    const params = buildParameters(active, draft)
    assert.deepEqual(params, { imageTagSources: { image: mode, worker: mode } })
    assert.deepEqual(buildParameters([git, worker], draft), { imageTagSources: { worker: mode } })
    assert.deepEqual(buildParameters([git, java], draft), {})
    assert.deepEqual(imageTagPreview(fixed, params), { fixed: false, label })
    assert.equal(runSummary(fixed, params), label + ' · backend')
    const run = { ...lastRun, canvasJson: JSON.stringify({ nodes: active }), parametersJson: JSON.stringify(params) }
    const restored = previousParameters(active, run)
    assert.equal(restored.draft.imageTagMode, mode)
    assert.equal(restored.draft.imageTag, '')
    assert.deepEqual(buildParameters(active, restored.draft).imageTagSources, params.imageTagSources)
  }
  assert.deepEqual(imageTagPreview(fixed), { fixed: true, label: 'old' })
})

test('上次沿用节点配置时保留继承模式，不把某个节点的固定值设成共用 Tag', () => {
  const fixed = { ...image, config: { ...image.config, tagSource: 'fixed', fixedTag: 'old' } }
  const run = { ...lastRun, canvasJson: JSON.stringify({ nodes: [fixed, worker] }), parametersJson: '{}' }
  const restored = previousParameters([fixed, worker], run)
  assert.equal(restored.tagNotRestored, false)
  assert.equal(restored.draft.imageTagMode, 'inherit')
  assert.deepEqual(buildParameters([fixed, worker], restored.draft), {})
})

test('动态来源不一致或与同名固定值混用时，复用历史不替用户选择', () => {
  for (const params of [
    { imageTagSources: { image: 'time', worker: 'run-id' } },
    { imageTagSources: { image: 'time' }, imageTags: { worker: 'time' } },
    { imageTagSources: { image: 'git-sha' } },
  ]) {
    const run = { ...lastRun, canvasJson: JSON.stringify({ nodes: [image, worker] }), parametersJson: JSON.stringify(params) }
    const restored = previousParameters([image, worker], run)
    assert.equal(restored.tagNotRestored, true)
    assert.equal(restored.draft.imageTagMode, 'inherit')
    assert.deepEqual(buildParameters([image, worker], restored.draft), {})
  }
})

test('复用历史时不把不同或部分镜像的 Tag 套用到所有节点', () => {
  const images = [image, worker]
  const run = (imageTags: Record<string, string>) => ({
    ...lastRun, canvasJson: JSON.stringify({ nodes: images }), parametersJson: JSON.stringify({ imageTags }),
  })
  const same = run({ image: 'v1', worker: 'v1' })
  assert.equal(previousParameters(images, same).draft.imageTag, 'v1')
  const mixed = run({ image: 'v1', worker: 'v2' })
  assert.equal(previousParameters([worker], mixed).draft.imageTag, 'v2')
  for (const previous of [mixed, run({ image: 'v1' }), lastRun, { ...same, maskedNodesJson: '["worker"]' }]) {
    const { draft, tagNotRestored } = previousParameters(images, previous)
    assert.equal(tagNotRestored, true)
    assert.equal(draft.imageTag, '')
    assert.deepEqual(buildParameters(images, draft), {})
  }
})
const backend = { nodeId: image.id, serviceKey: 'api' }
const job = { nodeId: image.id, serviceKey: 'job' }
const cron = { nodeId: worker.id, serviceKey: 'cron' }
const plan = { appId: 'app', targets: [backend, job, cron] }
function service(key: string, repo: string, pending?: string): AppServiceRow {
  return { key, desired: { imageRepo: 'harbor.example/proj/' + repo }, pending } as AppServiceRow
}

test('应用的五个服务均可见，按仓库匹配不同节点，同一镜像可供多个服务使用', () => {
  const rows = deploymentRows([
    service('api', 'backend'), service('job', 'backend'), service('cron', 'worker'),
    service('ui', 'other'), service('settings', 'worker', 'CHANGED'),
  ], [image, worker], connections)
  assert.equal(rows.length, 5)
  assert.match(rows[3]!.reason, /没有匹配/)
  assert.match(rows[4]!.reason, /待发布/)
  assert.deepEqual(selectAllServices(rows, new Map()), plan.targets)
  assert.deepEqual(defaultDeployment([image, worker]), { appId: '', targets: [] })
})

test('屏蔽上游后隐藏所有下游镜像对应的服务，原本不匹配的服务仍可见，恢复后可重新全选', () => {
  const services = [service('api', 'backend'), service('job', 'backend'), service('cron', 'worker'), service('ui', 'other')]
  const masked = deploymentRows(services, [], connections, [java, image, worker])
  assert.deepEqual(masked.map(row => row.serviceKey), ['ui'])
  assert.deepEqual(selectAllServices(masked, new Map()), [])
  const restored = deploymentRows(services, [image, worker], connections)
  assert.equal(restored.length, 4)
  assert.deepEqual(selectAllServices(restored, new Map()), plan.targets)
})

test('全部屏蔽后保留部署应用，恢复镜像不自动勾选之前的服务', () => {
  const draft = { appId: 'app', targets: [
    { serviceKey: 'api', nodeId: image.id }, { serviceKey: 'job', nodeId: '' },
  ] }
  const paused = deploymentAfterMask(draft, [])
  assert.deepEqual(paused, { appId: 'app', targets: [] })
  assert.equal(buildParameters([git, java], { autoDeploy: paused }).autoDeploy, undefined)
  const restored = deploymentAfterMask(paused, [image])
  assert.deepEqual(restored, { appId: 'app', targets: [] })
  assert.equal(buildParameters(nodes, { autoDeploy: restored }).autoDeploy, undefined)
})

test('同仓库还有运行节点时保留服务，全选和镜像 Tag 仅使用运行中的节点', () => {
  const alternate = { ...image, id: 'alternate' }
  const rows = deploymentRows([service('api', 'backend'), service('cron', 'worker')], [alternate], connections, [image, worker])
  assert.deepEqual(rows.map(row => row.serviceKey), ['api'])
  assert.deepEqual(selectAllServices(rows, new Map([['api', image.id]])), [{ serviceKey: 'api', nodeId: alternate.id }])
  assert.deepEqual(buildParameters([alternate], { imageTagMode: 'fixed', imageTag: 'new' }),
    { imageTags: { alternate: 'new' } })
})

test('未上线、待删除和灰度服务显示禁用原因，批量勾选会略过这些行', () => {
  const rows = deploymentRows([
    service('new', 'backend', 'ADDED'), service('deleting', 'backend', 'DELETED'),
    { ...service('canary', 'backend'), canary: {} } as AppServiceRow,
  ], [image], connections)
  assert.deepEqual(rows.map(r => r.reason), ['服务尚未上线', '服务待删除', '正在灰度发布'])
  assert.deepEqual(selectAllServices(rows, new Map()), [])
})

test('同仓库存在多个候选时必须明确指定来源，再次全选保留已选节点', () => {
  const other = { ...image, id: 'other' }
  const rows = deploymentRows([service('api', 'backend')], [image, other], connections)
  assert.deepEqual(rows[0]!.candidates, [image, other])
  assert.deepEqual(selectAllServices(rows, new Map()), [{ serviceKey: 'api', nodeId: '' }])
  assert.deepEqual(selectAllServices(rows, new Map([['api', 'other']])), [{ serviceKey: 'api', nodeId: 'other' }])
})

test('恢复同一应用多个明确的默认目标，不把不同应用的默认值混在一起', () => {
  const a = { ...image, config: { ...image.config, deployAppId: 'app', deployServiceKey: 'api' } }
  const b = { ...worker, config: { ...worker.config, deployAppId: 'app', deployServiceKey: 'cron' } }
  const c = { ...a, id: 'prod', config: { ...a.config, deployAppId: 'prod' } }
  const defaults = { appId: 'app', targets: [backend, cron] }
  assert.deepEqual(defaultDeployment([a, b]), defaults)
  assert.deepEqual(defaultDeployment([a, b, c]), { appId: '', targets: [] })
  assert.deepEqual(defaultDeployment([a, b, c], 'app'), defaults)
  assert.deepEqual(defaultDeployment([a, { ...a, id: 'other' }]).targets, [{ nodeId: '', serviceKey: 'api' }])
})

test('旧单服务记录仍可读，多服务记录复用时排除已屏蔽节点和仓库已变更的目标', () => {
  assert.deepEqual(deploymentPlan(autoDeploy), { appId: 'app', targets: [{ serviceKey: 'backend', nodeId: 'image' }] })
  const run = {
    ...lastRun, parametersJson: JSON.stringify({ autoDeploy: plan }),
    canvasJson: JSON.stringify({ nodes: [image, worker] }),
  }
  assert.deepEqual(previousParameters([image, worker], run).autoDeploy, plan)
  assert.deepEqual(buildParameters([image, worker], { autoDeploy: plan }).autoDeploy, plan)
  const remaining = { appId: 'app', targets: [backend, job] }
  assert.deepEqual(buildParameters([image], { autoDeploy: plan }).autoDeploy, remaining)
  assert.deepEqual(previousParameters([image, { ...worker, config: { ...worker.config, imageName: 'other' } }], run).autoDeploy, remaining)
  assert.equal(buildParameters([], { autoDeploy: plan }).autoDeploy, undefined)
})

test('自动部署仅保存本次的多行补充说明，调整目标服务时保留，复用历史参数时清空', () => {
  const note = '验证登录接口\n\n  观察错误率'
  const deployment = { ...plan, note: '  ' + note + '\n' }
  const partial = buildParameters([image], { autoDeploy: deployment })
  assert.deepEqual(partial.autoDeploy, { appId: plan.appId, targets: [backend, job], note })
  assert.deepEqual(deploymentPlan({ ...autoDeploy, note })?.note, note)
  const run = {
    ...lastRun, canvasJson: JSON.stringify({ nodes: [image, worker] }),
    parametersJson: JSON.stringify({ autoDeploy: deployment }),
  }
  assert.deepEqual(previousParameters([image, worker], run).autoDeploy, plan)
  assert.deepEqual(buildParameters([image, worker], { autoDeploy: { ...plan, note: ' \n' } }), { autoDeploy: plan })
  assert.deepEqual(buildParameters([], { autoDeploy: deployment }), {})
})

test('512 字符的发布补充说明完整发送，不附带客户端构造的提交内容', () => {
  const note = '发'.repeat(512)
  const deployment = { ...plan, note, commitMessages: [{ sha: 'test', message: '客户端说明' }] }
  assert.deepEqual(buildParameters([image, worker], { autoDeploy: deployment }), { autoDeploy: { ...plan, note } })
})

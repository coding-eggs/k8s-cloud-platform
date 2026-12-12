import test from 'node:test'
import assert from 'node:assert/strict'
import type { PipelineCanvasNode, PipelineRun } from '../../../types.ts'
import {
  buildParameters, deploymentActive, imageRepo, javaOptions, parameterError, previewPins, previousParameters, runSummary,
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

test('默认 Maven 命令支持 Profile 和测试选项，自定义脚本只开放显式引用的参数', () => {
  assert.deepEqual(javaOptions(java), { profile: true, profileRequired: false, tests: true, defaultSkip: true })
  const node = (command: string): PipelineCanvasNode => ({ ...java, config: { command } })
  const pinned = node('mvn -Pdev -DskipTests package')
  assert.deepEqual(buildParameters([pinned], { mavenProfiles: { java: 'prod' }, skipTests: { java: false } }), {})
  const expectProfile = node('mvn -P${MAVEN_PROFILE} -DskipTests package')
  assert.equal(javaOptions(expectProfile).tests, false)
  assert.equal(parameterError(expectProfile, {}), '请填写 Maven Profile')
  const expectSkip = javaOptions(node('mvn -Pdev -DskipTests=${SKIP_TESTS} package'))
  assert.equal(expectSkip.defaultSkip, false)
  assert.equal(expectSkip.profile, false)
  assert.equal(expectSkip.tests, true)
})

test('空分支表示仓库 HEAD，false 表示执行测试，留空和被屏蔽的节点不传参', () => {
  assert.deepEqual(buildParameters(nodes, { revisionOverrides: { git: 'main' }, imageTags: { image: ' ' } }), {})
  const params = buildParameters([git, java], {
    revisionOverrides: { git: '', masked: 'develop' }, skipTests: { java: false },
    imageTags: { image: 'unused' }, autoDeploy,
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
  assert.deepEqual(previous.autoDeploy, autoDeploy)
  assert.deepEqual(previous.draft, {
    revisionOverrides: { git: 'feature/login' }, mavenProfiles: { java: 'ci' }, skipTests: { java: false },
    imageTags: { image: 'v1' },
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
  assert.deepEqual(draft.imageTags, { image: 'stable' })
  assert.deepEqual(previousParameters(nodes, { ...lastRun, parametersJson: null }).draft.imageTags, {})
})

test('Profile 可用逗号分隔，不接受空值片段、命令或无效 Tag', () => {
  for (const profile of ['dev,prod', 'ci.test_1', 'one-two']) {
    assert.equal(parameterError(java, { mavenProfiles: { java: profile } }), '')
  }
  for (const profile of ['prod -DskipTests', 'a,,b', 'x'.repeat(129)]) {
    assert.ok(parameterError(java, { mavenProfiles: { java: profile } }))
  }
  for (const tag of ['.invalid', 'feature/login', 'a'.repeat(129)]) {
    assert.ok(parameterError(image, { imageTags: { image: tag } }))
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
  const { draft } = previousParameters(nodes, lastRun)
  assert.equal(runSummary(git, draft), 'feature/login · https://git.example.com/project')
  assert.equal(runSummary(java, draft), 'Profile ci · 执行测试')
  assert.equal(runSummary(image, draft), 'v1 · backend')
  assert.equal(runSummary(git), 'main · https://git.example.com/project')
  assert.equal(runSummary(java), '跳过测试')
  assert.equal(runSummary(image), 'Git 短 SHA · backend')
})

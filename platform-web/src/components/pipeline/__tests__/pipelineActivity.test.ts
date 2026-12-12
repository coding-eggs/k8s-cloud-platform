import test from 'node:test'
import assert from 'node:assert/strict'
import { activityByPipeline, lastBuildSummary } from '../pipelineActivity.ts'

test('上次构建分支保留锁定提交的引用，默认分支、标签及未运行可区分', () => {
  assert.equal(lastBuildSummary(), undefined)
  assert.equal(lastBuildSummary([]), undefined)
  assert.equal(lastBuildSummary([{ nodeId: 'git', revision: '', kind: 'pinned' }])?.first, '默认分支')
  assert.equal(lastBuildSummary([{ nodeId: 'git', revision: 'v1', kind: 'tag' }])?.first, '标签 v1')
  const summary = lastBuildSummary([
    { nodeId: 'api', revision: 'feature/login', kind: 'pinned' },
    { nodeId: 'web', revision: 'feature/login', kind: 'branch' },
    { nodeId: 'lib', revision: 'stable' },
  ])
  assert.equal(summary?.first, 'feature/login')
  assert.equal(summary?.more, 1)
  assert.equal(summary?.entries.length, 3)
})

test('空闲、已结束及旧版列表不显示运行标记', () => {
  const rows = [{ id: 'idle', runningCount: 0, waitingDeployCount: 0, deployingCount: 0 }, { id: 'old' }]
  assert.equal(activityByPipeline(rows).size, 0)
  assert.equal(activityByPipeline([{ id: 'job', runningCount: 1 }]).size, 1)
  assert.equal(activityByPipeline([]).has('job'), false)
})

test('同名流水线按 id 区分，单任务能从构建、等待和部署阶段直接进入运行详情', () => {
  const activity = activityByPipeline([
    { id: 'a', runningCount: 1, activeRunName: 'build-1' },
    { id: 'b', waitingDeployCount: 1, activeRunName: 'build-2' },
    { id: 'c', deployingCount: 1, activeRunName: 'build-3' },
  ])
  assert.deepEqual([...activity.values()].map(item => item.label), ['运行中', '待部署', '部署中'])
  assert.equal(activity.get('b')?.waiting, true)
  assert.deepEqual(activity.get('c')?.to, { path: '/pipelines/run', query: { id: 'c', name: 'build-3' } })
})

test('并发任务显示总数和各阶段数量，点击进入对应流水线历史', () => {
  const activity = activityByPipeline([
    { id: 'a', runningCount: 2 },
    { id: 'b', runningCount: 1, deployingCount: 2, waitingDeployCount: 1 },
    { id: 'c', runningCount: 1, activeRunName: null },
  ])
  assert.equal(activity.get('a')?.label, '运行中 × 2')
  assert.equal(activity.get('b')?.label, '执行中 × 4')
  assert.match(activity.get('b')!.hint, /1 个运行中、1 个待部署、2 个部署中/)
  for (const [id, value] of activity) {
    assert.deepEqual(value.to, { path: '/pipelines/runs', query: { id } })
  }
})

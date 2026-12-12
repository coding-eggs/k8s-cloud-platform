import type { PipelineActivity, PipelineBuildRef } from '@/types'

/** 只展示运行记录里的引用。多个 Git 节点同分支时合并显示，悬停仍能逐个核对。 */
export function lastBuildSummary(refs?: PipelineBuildRef[]) {
  if (!refs?.length) return
  const entries = refs.map(({ nodeId, revision, kind }) => {
    const ref = revision.trim()
    const label = !ref ? '默认分支' : kind === 'tag' ? '标签 ' + ref : ref
    return { nodeId, label }
  })
  const labels = [...new Set(entries.map(entry => entry.label))]
  return { first: labels[0], more: labels.length - 1, entries }
}

export interface ActivityBadge {
  label: string
  hint: string
  waiting: boolean
  to: { path: string; query: { id: string; name?: string } }
}

/** 后台只返回有任务的流水线，每次用完整的新索引替换旧索引，已结束的任务随即消失。 */
export function activityByPipeline(rows: Partial<PipelineActivity>[]) {
  const activity = new Map<string, ActivityBadge>()
  for (const row of rows) {
    const { id, runningCount = 0, waitingDeployCount = 0, deployingCount = 0, activeRunName } = row
    const total = runningCount + waitingDeployCount + deployingCount
    if (!id || !total) continue
    const stages = [
      { name: '运行中', count: runningCount },
      { name: '待部署', count: waitingDeployCount },
      { name: '部署中', count: deployingCount },
    ].filter(stage => stage.count > 0)
    const stage = stages.length === 1 ? stages[0]!.name : '执行中'
    const details = stages.map(s => s.count + ' 个' + s.name).join('、')
    const single = total === 1 && activeRunName
    activity.set(id, {
      label: total === 1 ? stage : stage + ' × ' + total,
      hint: single ? '查看运行详情 · ' + single : details + '，查看运行历史',
      waiting: waitingDeployCount === total,
      to: single
        ? { path: '/pipelines/run', query: { id, name: single } }
        : { path: '/pipelines/runs', query: { id } },
    })
  }
  return activity
}

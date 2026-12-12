import type {
  PipelineCanvas, PipelineCanvasNode, PipelineConnection, PipelineRun, PipelineRunParameters,
  PipelineSourceRef,
} from '@/types'

export function javaOptions(node: PipelineCanvasNode) {
  const command = node.config?.command?.trim()
  return {
    profile: !command || command.includes('${MAVEN_PROFILE}'),
    profileRequired: Boolean(command?.includes('${MAVEN_PROFILE}')),
    tests: !command || command.includes('${SKIP_TESTS}'),
    defaultSkip: node.config?.skipTests ? node.config.skipTests === 'true' : !command,
  }
}

export function imageRepo(node: PipelineCanvasNode, connections: PipelineConnection[]) {
  const connection = connections.find(c => c.id === node.config.registryConnectionId)
  const repo = node.config.imageName?.trim()
  if (!connection || !repo) return ''
  const host = connection.endpoint?.trim().replace(/^.*?:\/\//, '').split('/')[0]
  const project = connection.project?.trim()
  const prefix = project && repo !== project && !repo.startsWith(project + '/') ? project + '/' : ''
  return host ? host + '/' + prefix + repo : ''
}

export function imageTagHint(node: PipelineCanvasNode) {
  switch (node.config.tagSource) {
    case 'fixed': return node.config.fixedTag || 'latest'
    case 'time': return '时间戳'
    case 'run-id': return '本次运行序号'
    default: return 'Git 短 SHA'
  }
}

/** 在运行弹窗和运行快照里优先展示实际分支、参数和镜像版本，避免长仓库地址把它们挤出卡片。 */
export function runSummary(node: PipelineCanvasNode, params: PipelineRunParameters = {}) {
  const id = node.id
  const config = node.config ?? {}
  if (node.type === 'git') {
    const revision = params.revisionOverrides?.[id] ?? config.revision?.trim()
    return [revision || '仓库默认分支', config.repo].filter(Boolean).join(' · ')
  }
  if (node.type === 'image') {
    const tag = params.imageTags?.[id]?.trim() || imageTagHint(node)
    return [tag, config.imageName].filter(Boolean).join(' · ')
  }
  if (node.type === 'java') {
    const options = javaOptions(node)
    const profile = params.mavenProfiles?.[id]?.trim() || config.mavenProfile?.trim()
    const skip = params.skipTests?.[id] ?? options.defaultSkip
    const summary = []
    if (options.profile && profile) summary.push('Profile ' + profile)
    if (options.tests) summary.push(skip ? '跳过测试' : '执行测试')
    if (summary.length) return summary.join(' · ')
  }
}

export function parameterError(node: PipelineCanvasNode, draft: PipelineRunParameters) {
  if (node.type === 'java' && javaOptions(node).profile) {
    const profile = draft.mavenProfiles?.[node.id]?.trim() || node.config.mavenProfile?.trim()
    if (!profile && javaOptions(node).profileRequired) return '请填写 Maven Profile'
    if (profile && (profile.length > 128 || !/^[\w][\w.-]*(,[\w][\w.-]*)*$/.test(profile))) {
      return 'Profile 以字母、数字或下划线开头，可含点和短横线，多个用英文逗号分隔，最多 128 个字符'
    }
  }
  const tag = draft.imageTags?.[node.id]?.trim()
  if (node.type === 'image' && tag && !/^[\w][\w.-]{0,127}$/.test(tag)) {
    return 'Tag 以字母、数字或下划线开头，可含点和短横线，最多 128 个字符'
  }
  return ''
}

export function emptyParameters() {
  return {
    revisionOverrides: {} as Record<string, string>,
    mavenProfiles: {} as Record<string, string>,
    skipTests: {} as Record<string, boolean>,
    imageTags: {} as Record<string, string>,
  }
}

/** 只发送本次参与运行的节点，空白 Profile/Tag 恢复继承，false 和空分支都有独立语义。 */
export function buildParameters(nodes: PipelineCanvasNode[], draft: PipelineRunParameters): PipelineRunParameters {
  const params: PipelineRunParameters = {}
  for (const node of nodes) {
    const id = node.id
    const revision = draft.revisionOverrides?.[id]
    if (node.type === 'git' && revision != null && revision !== (node.config.revision?.trim() || '')) {
      (params.revisionOverrides ??= {})[id] = revision
    }
    if (node.type === 'java') {
      const options = javaOptions(node)
      const profile = draft.mavenProfiles?.[id]?.trim()
      const skip = draft.skipTests?.[id]
      if (options.profile && profile) (params.mavenProfiles ??= {})[id] = profile
      if (options.tests && skip != null) (params.skipTests ??= {})[id] = skip
    }
    if (node.type === 'image') {
      const tag = draft.imageTags?.[id]?.trim()
      if (tag) (params.imageTags ??= {})[id] = tag
      if (draft.autoDeploy?.nodeId === id) params.autoDeploy = draft.autoDeploy
    }
  }
  return params
}

export function savedParameters(run: PipelineRun): PipelineRunParameters {
  return JSON.parse(run.parametersJson || '{}') ?? {}
}

export const deployLabels = {
  WAITING: '等待部署', DEPLOYING: '部署中', SUCCEEDED: '部署成功', FAILED: '部署失败', SKIPPED: '已跳过部署',
}

export function deploymentActive(run?: PipelineRun | null) {
  return run?.deployStatus === 'WAITING' || run?.deployStatus === 'DEPLOYING'
}

/** 沿用同一仓库的上次参数。旧 SHA、命令、凭据等不进入本次请求。 */
export function previousParameters(nodes: PipelineCanvasNode[], run: PipelineRun) {
  const last = savedParameters(run)
  const canvas: PipelineCanvas = JSON.parse(run.canvasJson || '{"nodes":[]}')
  const masked = new Set<string>(JSON.parse(run.maskedNodesJson || '[]'))
  const draft = emptyParameters()
  let autoDeploy
  for (const node of nodes) {
    const id = node.id
    const old = canvas.nodes?.find(n => n.id === id && n.type === node.type)
    if (!old || masked.has(id)) continue
    if (node.type === 'git' && old.config?.repo && old.config.repo === node.config.repo) {
      draft.revisionOverrides[id] = last.revisionOverrides?.[id] ?? old.config.revision?.trim() ?? ''
    }
    if (node.type === 'java') {
      const options = javaOptions(node)
      const profile = last.mavenProfiles?.[id] || old.config?.mavenProfile
      if (options.profile && profile) draft.mavenProfiles[id] = profile
      if (options.tests && javaOptions(old).tests) {
        draft.skipTests[id] = last.skipTests?.[id] ?? javaOptions(old).defaultSkip
      }
    }
    if (node.type === 'image' && old.config?.imageName && old.config.imageName === node.config.imageName
        && old.config.registryConnectionId === node.config.registryConnectionId) {
      const tag = last.imageTags?.[id] || (old.config.tagSource === 'fixed' && (old.config.fixedTag || 'latest'))
      if (tag) draft.imageTags[id] = tag
      if (last.autoDeploy?.nodeId === id) autoDeploy = last.autoDeploy
    }
  }
  return { draft, autoDeploy }
}

export function previewPins(nodes: PipelineCanvasNode[], sources: PipelineSourceRef[], params: PipelineRunParameters) {
  const pins: Record<string, string> = {}
  for (const node of nodes) {
    if (node.type !== 'git') continue
    const revision = params.revisionOverrides?.[node.id] ?? node.config.revision?.trim() ?? ''
    const source = sources.find(s => s.nodeId === node.id)
    if (source?.sha && (source.revision?.trim() ?? '') === revision) pins[node.id] = source.sha
  }
  return pins
}

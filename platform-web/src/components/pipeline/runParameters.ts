import type {
  AppServiceRow, PipelineCanvas, PipelineCanvasNode, PipelineConnection, PipelineDeployTarget, PipelineRun, PipelineRunParameters,
  PipelineDynamicTagSource, PipelineSourceRef,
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

/** 仅检查本次运行选中的推送节点。失效的仓库仍可保留在草稿和已屏蔽的节点中。 */
export function imageRegistryIssue(active: PipelineCanvasNode[], connections: PipelineConnection[]): string {
  for (const node of active) {
    if (node.type !== 'image') continue
    const target = connections.find(c => c.id === node.config?.registryConnectionId?.trim())
    const name = node.name?.trim() || node.id
    if (!target) return '镜像节点「' + name + '」未选择可用的仓库连接，请检查配置和授权'
    if (target.componentIssue) return '镜像节点「' + name + '」的仓库「' + target.name + '」不可用，' + target.componentIssue
  }
  return ''
}

/** 同一仓库连接的多个推送节点只提醒一次，未选中的仓库不影响本次执行。 */
export function imageRegistryWarnings(active: PipelineCanvasNode[], connections: PipelineConnection[]): string[] {
  const selected = new Set(active.filter(node => node.type === 'image').map(node => node.config?.registryConnectionId?.trim()))
  return connections.filter(c => selected.has(c.id) && !c.componentIssue && c.componentWarning)
    .map(c => '仓库「' + c.name + '」' + c.componentWarning)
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

export type ImageTagMode = 'inherit' | PipelineDynamicTagSource | 'fixed'

export const imageTagLabels: Record<ImageTagMode, string> = {
  inherit: '沿用节点配置',
  time: '时间戳',
  'git-sha': 'Git 短 SHA',
  'run-id': '本次运行序号',
  fixed: '自定义固定值',
}

/** 节点配置与本次覆盖共用同一套展示规则。动态值在构建时确定。 */
export function imageTagPreview(node: PipelineCanvasNode, params?: PipelineRunParameters) {
  const id = node.id
  const tag = params?.imageTags?.[id]
  if (tag) return { fixed: true, label: tag }
  const source = params?.imageTagSources?.[id] ?? node.config?.tagSource
  if (source === 'fixed') return { fixed: true, label: node.config.fixedTag || 'latest' }
  return { fixed: false, label: imageTagLabels[source === 'time' || source === 'run-id' ? source : 'git-sha'] }
}

export function deploymentPlan(value: PipelineRunParameters['autoDeploy']): PipelineDeployTarget | undefined {
  if (!value?.appId) return
  const note = value.note?.trim()
  const app = { appId: value.appId, ...(note ? { note } : {}) }
  if ('targets' in value && Array.isArray(value.targets) && value.targets.length) {
    return { ...app, targets: value.targets }
  }
  if ('nodeId' in value && value.nodeId && value.serviceKey) {
    return { ...app, targets: [{ nodeId: value.nodeId, serviceKey: value.serviceKey }] }
  }
}

/** 默认配置分属多个应用时先让用户选应用。一个服务被多个节点指定时需手动确认来源。 */
export function defaultDeployment(images: PipelineCanvasNode[], appId?: string): PipelineDeployTarget {
  const configured = images.filter(n => n.config.deployAppId)
  const appIds = new Set(configured.map(n => n.config.deployAppId))
  const app = appId ?? (appIds.size === 1 ? configured[0]?.config.deployAppId : '') ?? ''
  const defaults = new Map<string, string>()
  for (const n of configured) {
    const key = n.config.deployServiceKey
    if (n.config.deployAppId === app && key) defaults.set(key, defaults.has(key) ? '' : n.id)
  }
  return { appId: app, targets: Array.from(defaults, ([serviceKey, nodeId]) => ({ serviceKey, nodeId })) }
}

/** 只取消被屏蔽服务的勾选。仍有镜像时，待选来源由服务列表按仓库匹配。 */
export function deploymentAfterMask(draft: PipelineDeployTarget, images: PipelineCanvasNode[]): PipelineDeployTarget {
  const ids = new Set(images.map(n => n.id))
  const targets = draft.targets.filter(t => ids.size > 0 && (!t.nodeId || ids.has(t.nodeId)))
  return targets.length === draft.targets.length ? draft : { ...draft, targets }
}

/** 只隐藏所有镜像来源都被屏蔽的服务。原本就没有匹配节点的服务保留不可选原因。 */
export function deploymentRows(
  services: AppServiceRow[], images: PipelineCanvasNode[], connections: PipelineConnection[],
  maskedNodes: PipelineCanvasNode[] = [],
) {
  const sources = new Map<string, PipelineCanvasNode[]>()
  for (const node of images) {
    const repo = imageRepo(node, connections)
    if (repo) sources.set(repo, [...(sources.get(repo) ?? []), node])
  }
  const hiddenRepos = new Set<string>()
  for (const node of maskedNodes) {
    if (node.type !== 'image' || !node.config) continue
    const repo = imageRepo(node, connections)
    if (repo && !sources.has(repo)) hiddenRepos.add(repo)
  }
  const visible = services.filter(service => !hiddenRepos.has(service.desired?.imageRepo || ''))
  return visible.map(service => {
    const repo = service.desired?.imageRepo || ''
    const candidates = sources.get(repo) ?? []
    let reason = ''
    if (service.pending === 'DELETED' || service.version === null) reason = '服务待删除'
    else if (service.pending === 'ADDED' || service.state === 'NOT_RELEASED') reason = '服务尚未上线'
    else if (service.pending) reason = '有待发布改动'
    else if (service.canary) reason = '正在灰度发布'
    else if (!repo) reason = '服务未配置镜像仓库'
    else if (!sources.size) reason = '请检查镜像仓库连接和镜像名'
    else if (!candidates.length) reason = '本次没有匹配该仓库的镜像节点'
    const singleSource = candidates.length === 1 ? candidates[0]!.id : ''
    return { serviceKey: service.key, repo, candidates, reason, singleSource }
  })
}

/** 全选时保留用户已选的镜像节点，同仓库多候选时不擅自指定。 */
export function selectAllServices(rows: ReturnType<typeof deploymentRows>, selected: Map<string, string>) {
  return rows.filter(row => !row.reason).map(row => {
    const source = selected.get(row.serviceKey)
    const nodeId = source && row.candidates.some(n => n.id === source) ? source : row.singleSource
    return { serviceKey: row.serviceKey, nodeId }
  })
}

function activeDeployment(value: PipelineRunParameters['autoDeploy'], imageIds: Set<string>) {
  const plan = deploymentPlan(value)
  if (!plan) return
  const targets = plan.targets.filter(t => imageIds.has(t.nodeId))
  if (targets.length) return { ...plan, targets }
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
    const tag = imageTagPreview(node, params).label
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

/** 运行弹窗只有一个镜像 Tag。提交时再按实际参与构建的节点展开。 */
type RunDraft = Omit<PipelineRunParameters, 'imageTags' | 'imageTagSources'> & {
  imageTagMode?: ImageTagMode
  imageTag?: string
}

export function profileError(node: PipelineCanvasNode, draft: RunDraft) {
  if (node.type === 'java' && javaOptions(node).profile) {
    const profile = draft.mavenProfiles?.[node.id]?.trim() || node.config.mavenProfile?.trim()
    if (!profile && javaOptions(node).profileRequired) return '请填写 Maven Profile'
    if (profile && (profile.length > 128 || !/^[\w][\w.-]*(,[\w][\w.-]*)*$/.test(profile))) {
      return 'Profile 以字母、数字或下划线开头，可含点和短横线，多个用英文逗号分隔，最多 128 个字符'
    }
  }
  return ''
}

export function imageTagError(value: string) {
  const tag = value.trim()
  if (!tag) return '请填写固定 Tag，或选择其他生成方式'
  if (!/^[\w][\w.-]{0,127}$/.test(tag)) {
    return 'Tag 以字母、数字或下划线开头，可含点和短横线，最多 128 个字符'
  }
  return ''
}

export function emptyParameters() {
  return {
    revisionOverrides: {} as Record<string, string>,
    mavenProfiles: {} as Record<string, string>,
    skipTests: {} as Record<string, boolean>,
    imageTagMode: 'inherit' as ImageTagMode,
    imageTag: '',
  }
}

/** 只发送本次参与运行的节点。切换到动态来源或沿用配置时不提交之前手填的值。 */
export function buildParameters(nodes: PipelineCanvasNode[], draft: RunDraft): PipelineRunParameters {
  const params: PipelineRunParameters = {}
  const mode = draft.imageTagMode ?? 'inherit'
  const tag = draft.imageTag?.trim()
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
    if (node.type === 'image' && mode !== 'inherit') {
      if (mode === 'fixed') {
        if (tag) (params.imageTags ??= {})[id] = tag
      } else {
        (params.imageTagSources ??= {})[id] = mode
      }
    }
  }
  const deploy = activeDeployment(draft.autoDeploy, new Set(nodes.filter(n => n.type === 'image').map(n => n.id)))
  if (deploy) params.autoDeploy = deploy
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
  const imageIds = new Set<string>()
  const tags = new Set<string>()
  const modes = new Set<ImageTagMode>()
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
      const source = last.imageTagSources?.[id]
      // 有参数快照时，未覆盖就表示沿用各节点配置。只有缺少快照的历史运行才从画布恢复固定值。
      const legacyFixed = !run.parametersJson && old.config.tagSource === 'fixed'
      const tag = last.imageTags?.[id]?.trim() || (legacyFixed ? old.config.fixedTag || 'latest' : '')
      modes.add(source ?? (tag ? 'fixed' : 'inherit'))
      if (!source && tag) tags.add(tag)
      imageIds.add(id)
    }
  }
  // 旧运行可逐个指定 Tag。仅在所有当前镜像均匹配且取值一致时复用，避免覆盖新仓库的配置。
  const [mode = 'inherit'] = modes
  const tagNotRestored = modes.size > 1 || tags.size > 1 ||
    (mode !== 'inherit' && imageIds.size !== nodes.filter(n => n.type === 'image').length)
  if (!tagNotRestored) {
    draft.imageTagMode = mode
    draft.imageTag = [...tags][0] ?? ''
  }
  // 历史补充说明属于当次发布，复用时仅恢复应用与目标服务。
  const previous = activeDeployment(last.autoDeploy, imageIds)
  const autoDeploy = previous && { appId: previous.appId, targets: previous.targets }
  return { draft, autoDeploy, tagNotRestored }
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

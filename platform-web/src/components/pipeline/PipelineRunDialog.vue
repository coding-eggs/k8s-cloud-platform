<script setup lang="ts">
/**
 * 触发运行前的节点屏蔽：**在画布上图选**，不是列表。
 *
 * <p>点一个节点 = 屏蔽它和它的全部下游；再点一次 = 恢复它和它的上游。
 * 规则与后端 `PipelineCanvasMask.maskedClosure` 同一条 —— 这里只做交互便利，
 * 服务端会自己再展开一次，不信任提交的集合。
 *
 * <p>沿用编辑器的画布和节点卡片，预览时收紧行距，不改保存的坐标。
 */
import { computed, nextTick, ref, watch } from 'vue'
import { MarkerType, VueFlow, useVueFlow } from '@vue-flow/core'
import type { Edge, Node } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import '@vue-flow/controls/dist/style.css'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import { ElMessage } from 'element-plus'
import { CaretRight, Coffee, Connection, Notebook, Position, PriceTag, RefreshLeft } from '@element-plus/icons-vue'
import { pipelineApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type {
  PipelineCanvasEdge, PipelineCanvasNode, PipelineConnection, PipelineDeployTarget as DeployTarget,
  PipelineSourceRef,
} from '@/types'
import { usePipelineNodeTypes } from '@/composables/usePipelineNodeTypes'
import { usePipelineCapability } from '@/composables/usePipelineCapability'
import PipelineNodeVue from './PipelineNodeVue.vue'
import PipelineDeployTarget from './PipelineDeployTarget.vue'
import PipelineRevisionSelect from './PipelineRevisionSelect.vue'
import PipelineSourceFiles from './PipelineSourceFiles.vue'
import { baseText, refText, repoShort } from './sourceRefText'
import {
  buildParameters, defaultDeployment, deploymentAfterMask, emptyParameters, imageTagError, imageTagLabels, imageTagPreview,
  imageRegistryIssue, imageRegistryWarnings, javaOptions, previousParameters, profileError, runSummary,
} from './runParameters'
import { useRunPreview } from './useRunPreview'

const props = defineProps<{
  modelValue: boolean
  pipelineId: string
  clusterId?: string
  namespace?: string
  tenantId?: string
  nodes: PipelineCanvasNode[]
  edges: PipelineCanvasEdge[]
  pipelineName?: string
}>()
const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
  (e: 'started'): void
}>()
const perm = usePermission()
const gate = usePipelineCapability(computed(() => props.clusterId), undefined, computed(() => props.tenantId))
const canDeploy = computed(() => perm.has(apiCodes.applicationWrite))
const draft = ref(emptyParameters())

function setTestPolicy(id: string, value: string | number | boolean) {
  if (typeof value === 'boolean') draft.value.skipTests[id] = value
  else delete draft.value.skipTests[id]
}

const deployDraft = ref<DeployTarget>()
// 独立于目标选择器，切换服务、勾选节点或复用历史参数时保留用户刚输入的内容。
const deployNote = ref('')
const connections = ref<PipelineConnection[]>([])
const validTarget = ref(false)
const reusing = ref(false)
const submitting = ref(false)

/** 节点清单（图标 / 类型名 / 配色）—— 图上的卡片与编辑器里是同一套 */
const { types: nodeTypes, load: loadNodeTypes, labelOf } = usePipelineNodeTypes()
/**
 * 一个弹窗一个 flow 实例。
 * ⚠️ id 不能省：编辑器页面上已经有一个 `<VueFlow>`，不显式给 id 时
 * `useVueFlow()` 会注入**外面那个** store —— 两张图会共用节点，`fitView` 也会去 fit 外面的画布。
 */
const flowId = `pipeline-mask-${Math.random().toString(36).slice(2, 9)}`
const { fitView, viewportHelper, dimensions } = useVueFlow(flowId)
const fitOptions = { padding: { x: '18px', top: '14px', bottom: '46px' }, maxZoom: 1.16 } as const

// 等视口和卡片都量好再缩放。切换节点、填写 Tag 不重置用户的缩放。
function fitGraph() {
  if (viewportHelper.value.viewportInitialized && props.nodes.length) void fitView(fitOptions)
}
watch([() => dimensions.value.width, () => dimensions.value.height], fitGraph, { flush: 'post' })

/** 选中的 = 本次要跑的；没选中的 = 被屏蔽 */
const selected = ref<Set<string>>(new Set())

const parentsOf = computed(() => {
  const m = new Map<string, string[]>()
  for (const e of props.edges ?? []) {
    const list = m.get(e.to)
    if (list) list.push(e.from)
    else m.set(e.to, [e.from])
  }
  return m
})
const childrenOf = computed(() => {
  const m = new Map<string, string[]>()
  for (const e of props.edges ?? []) {
    const list = m.get(e.from)
    if (list) list.push(e.to)
    else m.set(e.from, [e.to])
  }
  return m
})

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    // 每次打开都回到「全部运行」—— 上一次的屏蔽不该悄悄带进这一次
    selected.value = new Set((props.nodes ?? []).map((n) => n.id))
    // 编辑器里通常已经拉过了（同一份缓存）—— 有就别再发一次请求
    if (!nodeTypes.value.length) void loadNodeTypes()
  },
  { immediate: true },
)

/** 上游被屏蔽了 → 自己也必须被屏蔽（图上的卡片会说一句「上游已屏蔽」） */
function blockedByUpstream(id: string): boolean {
  return (parentsOf.value.get(id) ?? []).some((p) => !selected.value.has(p))
}

function uncheckWithDescendants(id: string) {
  const next = new Set(selected.value)
  const stack = [id]
  while (stack.length) {
    const cur = stack.pop()!
    next.delete(cur)
    stack.push(...(childrenOf.value.get(cur) ?? []))
  }
  selected.value = next
}

function toggle(node: PipelineCanvasNode, on: boolean) {
  if (on) {
    const next = new Set(selected.value)
    // 重新恢复时必须把上游也恢复（否则依赖不成立）
    const stack = [node.id]
    while (stack.length) {
      const cur = stack.pop()!
      next.add(cur)
      stack.push(...(parentsOf.value.get(cur) ?? []))
    }
    selected.value = next
  } else {
    uncheckWithDescendants(node.id)
  }
}

function onNodeClick(e: { node: { id: string } }) {
  const n = (props.nodes ?? []).find((x) => x.id === e.node.id)
  if (n) toggle(n, !selected.value.has(n.id))
}

function resetAll() {
  selected.value = new Set((props.nodes ?? []).map((n) => n.id))
}

function nodeCaption(node: PipelineCanvasNode) {
  if (!selected.value.has(node.id)) return labelOf(node.type)
  if (node.type === 'git') {
    const branch = draft.value.revisionOverrides[node.id] ?? node.config?.revision
    const sha = pinnedShas.value[node.id]?.slice(0, 7)
    return [branch || '默认分支', sha].filter(Boolean).join(' · ')
  }
  if (node.type === 'image') return '构建并推送 · ' + (sharedTag.value ?? imageTagPreview(node)).label
  return labelOf(node.type)
}

// 预览卡片高 60px。仅压缩大于 76px 的行距，保持相对顺序和同行节点的对齐。
const runLayout = computed(() => {
  const points = props.nodes.map((node, i) => node.position ?? { x: (i % 3) * 288, y: Math.floor(i / 3) * 76 })
  const rows = [...new Set(points.map(p => p.y))].sort((a, b) => a - b)
  const offsets = new Map<number, number>()
  let height = 0
  rows.forEach((y, i) => {
    if (i) height += Math.min(76, y - rows[i - 1]!)
    offsets.set(y, height)
  })
  return { positions: points.map(({ x, y }) => ({ x, y: offsets.get(y)! })), height: height + 140 }
})

const flowNodes = computed<Node[]>(() =>
  (props.nodes ?? []).map((n, i) => ({
    id: n.id,
    type: 'pipeline',
    position: runLayout.value.positions[i]!,
    data: {
      nodeType: n.type,
      name: n.name ?? '',
      config: n.config,
      runSummary: runSummary(n, parameters.value),
      runCaption: nodeCaption(n),
      finallyTask: n.finallyTask === true,
      // MASKED 是运行详情里也用的那个语义（虚线 + 灰）—— 这里借它表示「这次不跑」
      status: selected.value.has(n.id) ? undefined : 'MASKED',
      retryHint: blockedByUpstream(n.id) ? '上游已屏蔽' : undefined,
    },
  })),
)

/** 连线：一端被屏蔽就画成虚线 —— 切口在哪一眼看得见 */
const flowEdges = computed<Edge[]>(() =>
  (props.edges ?? []).map((e) => {
    const cut = !selected.value.has(e.from) || !selected.value.has(e.to)
    return {
      id: `e-${e.from}-${e.to}`,
      source: e.from,
      target: e.to,
      type: 'smoothstep',
      markerEnd: { type: MarkerType.Arrow, color: cut ? 'var(--text-3)' : 'var(--info)' },
      style: {
        stroke: cut ? 'var(--text-3)' : 'var(--info)',
        strokeWidth: 1.5,
        strokeDasharray: cut ? '4 4' : undefined,
      },
    }
  }),
)

const runnableCount = computed(
  () => (props.nodes ?? []).filter((n) => selected.value.has(n.id) && n.finallyTask !== true).length,
)
const masked = computed(() => (props.nodes ?? []).filter((n) => !selected.value.has(n.id)))

const active = computed<PipelineCanvasNode[]>(() => (props.nodes ?? []).filter(n => selected.value.has(n.id))
  .map(n => n.config ? n : { ...n, config: {} }))
const images = computed(() => active.value.filter(n => n.type === 'image'))
const hasImageNodes = computed(() => props.nodes.some(n => n.type === 'image'))
const customTag = computed(() => draft.value.imageTagMode === 'fixed')
const tagError = computed(() => images.value.length && customTag.value ? imageTagError(draft.value.imageTag) : '')
// 屏蔽全部镜像只暂停本次部署，保留弹窗内的开关和目标应用。
const deploy = computed(() => images.value.length ? deployDraft.value : undefined)
const javaExpanded = ref(false)
const builds = computed(() => active.value
  .filter(node => node.type === 'java')
  .map(node => ({
    node,
    java: javaOptions(node),
    error: profileError(node, draft.value),
  }))
  .filter(({ java }) => java.profile || java.tests))
const javaError = computed(() => builds.value.some(row => row.error))
watch(javaError, error => { if (error) javaExpanded.value = true }, { immediate: true })
const parameters = computed(() => buildParameters(active.value, {
  ...draft.value,
  autoDeploy: deploy.value ? { ...deploy.value, note: deployNote.value } : undefined,
}))
const {
  gitNodes, sources, pinnedShas, previewLoading, diffLoading, previewError, loadPreview, patchLoader,
} = useRunPreview(props, active, masked, parameters)
const sharedTag = computed(() => {
  const image = images.value[0]
  if (!image || draft.value.imageTagMode === 'inherit') return
  if (tagError.value) return { fixed: false, label: '待填写有效 Tag' }
  return imageTagPreview(image, parameters.value)
})
const tagHint = computed(() => {
  const count = images.value.length
  if (!count) return '所有镜像节点已屏蔽，恢复后可设置'
  switch (draft.value.imageTagMode) {
    case 'time': return `${count} 个镜像共用本次运行的时间戳（yyyyMMddHHmmss）`
    case 'run-id': return `${count} 个镜像共用本次 PipelineRun 的名称`
    case 'git-sha':
      if (!gitNodes.value.length) return '未选择 Git 节点，无法读取提交时使用 manual'
      if (gitNodes.value.length > 1) return '多个仓库共用工作区，使用构建时工作区记录的短 SHA'
      return `${count} 个镜像共用本次 Git 提交的短 SHA`
    case 'fixed': return ''
    default: {
      const labels = new Set(images.value.map(node => imageTagPreview(node).label))
      return labels.size === 1 ? `本次 ${count} 个镜像使用 ${[...labels][0]}` : `本次 ${count} 个镜像分别沿用各自的配置`
    }
  }
})
const sourceRows = computed(() => gitNodes.value.map(node => ({
  node,
  source: sources.value.find(s => s.nodeId === node.id),
})))

function canDiff(s: PipelineSourceRef): boolean {
  return Boolean(s.sha && s.baseSha && s.sha !== s.baseSha)
}

function enableDeploy(on: boolean) {
  validTarget.value = false
  deployDraft.value = on ? defaultDeployment(images.value) : undefined
}

watch(images, nodes => {
  if (!deployDraft.value) return
  if (!nodes.length) validTarget.value = false
  const next = deploymentAfterMask(deployDraft.value, nodes)
  if (next !== deployDraft.value) {
    deployDraft.value = next
    if (nodes.length) ElMessage.info('已移除被屏蔽镜像节点对应的部署服务')
  }
})

const fetchingConnections = ref(false)
const connectionError = ref('')
const registryIssue = computed(() => {
  if (!images.value.length) return ''
  if (fetchingConnections.value) return '正在检查镜像仓库连接…'
  return connectionError.value || imageRegistryIssue(images.value, connections.value)
})
const registryWarnings = computed(() => imageRegistryWarnings(images.value, connections.value))
let connectionRequest = 0
async function loadConnections() {
  const current = ++connectionRequest
  connections.value = []
  connectionError.value = ''
  fetchingConnections.value = props.modelValue && images.value.length > 0
  if (!fetchingConnections.value) return
  try {
    const next = await pipelineApi.registryConnections()
    if (current === connectionRequest) connections.value = next ?? []
  } catch {
    if (current === connectionRequest) connectionError.value = '无法读取镜像仓库连接，请重新探测'
  } finally {
    if (current === connectionRequest) fetchingConnections.value = false
  }
}
watch([() => props.modelValue && !!images.value.length, () => props.tenantId], loadConnections, { immediate: true })

async function reuseLast() {
  reusing.value = true
  try {
    const last = (await pipelineApi.runs(props.pipelineId, 1, 1)).items[0]
    if (!last) return ElMessage.info('这条流水线还没有运行记录')
    const run = await pipelineApi.runGet(last.runName)
    if (!props.modelValue) return
    const previous = previousParameters(active.value, run)
    draft.value = previous.draft
    if (builds.value.length) javaExpanded.value = true
    if (images.value.length) deployDraft.value = canDeploy.value ? previous.autoDeploy : undefined
    // 即使两次参数完全相同，也要获取新提交。引用变化时由 useRunPreview 自动刷新。
    if (gitNodes.value.length) {
      await nextTick()
      if (!previewLoading.value) void loadPreview()
    }
    if (previous.tagNotRestored) ElMessage.warning('上次的镜像或 Tag 不一致，已复用其他参数。请核对共用镜像 Tag。')
    else ElMessage.success('已加载 ' + run.runName + ' 的参数，请核对后运行')
  } catch (e) {
    if (e instanceof SyntaxError) ElMessage.warning('该次运行的参数无法读取')
  } finally {
    reusing.value = false
  }
}

const blocked = computed(() => {
  if (gate.available.value !== true) return gate.reason.value || '无法确认流水线运行条件'
  if (!props.pipelineId || !runnableCount.value) return '请选择要运行的节点'
  if (registryIssue.value) return registryIssue.value
  if (tagError.value) return '请检查共用镜像 Tag'
  if (javaError.value) return '请检查 Java 构建参数'
  if (deploy.value && (!canDeploy.value || !validTarget.value || !parameters.value.autoDeploy)) return '请选择应用、服务和对应的镜像节点'
  if (previewLoading.value || diffLoading.value) return '正在解析提交'
  const overridden = Object.keys(parameters.value.revisionOverrides ?? {})
  if (overridden.some(id => !pinnedShas.value[id])) return '所选分支或标签未解析成功，请刷新或恢复节点配置'
  if (deploy.value && gitNodes.value.some(node => !pinnedShas.value[node.id])) return '自动部署前请先确认源码提交'
  return ''
})

async function confirm() {
  if (blocked.value || submitting.value || reusing.value) return
  submitting.value = true
  try {
    const pins = Object.keys(pinnedShas.value).length ? pinnedShas.value : undefined
    const runName = await pipelineApi.run(props.pipelineId, props.tenantId, masked.value.map(n => n.id), pins, parameters.value)
    ElMessage.success('已触发 ' + runName)
    emit('update:modelValue', false)
    emit('started')
  } catch {
    // 拦截器已提示，保留本次填写的参数。
    void gate.load()
    void loadConnections()
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    class="pipeline-run-dialog"
    :title="pipelineName ? '触发运行 · ' + pipelineName : '触发运行'"
    width="min(1240px, 94vw)" top="2.5vh"
    @opened="fitGraph"
    :close-on-click-modal="false" :close-on-press-escape="!submitting" :show-close="!submitting"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <template #header>
      <div class="run-header">
        <h2>触发运行</h2>
        <span v-if="pipelineName" class="pipeline-name truncate" :title="pipelineName">{{ pipelineName }}</span>
        <el-button v-if="gitNodes.length || builds.length || images.length" link type="primary" :icon="RefreshLeft"
                   :loading="reusing" :disabled="submitting" title="按当前选中的节点加载上次参数，并重新解析提交"
                   @click="reuseLast">
          使用上次运行参数
        </el-button>
      </div>
    </template>
    <div class="dialog-body" v-loading="submitting || reusing">
      <el-alert v-if="gate.warning.value" type="warning" :closable="false" show-icon :title="gate.warning.value" />
      <el-alert v-for="message in registryWarnings" :key="message" type="warning" :closable="false" show-icon :title="message" />
      <section v-if="gitNodes.length || hasImageNodes || builds.length" class="run-panel settings" aria-label="源码与构建参数">
        <div v-if="gitNodes.length || hasImageNodes" class="source-grid"
             :class="{ 'has-tag': hasImageNodes, 'tag-only': !gitNodes.length }">
          <template v-for="{ node, source } in sourceRows" :key="node.id">
            <div class="repo-field">
              <h3>源码仓库</h3>
              <div class="repo-name">
                <el-icon><Notebook /></el-icon>
                <span class="truncate" :title="node.config.repo">{{ repoShort(node.config.repo || '') || '未配置仓库' }}</span>
              </div>
              <div class="truncate" :title="node.name || node.id">{{ node.name || node.id }}</div>
            </div>
            <div class="revision-field">
              <h3>分支或标签</h3>
              <PipelineRevisionSelect v-model="draft.revisionOverrides[node.id]" :node="node"
                                      :pipeline-id="pipelineId" :tenant-id="tenantId" @refresh="loadPreview()" />
              <div v-if="previewLoading">正在解析仓库…</div>
              <div v-else-if="!previewError && source?.sha" class="src-row">
                <code :title="refText(source) + ' · ' + source.sha">{{ source.shortSha || source.sha.slice(0, 7) }}</code>
                <span>{{ baseText(source) }}</span>
                <el-button v-if="canDiff(source) && !source.files?.length" link type="primary"
                           :loading="diffLoading" @click="loadPreview(true)">查看变更</el-button>
              </div>
              <div v-else-if="!previewError" class="src-bad">{{ source?.error || '未解析出提交' }}</div>
            </div>
            <div v-if="source && (source.subject || source.files?.length || source.warning)" class="src-details">
              <div v-if="source.subject" class="truncate" :title="source.subject">{{ source.subject }}</div>
              <PipelineSourceFiles v-if="source.files?.length" :source="source" :max-height="220" :patch-loader="patchLoader" />
              <div v-if="source.warning" class="src-warn">{{ source.warning }}</div>
            </div>
          </template>
          <div v-if="hasImageNodes" class="tag-field" :class="{ 'has-error': tagError }">
            <span class="field-title">共用镜像 Tag</span>
            <el-select v-model="draft.imageTagMode" :disabled="!images.length" aria-label="共用镜像 Tag">
              <template #prefix><el-icon><PriceTag /></el-icon></template>
              <el-option v-for="(label, mode) in imageTagLabels" :key="mode" :value="mode" :label="label" />
            </el-select>
            <el-input v-if="customTag && images.length" v-model="draft.imageTag" clearable maxlength="128"
                      aria-label="固定镜像 Tag" :aria-invalid="!!tagError" :aria-describedby="tagError ? flowId + '-tag' : undefined"
                      :placeholder="'为 ' + images.length + ' 个镜像填写 Tag，如 v1.8.2'" />
            <span v-if="tagError" :id="flowId + '-tag'" role="alert" class="src-bad">{{ tagError }}</span>
            <span v-else-if="tagHint">{{ tagHint }}</span>
          </div>
          <div v-if="previewError" class="src-details src-bad">源码预览不可用，{{ previewError }}</div>
        </div>

        <div v-if="builds.length" class="java-options">
          <el-button link :aria-expanded="javaExpanded" @click="javaExpanded = !javaExpanded">
            <el-icon><Coffee /></el-icon> Java 构建参数
            <el-icon class="expand" :class="{ expanded: javaExpanded }"><CaretRight /></el-icon>
          </el-button>
          <span v-if="javaError" class="src-bad">请检查构建参数</span>
          <div v-show="javaExpanded" class="java-fields">
            <div v-for="{ node: n, java, error } in builds" :key="n.id" class="build-row"
                 :class="{ 'has-error': error }" role="group" :aria-label="n.name || n.id">
              <div class="build-node">
                <el-icon aria-hidden="true"><Coffee /></el-icon>
                <span>{{ n.name || n.id }}</span>
              </div>
              <label v-if="java.profile" class="build-field">
                <span>Maven Profile<span v-if="java.profileRequired && !n.config.mavenProfile"
                                         class="src-bad" aria-hidden="true"> *</span></span>
                <el-input v-model="draft.mavenProfiles[n.id]" maxlength="128" clearable
                          :aria-invalid="!!error" :aria-describedby="error ? flowId + n.id : undefined"
                          :placeholder="n.config.mavenProfile || (java.profileRequired ? '必填，多个用逗号分隔' : '沿用节点配置')" />
              </label>
              <div v-if="java.tests" class="build-field test-policy">
                <span>测试策略</span>
                <el-segmented block aria-label="测试策略" :model-value="draft.skipTests[n.id] ?? 'inherit'"
                              :options="[
                                { label: java.defaultSkip ? '默认（跳过）' : '默认（执行）', value: 'inherit' },
                                { label: '执行测试', value: false },
                                { label: '跳过测试', value: true },
                              ]"
                              @change="setTestPolicy(n.id, $event)" />
              </div>
              <div v-if="error" :id="flowId + n.id" role="alert" class="src-bad build-error">{{ error }}</div>
            </div>
          </div>
        </div>
      </section>

      <section class="run-panel pipeline-graph" aria-label="流水线节点">
        <div class="panel-heading">
          <h3><el-icon><Connection /></el-icon>流水线节点</h3>
          <span class="hint">点击节点可屏蔽它和下游节点，再次点击可恢复它和上游节点。</span>
          <div class="node-count">
            <b>{{ active.length }} / {{ nodes.length }}</b> 个节点参与运行
            <el-button link type="primary" :icon="RefreshLeft" :disabled="!masked.length" @click="resetAll">全部恢复</el-button>
          </div>
        </div>
        <div class="graph" :style="{ height: runLayout.height + 'px' }">
          <VueFlow
            :id="flowId"
            :nodes="flowNodes"
            :edges="flowEdges"
            :nodes-draggable="false"
            :nodes-connectable="false"
            :edges-updatable="false"
            :zoom-on-scroll="false"
            :prevent-scrolling="false"
            :zoom-on-double-click="false"
            :min-zoom="0.2"
            :max-zoom="1.6"
            @nodes-initialized="fitGraph"
            @node-click="onNodeClick"
          >
            <template #node-pipeline="nodeProps">
              <PipelineNodeVue :id="nodeProps.id" :data="nodeProps.data" />
            </template>
            <Background :gap="15" :size="1" pattern-color="var(--border-strong)" />
            <Controls position="bottom-left" :show-interactive="false" :fit-view-params="fitOptions" />
          </VueFlow>
          <div v-if="!(nodes ?? []).length" class="empty">这条流水线还没有节点</div>
        </div>
      </section>

      <section v-if="hasImageNodes && canDeploy" class="run-panel deployment" aria-label="自动部署">
        <div class="panel-heading">
          <h3><el-icon><Position /></el-icon>自动部署</h3>
          <el-switch :model-value="Boolean(deploy)" aria-label="自动部署"
                     :disabled="!images.length || submitting || reusing" @update:model-value="enableDeploy(Boolean($event))" />
          <span class="hint">{{ images.length ? '构建成功后，自动部署下方选中的服务。' : '请恢复镜像节点后再部署。' }}</span>
        </div>
        <template v-if="deploy">
          <PipelineDeployTarget :model-value="deploy" @update:model-value="deployDraft = $event"
                                :nodes="images" :masked-nodes="masked" :connections="connections"
                                :shared-tag="sharedTag" :tenant-id="tenantId" :cluster-id="clusterId"
                                :namespace="namespace" @valid="validTarget = $event" />
          <label class="deployment-note">
            <span title="发布记录会自动包含本次可核实的 Git 提交说明">发布说明</span>
            <el-input v-model="deployNote" type="textarea" :autosize="{ minRows: 1, maxRows: 5 }"
                      maxlength="512" show-word-limit placeholder="选填，可补充发布原因、影响范围或验证事项" />
          </label>
        </template>
      </section>
    </div>
    <template #footer>
      <div class="run-footer">
        <div class="run-status" aria-live="polite">
          <span v-if="blocked">{{ blocked }}</span>
          <template v-else>
            <span>运行 <b>{{ active.length }}</b> 个节点</span>
            <span v-if="images.length">构建 <b>{{ images.length }}</b> 个镜像</span>
            <span v-if="deploy">部署 <b>{{ deploy.targets.length }}</b> 个服务</span>
          </template>
        </div>
        <div class="run-actions">
          <el-button v-if="gate.available.value !== true" :loading="gate.loading.value" @click="gate.load()">重新探测</el-button>
          <el-button v-else-if="registryIssue" :loading="fetchingConnections" @click="loadConnections">重新探测仓库</el-button>
          <el-button :disabled="submitting" @click="emit('update:modelValue', false)">取消</el-button>
          <el-button type="primary" :icon="CaretRight" :disabled="Boolean(blocked) || reusing" :loading="submitting" @click="confirm">
            {{ deploy ? '运行并自动部署' : '触发运行' }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.pipeline-run-dialog.el-dialog) {
  --el-dialog-padding-primary: clamp(12px, 2vw, 24px);
  --el-component-size: 38px;
  --el-text-color-placeholder: var(--muted);
  display: flex;
  flex-direction: column;
  max-height: 95vh;
  margin-bottom: 2.5vh;
  padding-block: 0;
  overflow: hidden;
  border: 1px solid var(--panel-line);
  border-radius: var(--dialog-radius);
  background: var(--panel);
}
:global(.pipeline-run-dialog > .el-dialog__body) { min-height: 0; overflow-y: auto; }
:global(.pipeline-run-dialog > .el-dialog__header) { position: relative; padding: 0 42px 0 0; }
:global(.pipeline-run-dialog > .el-dialog__header .el-dialog__headerbtn) {
  top: 50%;
  right: -8px;
  transform: translateY(-50%);
}
:global(.pipeline-run-dialog > .el-dialog__footer) {
  margin-inline: calc(-1 * var(--el-dialog-padding-primary));
  padding: 18px var(--el-dialog-padding-primary);
  border-top: 1px solid var(--panel-line);
}
.run-header, .run-footer, .panel-heading, .node-count, .run-status, h3, .repo-name, .src-row {
  display: flex;
  align-items: center;
  gap: 12px;
}
.run-header { min-height: 74px; gap: 16px; }
.run-header h2 { flex: none; font-size: 21px; color: var(--text-1); font-weight: 600; }
.pipeline-name { padding-left: 15px; border-left: 1px solid var(--border-strong); font-size: 16px; color: var(--text-2); }
.truncate { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; min-width: 0; }
.run-header .el-button { flex: none; margin-left: auto; }
.el-button.is-link { font-size: 13px; color: var(--info); }
.el-button.is-link:disabled { color: var(--text-3); }
.dialog-body { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; padding-bottom: 20px; }
.run-panel {
  --el-fill-color-blank: var(--field-bg);
  --el-text-color-regular: var(--text-1);
  padding: 18px clamp(12px, 1.75vw, 22px);
  background: var(--panel-raised);
  border: 1px solid var(--panel-line);
  border-radius: var(--panel-radius);
  color: var(--muted);
  font-size: 13px;
  line-height: 20px;
  overflow-wrap: anywhere;
}
.source-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 14px 28px;
  align-items: start;
}
.source-grid.has-tag { grid-template-columns: minmax(0, 1.13fr) minmax(0, 1.05fr) minmax(0, 1fr); }
.source-grid.tag-only { grid-template-columns: minmax(0, 1fr); }
.repo-field, .revision-field, .tag-field { display: grid; grid-template-columns: minmax(0, 1fr); gap: 9px; }
.repo-field { grid-column: 1; }
.tag-field { grid-column: -2; grid-row: 1; }
.tag-field .el-input { --el-component-size: 32px; }
.source-grid h3, .field-title { color: var(--text-1); font-size: 14px; font-weight: 600; }
.source-grid :deep(.el-select__wrapper), .deployment :deep(.app-picker .el-select__wrapper) { min-height: var(--el-component-size); }
.repo-name { height: 38px; font-size: 16px; font-weight: 600; color: var(--text-1); gap: 10px; }
.repo-name .el-icon { flex: none; color: var(--text-2); font-size: 18px; }
.tag-field :deep(input), .src-row code { font-family: ui-monospace, Consolas, monospace; font-weight: 600; }
.src-row { gap: 4px 8px; flex-wrap: wrap; }
.src-row code {
  color: var(--accent);
  background: var(--accent-soft);
  font-size: 12px;
  border-radius: 4px;
  padding-inline: 6px;
}
.src-details { grid-column: 1 / -1; min-width: 0; }
.src-bad { color: var(--danger); }
.src-warn { color: var(--warning); }
.source-grid + .java-options { border-top: 1px solid var(--panel-line); margin-top: 14px; padding-top: 12px; }
.java-options .el-button { gap: 6px; color: var(--text-2); padding: 0; }
.java-options .expand { transition: transform .15s; }
.java-options .expanded { transform: rotate(90deg); }
.java-fields { margin-top: 10px; }
.build-row {
  display: grid;
  grid-template-columns: minmax(152px, 22%) minmax(0, 1fr) minmax(310px, 1fr);
  align-items: end;
  gap: 6px 16px;
  color: var(--text-2);
  font-size: 13px;
}
.build-row + .build-row {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--border);
}
.build-node {
  display: flex;
  gap: 8px;
  align-items: center;
  min-height: 34px;
  color: var(--text-1);
  font-weight: 500;
  overflow-wrap: anywhere;
}
.build-node .el-icon { color: var(--text-2); font-size: 17px; flex: none; }
.build-field {
  display: grid;
  min-width: 0;
  gap: 6px;
  line-height: 18px;
  --el-component-size: 34px;
  --el-text-color-placeholder: color-mix(in srgb, var(--text-2) 86%, var(--panel));
}
.has-error .build-field { --el-input-border-color: var(--danger); }
.has-error :deep(.el-input .el-input__wrapper) { box-shadow: inset 0 0 0 1px var(--danger); }
.build-node + .test-policy { grid-column: 2 / -1; max-width: 380px; }
.test-policy :deep(.el-segmented) {
  --el-segmented-bg-color: var(--bg);
  --el-segmented-color: var(--text-2);
  --el-segmented-item-selected-color: var(--accent);
  --el-segmented-item-selected-bg-color: var(--panel);
  --el-segmented-padding: 3px;
  min-height: 34px;
  font-size: 13px;
}
.test-policy :deep(.el-segmented__item-selected) { box-shadow: var(--shadow-panel); }
.test-policy :deep(.el-segmented__item:first-of-type) { flex-grow: 1.35; }
.test-policy :deep(.el-segmented__item.is-selected) { font-weight: 600; }
.build-error { grid-column: 2 / -1; }
@media (max-width: 880px) {
  .build-row { grid-template-columns: minmax(0, 1fr) minmax(310px, 1fr); gap: 8px 16px; }
  .build-node, .build-error, .build-node + .test-policy { grid-column: 1 / -1; }
  .build-node { min-height: 0; }
}
@media (max-width: 640px) {
  .build-row { grid-template-columns: minmax(0, 1fr); row-gap: 12px; }
  .test-policy :deep(.el-segmented__item) { padding-inline: 2px; }
  .build-field { --el-component-size: 38px; }
  .test-policy :deep(.el-segmented) { min-height: 38px; }
}

.panel-heading { flex-wrap: wrap; gap: 6px 12px; }
.panel-heading h3 { gap: 9px; color: var(--text-1); font-size: 16px; font-weight: 600; }
.panel-heading h3 .el-icon { color: var(--info); font-size: 18px; }
.pipeline-graph { overflow: hidden; padding: 0; }
.pipeline-graph .panel-heading { padding: 16px clamp(12px, 1.75vw, 22px); border-bottom: 1px solid var(--panel-line); }
.node-count { margin-left: auto; gap: 6px; white-space: nowrap; color: var(--text-2); }
.node-count .el-button { margin-left: 8px; border-left: 1px solid var(--border-strong); padding-left: 14px; border-radius: 0; }
.graph {
  position: relative;
  min-height: 220px;
  max-height: min(52vh, 540px);
  background: color-mix(in srgb, var(--bg) 90%, var(--el-color-primary));
}
.graph :deep(.vue-flow__node) { cursor: pointer; }
.graph :deep(.pnode) {
  width: 240px;
  height: 60px;
  align-items: center;
  background: color-mix(in srgb, var(--panel) 89%, var(--el-color-primary));
  border-color: color-mix(in srgb, var(--border-strong) 80%, var(--info));
  line-height: 18px;
}
.graph :deep(.pnode:hover) { border-color: var(--info); }
.graph :deep(.pnode-type) { color: var(--text-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.graph :deep(.pnode-port) { background: var(--info); }
.graph :deep(.pnode.skipped) { background: var(--panel); opacity: .75; border-color: var(--text-3); }
.graph :deep(.skipped .pnode-title), .graph :deep(.skipped .pnode-icon) { color: var(--text-2); }
.graph :deep(.skipped .pnode-icon) { background: var(--panel-hover); }
.graph :deep(.pnode-status) {
  position: static;
  color: var(--text-2);
  padding: 0;
  border: 0;
  flex: none;
}
.graph :deep(.vue-flow__controls) {
  display: flex;
  flex-direction: row;
  margin: 8px;
  border-radius: 6px;
  overflow: hidden;
  border: 1px solid var(--border-strong);
}
.graph :deep(.vue-flow__controls-button) {
  width: 21px;
  height: 21px;
  background: var(--panel);
  border: 0;
  fill: var(--text-2);
}
.graph :deep(.vue-flow__controls-button + button) { border-left: 1px solid var(--border-strong); }
.graph :deep(.vue-flow__controls-button:hover) { background: var(--panel-hover); fill: var(--info); }
.empty { position: absolute; inset: 0; display: grid; place-items: center; pointer-events: none; }
.deployment { display: grid; grid-template-columns: minmax(0, 1fr); gap: 15px; }
.deployment .el-switch { height: 22px; }
.deployment-note { display: flex; gap: 14px; align-items: center; color: var(--text-2); }
.deployment-note > span { flex: 0 0 64px; font-size: 14px; }
.deployment-note :deep(textarea) { padding: 9px 70px 9px 12px; }
.run-footer { justify-content: space-between; flex-wrap: wrap; }
.run-status { font-size: 13px; line-height: 20px; text-align: left; color: var(--text-2); flex-wrap: wrap; gap: 2px 10px; }
.run-status span + span::before { content: '·'; margin-right: 10px; color: var(--text-3); }
.run-status b, .node-count b { color: var(--text-1); }
.run-actions { margin-left: auto; }
.run-actions .el-button { height: var(--el-component-size); padding-inline: 20px; }
@media (max-width: 960px) {
  .source-grid.has-tag:not(.tag-only) { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
  .tag-field { grid-column: 1 / -1; grid-row: auto; }
  .panel-heading .hint { order: 1; flex-basis: 100%; }
}
@media (max-width: 640px) {
  .source-grid, .source-grid.has-tag:not(.tag-only) { grid-template-columns: minmax(0, 1fr); }
  .run-header { gap: 8px; flex-wrap: wrap; padding-block: 12px; }
  .run-header h2 { font-size: 18px; }
  .pipeline-name { font-size: 14px; flex: 1; padding-left: 8px; }
  .run-header .el-button { margin-left: 0; flex-basis: 100%; justify-content: flex-start; }
  .node-count { margin-left: 0; }
  .deployment-note { flex-direction: column; align-items: stretch; gap: 6px; }
  .deployment-note > span { flex-basis: auto; }
  .run-actions .el-button { padding-inline: 12px; }
}
</style>

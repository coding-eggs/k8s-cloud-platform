<script setup lang="ts">
/**
 * 触发运行前的节点屏蔽：**在画布上图选**，不是列表。
 *
 * <p>点一个节点 = 屏蔽它和它的全部下游；再点一次 = 恢复它和它的上游。
 * 规则与后端 `PipelineCanvasMask.maskedClosure` 同一条 —— 这里只做交互便利，
 * 服务端会自己再展开一次，不信任提交的集合。
 *
 * <p>图就是编辑器里那张图（同一份画布、同一套节点卡片、同样的坐标），
 * 所以「哪个节点接哪个」不用再看文字猜。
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
import { Box, Coffee, RefreshLeft } from '@element-plus/icons-vue'
import { pipelineApi } from '@/api'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import type {
  PipelineCanvasEdge, PipelineCanvasNode, PipelineConnection, PipelineDeployTarget as DeployTarget,
  PipelineRunParameters, PipelineSourceRef,
} from '@/types'
import { usePipelineNodeTypes } from '@/composables/usePipelineNodeTypes'
import PipelineNodeVue from './PipelineNodeVue.vue'
import PipelineDeployTarget from './PipelineDeployTarget.vue'
import PipelineRevisionSelect from './PipelineRevisionSelect.vue'
import PipelineSourceFiles from './PipelineSourceFiles.vue'
import { baseText, refText, repoShort } from './sourceRefText'
import { buildParameters, defaultDeployment, deploymentAfterMask, emptyParameters, imageTagHint, javaOptions, parameterError, previousParameters, runSummary } from './runParameters'
import { useRunPreview } from './useRunPreview'

const props = defineProps<{
  modelValue: boolean
  pipelineId: string
  clusterId?: string
  namespace?: string
  tenantId?: string
  nodes: PipelineCanvasNode[]
  edges: PipelineCanvasEdge[]
  title?: string
}>()
const emit = defineEmits<{
  (e: 'update:modelValue', v: boolean): void
  (e: 'started'): void
}>()
const perm = usePermission()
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
const { types: nodeTypes, load: loadNodeTypes } = usePipelineNodeTypes()
/**
 * 一个弹窗一个 flow 实例。
 * ⚠️ id 不能省：编辑器页面上已经有一个 `<VueFlow>`，不显式给 id 时
 * `useVueFlow()` 会注入**外面那个** store —— 两张图会共用节点，`fitView` 也会去 fit 外面的画布。
 */
const flowId = `pipeline-mask-${Math.random().toString(36).slice(2, 9)}`
/** 弹窗在打开动画期间量到的视口偏小 —— `fit-view-on-init` 会把右侧节点算到框外，打开后再 fit 一次 */
const { fitView, viewportHelper } = useVueFlow(flowId)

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
  if (deploy.value) void showDeployment()
}

/** 图上的节点：坐标、卡片与编辑器一致；未选中的显示为「已屏蔽」 */
const flowNodes = computed<Node[]>(() =>
  (props.nodes ?? []).map((n, i) => ({
    id: n.id,
    type: 'pipeline',
    position: n.position
      ? { x: n.position.x, y: n.position.y }
      : { x: 60 + (i % 3) * 288, y: 40 + Math.floor(i / 3) * 120 },
    data: {
      nodeType: n.type,
      name: n.name ?? '',
      config: n.config,
      runSummary: runSummary(n, draft.value),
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
      markerEnd: MarkerType.ArrowClosed,
      style: {
        stroke: cut ? 'var(--border)' : 'var(--border-strong)',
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
const deploymentSection = ref<HTMLElement>()
// 屏蔽全部镜像只暂停本次部署，保留弹窗内的开关和目标应用。
const deploy = computed(() => images.value.length ? deployDraft.value : undefined)
const builds = computed(() => active.value
  .filter(node => node.type === 'image' || node.type === 'java')
  .map(node => ({
    node,
    java: node.type === 'java' ? javaOptions(node) : null,
    error: parameterError(node, draft.value),
  }))
  .filter(({ java }) => !java || java.profile || java.tests))
const parameters = computed(() => buildParameters(active.value, {
  ...draft.value,
  autoDeploy: deploy.value ? { ...deploy.value, note: deployNote.value } : undefined,
}))
const {
  gitNodes, sources, pinnedShas, previewLoading, diffLoading, previewError, loadPreview, patchLoader,
} = useRunPreview(props, active, masked, parameters)

function canDiff(s: PipelineSourceRef): boolean {
  return Boolean(s.sha && s.baseSha && s.sha !== s.baseSha)
}

function enableDeploy(on: boolean) {
  validTarget.value = false
  deployDraft.value = on ? defaultDeployment(images.value) : undefined
  if (on) void showDeployment()
}

async function showDeployment() {
  await nextTick()
  deploymentSection.value?.scrollIntoView({ block: 'start', behavior: 'instant' })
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

let fetchingConnections = false
watch(() => !!deploy.value, async enabled => {
  if (!enabled || fetchingConnections || connections.value.length) return
  fetchingConnections = true
  try {
    connections.value = await pipelineApi.registryConnections()
  } catch {
    // 拦截器已提示
  } finally {
    fetchingConnections = false
  }
})

async function reuseLast() {
  reusing.value = true
  try {
    const last = (await pipelineApi.runs(props.pipelineId, 1, 1)).items[0]
    if (!last) return ElMessage.info('这条流水线还没有运行记录')
    const run = await pipelineApi.runGet(last.runName)
    if (!props.modelValue) return
    const previous = previousParameters(active.value, run)
    draft.value = previous.draft
    if (images.value.length) deployDraft.value = canDeploy.value ? previous.autoDeploy : undefined
    // 即使两次参数完全相同，也要获取新提交。引用变化时由 useRunPreview 自动刷新。
    if (gitNodes.value.length) {
      await nextTick()
      if (!previewLoading.value) void loadPreview()
    }
    ElMessage.success('已加载 ' + run.runName + ' 的参数，请核对后运行')
  } catch (e) {
    if (e instanceof SyntaxError) ElMessage.warning('该次运行的参数无法读取')
  } finally {
    reusing.value = false
  }
}

const blocked = computed(() => {
  if (!props.pipelineId || !runnableCount.value) return '请选择要运行的节点'
  if (builds.value.some(row => row.error)) return '请检查构建参数'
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
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    class="pipeline-run-dialog"
    :title="title ?? '触发运行'"
    width="min(1040px, 94vw)" top="5vh"
    @opened="viewportHelper.viewportInitialized && fitView({ padding: 0.15 })"
    :close-on-click-modal="false" :close-on-press-escape="!submitting" :show-close="!submitting"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div class="dialog-body" v-loading="submitting || reusing">
      <div class="toolbar">
        <span>参数只影响本次运行，留空沿用节点配置。</span>
        <el-button v-if="gitNodes.length || builds.length" link type="primary" :icon="RefreshLeft" :loading="reusing"
                   title="按当前选中的节点加载上次参数，并重新解析提交" @click="reuseLast">
          使用上次运行参数
        </el-button>
      </div>

      <div v-if="gitNodes.length" class="sources">
        <div class="sources-title">源码 · 分支或标签</div>
        <div v-for="n in gitNodes" :key="n.id" class="param-row">
          <span class="node-name" :title="n.config.repo">{{ n.name || n.id }} · {{ repoShort(n.config.repo || '') }}</span>
          <PipelineRevisionSelect v-model="draft.revisionOverrides[n.id]" :node="n"
                                  :pipeline-id="pipelineId" :tenant-id="tenantId" @refresh="loadPreview()" />
        </div>
        <div v-if="previewLoading" class="src-note">正在解析仓库…（要连远端仓库，最多约 30 秒）</div>
        <div v-else-if="previewError" class="src-note src-bad">源码预览不可用：{{ previewError }}</div>
        <template v-else>
          <div
            v-for="s in sources"
            :key="s.nodeId + ':' + s.sha"
            class="src-item"
          >
            <div class="src-row">
              <span class="src-repo">{{ repoShort(s.repo) }}</span>
              <span class="src-ref">{{ refText(s) }}</span>
              <template v-if="s.sha">
                <code class="src-sha" :title="s.sha">{{ s.shortSha }}</code>
                <!-- 提交标题要浅取一个 commit 才有（与「查看变更」那一次一起取）—— 没有就不占位 -->
                <span v-if="s.subject" class="src-subject" :title="s.subject">{{ s.subject }}</span>
                <span class="src-base">{{ baseText(s) }}</span>
                <!-- 已经算过就不再显示按钮（清单已经摊在下面了） -->
                <el-button
                  v-if="canDiff(s) && !(s.files && s.files.length)"
                  link
                  type="primary"
                  class="src-diff"
                  :loading="diffLoading"
                  @click="loadPreview(true)"
                >
                  查看变更
                </el-button>
              </template>
              <span v-else class="src-bad">{{ s.error || '未解析出提交' }}</span>
            </div>
            <!-- 变更清单：点过「查看变更」才有（要下载整棵快照，不能自动来） -->
            <PipelineSourceFiles
              v-if="s.files && s.files.length"
              :source="s"
              :max-height="220"
              :patch-loader="patchLoader"
              class="src-files"
            />
            <!-- 拿不到变更/提交信息的原因 —— 不影响运行，所以只是说明 -->
            <div v-if="s.warning" class="src-note src-warn">{{ s.warning }}</div>
          </div>
        </template>
      </div>

      <section v-if="builds.length" class="sources build-section" aria-label="构建参数">
        <h3 class="sources-title">构建参数</h3>
        <div v-for="{ node: n, java, error } in builds" :key="n.id" class="build-row"
             :class="{ 'has-error': error }" role="group" :aria-label="n.name || n.id">
          <div class="build-node">
            <el-icon aria-hidden="true"><Coffee v-if="n.type === 'java'" /><Box v-else /></el-icon>
            <span>{{ n.name || n.id }}</span>
          </div>
          <template v-if="java">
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
          </template>
          <label v-else class="build-field image-tag">
            <span>镜像 Tag</span>
            <el-input v-model="draft.imageTags[n.id]" clearable maxlength="128"
                      :aria-invalid="!!error" :aria-describedby="error ? flowId + n.id : undefined"
                      :placeholder="'沿用 · ' + imageTagHint(n)" />
          </label>
          <div v-if="error" :id="flowId + n.id" role="alert" class="src-note src-bad build-error">{{ error }}</div>
        </div>
      </section>

      <section v-if="deploy && canDeploy" ref="deploymentSection" class="sources" aria-label="部署目标">
        <h3 class="sources-title">部署目标</h3>
        <PipelineDeployTarget :model-value="deploy" @update:model-value="deployDraft = $event"
                              class="deployment" :nodes="images" :masked-nodes="masked" :connections="connections"
                              :tenant-id="tenantId" :cluster-id="clusterId" :namespace="namespace"
                              @valid="validTarget = $event" />
        <label class="build-field deployment-note">
          <span>发布补充说明（可选）</span>
          <el-input v-model="deployNote" type="textarea" :autosize="{ minRows: 2, maxRows: 5 }"
                    maxlength="512" show-word-limit placeholder="可填写发布原因、影响范围或验证事项" />
          <span class="src-note">构建成功后，平台会将本次可核实的 Git 提交说明自动写入发布记录。</span>
        </label>
      </section>

      <div class="hint">点击节点可屏蔽它和全部下游，再点恢复它和上游。屏蔽镜像节点会隐藏对应的 Tag 和部署服务，并取消相关勾选。</div>
      <div class="graph">
        <VueFlow
          :id="flowId"
          :nodes="flowNodes"
          :edges="flowEdges"
          :nodes-draggable="false"
          :nodes-connectable="false"
          :edges-updatable="false"
          :zoom-on-double-click="false"
          :min-zoom="0.2"
          :max-zoom="1.6"
          fit-view-on-init
          @node-click="onNodeClick"
        >
          <template #node-pipeline="nodeProps">
            <PipelineNodeVue :id="nodeProps.id" :data="nodeProps.data" />
          </template>
          <Background :gap="18" :size="1.4" pattern-color="var(--border-strong)" />
          <Controls position="bottom-right" />
        </VueFlow>
        <div v-if="!(nodes ?? []).length" class="empty">这条流水线还没有节点</div>
      </div>

      <div class="summary">
        本次运行 <b>{{ runnableCount }}</b> 个节点，屏蔽 <b>{{ masked.length }}</b> 个
        <el-button v-if="masked.length" link type="primary" class="reset" @click="resetAll">
          全部恢复
        </el-button>
      </div>

    </div>
    <template #footer>
      <div class="toolbar">
        <div class="param-row run-status">
          <template v-if="hasImageNodes && canDeploy">
            <el-switch :model-value="Boolean(deploy)" aria-label="自动部署" active-text="自动部署"
                       :disabled="!images.length || submitting || reusing" @update:model-value="enableDeploy(Boolean($event))" />
            <el-button v-if="deploy" link type="primary" :disabled="submitting || reusing" @click="showDeployment">
              {{ deploy.targets.length ? '已选 ' + deploy.targets.length + ' 个服务' : '选择部署服务' }}
            </el-button>
          </template>
          <span v-if="blocked">{{ blocked }}</span>
          <span v-else-if="hasImageNodes && canDeploy && !images.length">请恢复镜像节点后再部署</span>
        </div>
        <div>
          <el-button :disabled="submitting" @click="emit('update:modelValue', false)">取消</el-button>
          <el-button type="primary" :disabled="Boolean(blocked) || reusing" :loading="submitting" @click="confirm">
            {{ deploy ? '运行并自动部署' : '触发运行' }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.pipeline-run-dialog.el-dialog) {
  display: flex;
  flex-direction: column;
  max-height: 90vh;
}
:global(.pipeline-run-dialog > .el-dialog__body) {
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.dialog-body {
  overflow: auto;
  padding-right: 4px;
}
.toolbar, .param-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  color: var(--text-2);
  font-size: 13px;
}
.toolbar { justify-content: space-between; text-align: left; }
.dialog-body .toolbar { margin-bottom: 12px; }
.param-row { column-gap: 16px; }
.node-name { flex: 0 1 22%; overflow-wrap: anywhere; }
.param-row + .param-row { margin-top: 8px; }
.run-status { flex: 1 1 260px; }
.deployment-note { margin-top: 12px; font-size: 13px; }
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
.image-tag { grid-column: 2 / -1; }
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
  .build-node, .image-tag, .build-error, .build-node + .test-policy { grid-column: 1 / -1; }
  .build-node { min-height: 0; }
  .node-name { flex-basis: 180px; }
}
@media (max-width: 640px) {
  .node-name { flex-basis: 100%; }
  .build-row { grid-template-columns: minmax(0, 1fr); row-gap: 12px; }
  .test-policy :deep(.el-segmented__item) { padding-inline: 2px; }
  .build-field { --el-component-size: 38px; }
  .test-policy :deep(.el-segmented) { min-height: 38px; }
}
.hint {
  font-size: 12px;
  color: var(--text-3);
  margin-bottom: 10px;
}
.graph {
  position: relative;
  height: 34vh;
  min-height: 240px;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--bg);
}
/* 图上的节点是**可点的**（点它 = 屏蔽/恢复）—— 光标本身就是提示 */
.graph :deep(.vue-flow__node) {
  cursor: pointer;
}
.empty {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  font-size: 13px;
  color: var(--text-3);
  pointer-events: none;
}
.summary {
  margin-top: 10px;
  font-size: 12px;
  color: var(--text-2);
}
.reset {
  margin-left: 8px;
  font-size: 12px;
}

/* ---- 源码预览 ---- */
.sources {
  margin-bottom: 12px;
  padding: 12px 16px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--panel);
}
.sources-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-1);
  margin: 0 0 10px;
}
.src-note {
  font-size: 12px;
  color: var(--text-3);
}
.src-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 12px;
  line-height: 20px;
}
.src-item {
  padding-top: 6px;
}

.src-files {
  margin: 2px 0 6px 0;
}
.src-diff {
  flex-shrink: 0;
  font-size: 12px;
}
.src-repo {
  color: var(--text-1);
  font-weight: 500;
  flex-shrink: 0;
}
.src-ref {
  color: var(--text-3);
  flex-shrink: 0;
}
.src-sha {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11.5px;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--panel-hover);
  color: var(--accent);
  flex-shrink: 0;
}
.src-subject {
  color: var(--text-2);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}
.src-base {
  margin-left: auto;
  flex-shrink: 0;
  color: var(--text-3);
}
.src-bad {
  color: var(--danger);
}
.src-warn {
  color: var(--warning);
}
</style>

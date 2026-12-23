<script setup lang="ts">
/**
 * 右侧属性面板。**完全由后端给的 schema 渲染** —— 加字段不用改这里一行。
 *
 * 三类受控行为（外加顶部那个**不来自 schema** 的「名称」输入 —— 它是画布级的东西，
 * 见 `PipelineCanvasNode.name`；留空 = 显示节点 id）：
 * 1. `IMAGE` 字段挂**镜像候选补全**（S3.1 那套 `useImageSuggest`）——
 *    「不用背镜像名」正是 S3.1 存在的理由，在这里兑现。
 * 2. `SELECT` 用 `options` 渲染。
 * 3. **选预设只换默认值**：`preset` 变化时把 `image` / `command` 两个框填上该预设的值，
 *    **不锁死任何字段**（用户明确要求：预设只是预设，都能改）。
 */
import { computed, onMounted, ref } from 'vue'
import { usePipelineNodeTypes } from '@/composables/usePipelineNodeTypes'
import { useImageSuggest } from '@/composables/useImageSuggest'
import { apiCodes } from '@/apiCodes'
import { usePermission } from '@/stores/permission'
import PipelineDeployTarget from './PipelineDeployTarget.vue'
import { javaOptions } from './runParameters'
import type {
  PipelineCanvasNode,
  PipelineConnection,
  PipelineDeployTarget as DeployTarget,
  PipelineNodeField,
  PipelineRunControlPatch,
  RegistrySuggestItem,
} from '@/types'

const props = defineProps<{
  node: PipelineCanvasNode
  /** 可引用的 git 连接（窄投影，只有被授权的才在里面） */
  gitConnections: PipelineConnection[]
  /** 可引用的镜像仓库连接（同上；镜像节点的目标地址由它决定） */
  registryConnections: PipelineConnection[]
  clusterId?: string
  namespace?: string
  tenantId?: string
}>()
const emit = defineEmits<{
  (e: 'change'): void
  /** 改名：名字是**画布级**的东西，不在 `fields` 里，所以单独一条事件（见 editor 的 onRename） */
  (e: 'rename', name: string): void
  /** 运行控制（失败也继续 / 收尾执行 / 收尾时机）—— 同上，画布级的东西走自己的事件 */
  (e: 'runControl', patch: PipelineRunControlPatch): void
}>()

const { byType, optionsOf, presetOf, load: loadNodeTypes } = usePipelineNodeTypes()
const { fetchImageSuggestions } = useImageSuggest()
const perm = usePermission()

// 自己也要拉一次节点 schema：这份单例由**先挂载的那个组件**填，面板不拉的话
// 单独用（父组件没拉过）就只会显示「未知节点类型」。load() 是幂等的（单例缓存 inflight）
onMounted(loadNodeTypes)

const schema = computed(() => byType(props.node.type))
const fields = computed(() => {
  const fields = schema.value?.fields ?? []
  if (props.node.type !== 'java') return fields
  const options = javaOptions(props.node)
  return fields.filter(f => (f.key !== 'mavenProfile' || options.profile) && (f.key !== 'skipTests' || options.tests))
})
const isShell = computed(() => props.node.type === 'shell')
const isGit = computed(() => props.node.type === 'git')
const registry = computed(() =>
  props.registryConnections.find(c => c.id === valueOf('registryConnectionId').trim()))
/** 面板标题：起了名就是名，没起就还是 id（总是有东西可看） */
const displayName = computed(() => (props.node.name ?? '').trim() || props.node.id)

function valueOf(key: string): string {
  return props.node.config[key] ?? ''
}

function setValue(key: string, v: string) {
  if (key === 'registryConnectionId' || key === 'imageName') {
    delete props.node.config.deployAppId
    delete props.node.config.deployServiceKey
  }
  props.node.config[key] = v
  emit('change')
}

function changeTarget({ appId, targets }: DeployTarget) {
  setValue('deployAppId', appId)
  setValue('deployServiceKey', targets[0]?.serviceKey || '')
}

/**
 * 选预设 = 把它的镜像与命令填进去。两个框之后照样能改。
 *
 * ⚠️ **必须挂在"用户改了这个控件"上，不能挂 watch**：面板在切换选中节点时不卸载，
 * 而 watch 的 getter 依赖 `props.node` —— 换节点时它会拿**新节点的** preset 执行一次，
 * 把用户在旧节点上手改过的 image/command 静默覆盖掉（而那正是规格最强调的"预设只是默认值"）。
 */
function onPresetChange(key: string) {
  setValue('preset', key)
  const p = presetOf(key)
  if (!p) return
  if (p.image) setValue('image', p.image)
  if (p.command) setValue('command', p.command)
}

/** IMAGE 字段的候选：**整段替换**（后端给的已经是完整镜像串），候选右侧标来源连接名 */
function onImageFetch(query: string, cb: (items: { value: string; connectionName?: string }[]) => void) {
  fetchImageSuggestions(query, (items: RegistrySuggestItem[]) =>
    cb(items.map((i) => ({ value: i.value, connectionName: i.connectionName }))),
  )
}

/**
 * 「高级」折叠。后端把「常态不用填、但排障时必须能填」的字段标成 `advanced`
 * （代理就是第一个），它们摊在面板上会把真正要看的字段挤下去。
 *
 * ⚠️ 开关插在**第一个 advanced 字段之前**：面板的字段顺序完全由后端 schema 决定，
 * 所以只要求 advanced 一律排在末尾（现在就是这么写的），不用在前端把数组切成两段。
 * 展开状态有意**不跟着切节点重置** —— 连着给几个节点配代理时，收起来更烦人。
 */
const advancedOpen = ref(false)
const firstAdvancedKey = computed(() => fields.value.find((f) => f.advanced)?.key)

function isFirstAdvanced(f: PipelineNodeField): boolean {
  return f.advanced === true && f.key === firstAdvancedKey.value
}

/**
 * 「运行控制」段 —— 与上面那个「名称」一样，**不在后端的 `fields` 里**：
 * 它不是某个节点类型的参数，而是这个节点**在流程里怎么走**（跟着画布走，不进 config）。
 *
 * 三个取值都与后端成对，改要一起改：
 * · `'continue'` → `PipelineRenderer.CONTINUE`
 * · `always` / `failed` / `succeeded` → `PipelineRenderer.WHEN_ALWAYS / WHEN_FAILED / WHEN_SUCCEEDED`
 */
const WHEN_OPTIONS = [
  { value: 'always', label: '总是执行' },
  { value: 'failed', label: '仅前面有节点失败时' },
  { value: 'succeeded', label: '仅前面全部成功时' },
]
const isFinally = computed(() => props.node.finallyTask === true)
const isContinuing = computed(() => props.node.onError === 'continue')

function setFinally(v: boolean) {
  emit('runControl', { finallyTask: v })
}
function setContinue(v: boolean) {
  emit('runControl', { onError: v ? 'continue' : '' })
}
function setWhen(v: string) {
  emit('runControl', { finallyWhen: v || 'always' })
}
</script>

<template>
  <div class="props">
    <div class="props-title">{{ displayName }}</div>

    <!-- 名称：**不在 fields 里** —— 它是画布级的东西，不是节点类型自己的字段。
         填了就一路显示人话（画布卡片、运行详情、渲染出的 taskSpec.displayName） -->
    <div class="props-field">
      <label>名称</label>
      <el-input
        :model-value="node.name ?? ''"
        maxlength="60"
        :placeholder="node.id"
        @update:model-value="(v: string) => emit('rename', v)"
      />
      <div class="props-help">
        画布与运行详情显示它，留空 = 显示节点 id（<code>{{ node.id }}</code>）。
        id 是 Tekton 的 task 名、也是日志与运行状态的键 —— 改名字不会动它。
      </div>
    </div>

    <el-empty v-if="!schema" description="未知节点类型" :image-size="60" />

    <template v-for="f in fields" :key="f.key">
      <!-- 「高级」开关：只出现在第一个 advanced 字段之前（见 isFirstAdvanced 的说明） -->
      <div v-if="isFirstAdvanced(f)" class="props-advanced-toggle" @click="advancedOpen = !advancedOpen">
        <span>高级</span>
        <span class="caret">{{ advancedOpen ? '▴' : '▾' }}</span>
      </div>

      <div v-if="!f.advanced || advancedOpen" class="props-field">
        <label>{{ f.label }}<span v-if="f.required" class="req">*</span></label>

        <!-- git 连接：候选来自**被授权**的窄投影；没被授权的不出现在这里（Review Focus #4） -->
        <el-select
          v-if="isGit && f.key === 'connectionId'"
          :model-value="valueOf(f.key)"
          clearable
          placeholder="不选 = 匿名拉取公开仓库"
          style="width: 100%"
          @update:model-value="(v: string) => setValue(f.key, v ?? '')"
        >
          <el-option v-for="c in gitConnections" :key="c.id" :label="c.name" :value="c.id" />
        </el-select>

        <el-select
          v-else-if="f.key === 'preset'"
          :model-value="valueOf(f.key)"
          style="width: 100%"
          @update:model-value="(v: string) => onPresetChange(v ?? '')"
        >
          <el-option v-for="o in optionsOf(f)" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>

        <!-- 镜像节点的目标仓库：**必须下拉**，候选只含被授权可用的（窄投影，没有凭据内容） -->
        <el-select
          v-else-if="f.key === 'registryConnectionId'"
          :model-value="valueOf(f.key)"
          placeholder="选一条被授权的镜像仓库连接"
          style="width: 100%"
          @update:model-value="(v: string) => setValue(f.key, v ?? '')"
        >
          <el-option v-for="c in registryConnections" :key="c.id"
                     :label="c.project ? `${c.name}（项目 ${c.project}）` : c.name" :value="c.id" :disabled="!!c.componentIssue">
            <span :title="c.componentIssue || c.componentWarning || undefined">{{ c.name }}{{ c.project ? '（项目 ' + c.project + '）' : '' }}
              <template v-if="c.componentIssue || c.componentWarning"> · {{ c.componentIssue || c.componentWarning }}</template></span>
          </el-option>
        </el-select>

        <el-select
          v-else-if="f.type === 'SELECT'"
          :model-value="valueOf(f.key)"
          style="width: 100%"
          @update:model-value="(v: string) => setValue(f.key, v ?? '')"
        >
          <el-option
            v-for="o in optionsOf(f)"
            :key="o.value"
            :label="o.label"
            :value="o.value"
          />
        </el-select>

        <!-- IMAGE：挂候选补全。失败静默、选中整段替换 —— 与 S3.1 的两处完全一致 -->
        <el-autocomplete
          v-else-if="f.type === 'IMAGE'"
          :model-value="valueOf(f.key)"
          :fetch-suggestions="onImageFetch"
          :placeholder="f.placeholder ?? ''"
          style="width: 100%"
          @update:model-value="(v: string) => setValue(f.key, v)"
        >
          <template #default="{ item }">
            <div class="suggest-row">
              <span class="suggest-value">{{ item.value }}</span>
              <span v-if="item.connectionName" class="suggest-source">{{ item.connectionName }}</span>
            </div>
          </template>
        </el-autocomplete>

        <el-input
          v-else-if="f.type === 'TEXTAREA'"
          type="textarea"
          :rows="4"
          :model-value="valueOf(f.key)"
          :placeholder="f.placeholder ?? ''"
          @update:model-value="(v: string) => setValue(f.key, v)"
        />

        <!-- 开关：值仍是 "true"/"false" 字符串（config 的形状不为此破例） -->
        <el-switch
          v-else-if="f.type === 'BOOLEAN'"
          :model-value="valueOf(f.key) === 'true'"
          @update:model-value="(v: boolean) => setValue(f.key, v ? 'true' : 'false')"
        />

        <!-- 数字：只收数字，**单位由 schema 固定**在输入框后面（用户不用写、也写不了单位） -->
        <el-input
          v-else-if="f.type === 'NUMBER'"
          type="number"
          :model-value="valueOf(f.key)"
          :placeholder="f.placeholder ?? ''"
          @update:model-value="(v: string) => setValue(f.key, v)"
        >
          <template v-if="f.unit" #suffix>{{ f.unit }}</template>
        </el-input>

        <el-input
          v-else
          :model-value="valueOf(f.key)"
          :placeholder="f.placeholder ?? ''"
          @update:model-value="(v: string) => setValue(f.key, v)"
        />

        <div v-if="f.key === 'registryConnectionId' && registry?.componentIssue" class="props-help" role="status">
          {{ registry.componentIssue }}。可保留配置，运行前请更换连接或屏蔽此节点。
        </div>
        <div v-else-if="f.key === 'registryConnectionId' && registry?.componentWarning" class="props-help" role="status">
          {{ registry.componentWarning }}
        </div>
        <div v-if="f.help" class="props-help">{{ f.help }}</div>
      </div>
    </template>

    <template v-if="node.type === 'image' && perm.has(apiCodes.applicationWrite)">
      <div class="props-section">默认发布目标（可选）</div>
      <PipelineDeployTarget :nodes="[node]" :connections="registryConnections"
                            :tenant-id="tenantId" :cluster-id="clusterId" :namespace="namespace"
                            :model-value="{
                              appId: node.config.deployAppId || '',
                              targets: node.config.deployServiceKey ? [{ nodeId: node.id, serviceKey: node.config.deployServiceKey }] : [],
                            }"
                            editing @update:model-value="changeTarget" />
      <div class="props-help">运行时开启自动部署，才会发布到该目标。</div>
    </template>

    <!-- 运行控制：**画布级**的东西（与上面那个「名称」一样不在 fields 里）——
         它决定这个节点在流程里怎么走，而不是它自己干什么活。
         ⚠️ 有意排在节点自己的字段**之后**：面板窄、字段多，日常改的是仓库/命令，
         把这块摆前面会把它们挤到折叠线以下。 -->
    <div class="props-section">运行控制</div>

    <div class="props-field">
      <label>收尾执行</label>
      <el-switch :model-value="isFinally" @update:model-value="(v: boolean) => setFinally(v)" />
      <div class="props-help">
        勾上 = 挪到流程最后（Tekton 的 finally）：不参与连线顺序，前面的节点怎么走都会轮到它。
        跑不跑由下面的时机决定。勾上时会摘掉它的连线（收尾节点之间没有、也不能有顺序）。
      </div>
    </div>

    <div v-if="isFinally" class="props-field">
      <label>收尾时机</label>
      <el-select
        :model-value="node.finallyWhen ?? 'always'"
        style="width: 100%"
        @update:model-value="(v: string) => setWhen(v)"
      >
        <el-option v-for="o in WHEN_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
      </el-select>
      <div class="props-help">
        「前面有节点失败」看的是这一趟的总体结果：只要有节点失败（哪怕它勾了「失败后继续」）
        就算，全部成功不算。
      </div>
    </div>

    <div class="props-field">
      <label>失败后继续</label>
      <el-switch :model-value="isContinuing" @update:model-value="(v: boolean) => setContinue(v)" />
      <div class="props-help">
        勾上 = 这个节点失败不阻断它的下游。不勾 = 它失败，所有下游直接跳过（Tekton 的默认行为）。
        收尾节点上勾它 = 这个收尾节点自己失败也不会把整趟运行判成失败。
      </div>
    </div>
  </div>
</template>

<style scoped>
.props {
  width: 300px;
  flex: 0 0 300px;
  padding: 10px 12px;
  border-left: 1px solid var(--border, #ebeef5);
  overflow: auto;
}
.props-title {
  font-weight: 600;
  margin-bottom: 10px;
  word-break: break-all;
}
.props-field {
  margin-bottom: 12px;
}
/* 段标题：**画布级**的东西（名称 / 运行控制）与节点自己的字段清单之间的分界 */
.props-section {
  margin: 14px 0 10px;
  padding-top: 10px;
  border-top: 1px solid var(--border, #ebeef5);
  font-size: 12px;
  font-weight: 600;
  color: var(--text-2);
}
/* 「高级」折叠的开关（收着的是常态字段，摊开的才是代理这类排障字段） */
.props-advanced-toggle {
  display: flex;
  align-items: center;
  gap: 4px;
  margin: 4px 0 10px;
  padding-top: 8px;
  border-top: 1px solid var(--border, #ebeef5);
  font-size: 12px;
  color: var(--text-2);
  cursor: pointer;
  user-select: none;
}
.props-advanced-toggle .caret {
  font-size: 10px;
}
.props-field label {
  display: block;
  font-size: 12px;
  margin-bottom: 4px;
  color: var(--text-2);
}
.req {
  color: var(--danger, #f56c6c);
  margin-left: 2px;
}
.suggest-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}
.suggest-source {
  color: var(--text-3);
  font-size: 12px;
}
.props-help {
  font-size: 12px;
  color: var(--text-3);
  margin-top: 4px;
  line-height: 1.5;
  /* 说明里可以带换行与示例（节点 schema 的 help 是纯文本，用 
 分行） */
  white-space: pre-line;
}
</style>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { gpuRolloutMode, gpuRolloutPreset, needsExtraGpuPod, type GpuRolloutMode } from '@/utils/gpuRollout'
import type { RollingUpdate, Strategy, WorkloadKind } from '@/types/workload'
import FieldHelp from './FieldHelp.vue'

const props = defineProps<{ kind: WorkloadKind; hasGpu?: boolean; replicas?: number | null }>()
const model = defineModel<Strategy>()

/** type 选项按 kind：deployment=[RollingUpdate, Recreate]；statefulset/daemonset=[RollingUpdate, OnDelete] */
const TYPE_OPTIONS: Record<WorkloadKind, string[]> = {
  deployment: ['RollingUpdate', 'Recreate'],
  statefulset: ['RollingUpdate', 'OnDelete'],
  daemonset: ['RollingUpdate', 'OnDelete'],
}

/** A4：type≠RollingUpdate → 隐藏滚动参数 */
const showRolling = computed(() => (model.value?.type ?? 'RollingUpdate') === 'RollingUpdate')

/** 本地暂存：切到非 RollingUpdate 时 model 丢弃 rollingUpdate（A4，保证提交正确），但把已填的滚动参数
 *  缓存起来；切回 RollingUpdate 时恢复 —— 避免「切走再切回」丢失 maxSurge/maxUnavailable/partition。
 *  model 始终只保留当前 type 下合法的字段（A4 不变式，提交/转换器不变） */
let rollingStash: RollingUpdate | null = null
/** 防回环：外部加载（loadDetail/重置）时据此重建 stash，避免上一个工作负载的残留串数据 */
let lastEmitted: string | null = null

const gpuDeployment = computed(() => props.hasGpu && props.kind === 'deployment')
const mode = ref<GpuRolloutMode>('default')
let custom: Strategy | undefined
const showCustom = computed(() => !gpuDeployment.value || mode.value === 'custom')
const extraPod = computed(() => needsExtraGpuPod(model.value, props.replicas))

function chooseMode(next: GpuRolloutMode) {
  if (mode.value === next) return
  if (mode.value === 'custom') custom = model.value
  mode.value = next
  if (next !== 'custom') write(gpuRolloutPreset(next))
  else if (custom) write(custom)
}

watch(
  () => model.value,
  (s) => {
    const snap = JSON.stringify(s ?? null)
    const echo = snap === lastEmitted
    lastEmitted = null
    if (echo) return
    mode.value = gpuRolloutMode(s)
    custom = undefined
    // 外部加载：RollingUpdate 且有 rollingUpdate 则记入 stash；否则清空（避免残留）
    const ru = s?.rollingUpdate
    if ((s?.type ?? 'RollingUpdate') === 'RollingUpdate' && ru) {
      rollingStash = ru
    } else {
      rollingStash = null
    }
  },
  { immediate: true },
)

watch(gpuDeployment, active => {
  if (active) mode.value = gpuRolloutMode(model.value)
})

function write(partial: Partial<Strategy>): void {
  const next: Strategy = { ...(model.value ?? {}), ...partial }
  lastEmitted = JSON.stringify(next)
  model.value = next
}

/** 切到非 RollingUpdate 时丢弃 rollingUpdate（A4）；切回 RollingUpdate 从暂存恢复已填值 */
const type = computed<string>({
  get: () => model.value?.type ?? 'RollingUpdate',
  set: (t) => {
    if (t === 'RollingUpdate') {
      const ru = rollingStash ?? model.value?.rollingUpdate ?? null
      write({ type: t, rollingUpdate: ru })
    } else {
      rollingStash = model.value?.rollingUpdate ?? null
      write({ type: t, rollingUpdate: null })
    }
  },
})

function writeRolling(partial: Partial<RollingUpdate>): void {
  const cur = model.value?.rollingUpdate ?? {}
  write({ rollingUpdate: { ...cur, ...partial } })
}

// 裸整数表示副本数。未填值仍交给 Kubernetes 使用默认值。
function rollingField(field: 'maxSurge' | 'maxUnavailable') {
  const raw = computed(() => model.value?.rollingUpdate?.[field])
  const emptyUnit = ref('%')
  const unit = computed({
    get: () => raw.value == null ? emptyUnit.value : raw.value.endsWith('%') ? '%' : 'pods',
    set: (v: string) => {
      emptyUnit.value = v
      if (raw.value != null) writeRolling({ [field]: String(parseInt(raw.value, 10)) + (v === '%' ? '%' : '') })
    },
  })
  const value = computed<number | null>({
    get: () => raw.value == null ? null : parseInt(raw.value, 10),
    set: n => writeRolling({ [field]: n == null ? null : String(n) + (unit.value === '%' ? '%' : '') }),
  })
  return { unit, value }
}

const { unit: surgeUnit, value: maxSurge } = rollingField('maxSurge')
const { unit: unavailableUnit, value: maxUnavailable } = rollingField('maxUnavailable')

/** partition 为 number 型 → el-input-number */
const partition = computed<number | null>({
  get: () => model.value?.rollingUpdate?.partition ?? null,
  set: (v) => writeRolling({ partition: v ?? null }),
})

/** B5（仅 deployment）：两者都显式填 0 才非法（留空 = K8s 默认 25%，不算 0）。后端严格校验，前端仅提示 */
const b5Hint = computed(() => {
  if (props.kind !== 'deployment') return ''
  if (maxSurge.value === 0 && maxUnavailable.value === 0) return '最大超出与最大不可用不能同时为 0，至少一个须 > 0'
  return ''
})
</script>

<template>
  <!-- 更新策略独立成屏：字段按顺序自上而下竖排（不再水平并排） -->
  <el-form label-width="140px" label-position="left">
    <el-form-item v-if="gpuDeployment" label="GPU 更新方式">
      <div>
        <el-radio-group :model-value="mode" @update:model-value="chooseMode($event as GpuRolloutMode)">
          <el-radio-button value="default">默认滚动更新</el-radio-button>
          <el-radio-button value="release">先释放再更新</el-radio-button>
          <el-radio-button value="custom">自定义</el-radio-button>
        </el-radio-group>
        <div v-if="mode === 'release'" class="strategy-note warning">
          先停止 1 个旧副本。旧 Pod 退出并释放 GPU 后，新副本才能用卡。单副本服务会短暂停服。
        </div>
        <div v-else-if="type === 'Recreate'" class="strategy-note warning">先停止全部旧副本，再启动新副本，服务会中断。</div>
        <div v-else-if="extraPod" class="strategy-note">按当前副本数，更新时需要为 1 个新副本预留 GPU 和配额。</div>
        <div v-else-if="mode === 'default'" class="strategy-note">最多额外启动 25% 的副本，最多允许 25% 的副本不可用。</div>
      </div>
    </el-form-item>
    <el-form-item v-if="showCustom">
      <template #label>更新策略 <FieldHelp tip="工作负载的滚动更新方式：RollingUpdate（滚动更新，默认）/ Recreate（Deployment：先删后建）/ OnDelete（StatefulSet、DaemonSet：手动删除 Pod 才更新）。" /></template>
      <el-select v-model="type" style="width: 260px">
        <el-option v-for="t in TYPE_OPTIONS[kind]" :key="t" :label="t" :value="t" />
      </el-select>
    </el-form-item>

    <!-- deployment：最大超出 + 最大不可用 -->
    <template v-if="showCustom && showRolling && kind === 'deployment'">
      <el-form-item>
        <template #label>最大超出 <FieldHelp tip="maxSurge　更新时允许额外启动的副本数。百分比向上取整，默认 25%。" /></template>
        <div class="se-num">
          <el-input-number v-model="maxSurge" :min="0" :precision="0" :max="surgeUnit === '%' ? 100 : 2147483647"
                           controls-position="right" placeholder="默认 25%" style="width: 160px" />
          <el-select v-model="surgeUnit" aria-label="最大超出单位" style="width: 96px">
            <el-option label="%" value="%" />
            <el-option label="个副本" value="pods" />
          </el-select>
        </div>
      </el-form-item>
      <el-form-item>
        <template #label>最大不可用 <FieldHelp tip="maxUnavailable　更新时允许暂时不可用的副本数。百分比向下取整，默认 25%。" /></template>
        <div class="se-num">
          <el-input-number v-model="maxUnavailable" :min="0" :precision="0" :max="unavailableUnit === '%' ? 100 : 2147483647"
                           controls-position="right" placeholder="默认 25%" style="width: 160px" />
          <el-select v-model="unavailableUnit" aria-label="最大不可用单位" style="width: 96px">
            <el-option label="%" value="%" />
            <el-option label="个副本" value="pods" />
          </el-select>
        </div>
      </el-form-item>
    </template>

    <!-- statefulset：最大不可用 + 更新分区 -->
    <template v-else-if="showRolling && kind === 'statefulset'">
      <el-form-item>
        <template #label>最大不可用 <FieldHelp tip="maxUnavailable：滚动更新期间允许不可用的副本数百分比（K8s 默认 25%）。" /></template>
        <span class="se-num">
          <el-input-number v-model="maxUnavailable" :min="0" :max="100" controls-position="right" placeholder="默认 25" style="width: 160px" />
          <span class="se-pct">%</span>
        </span>
      </el-form-item>
      <el-form-item>
        <template #label>更新分区 <FieldHelp tip="partition：StatefulSet 分区更新，序号 ≤ partition 的 Pod 才会被更新（默认 0 = 全部）。" /></template>
        <el-input-number v-model="partition" :min="0" controls-position="right" placeholder="默认 0" style="width: 160px" />
      </el-form-item>
    </template>

    <!-- A5：daemonset 无 maxSurge，仅最大不可用 -->
    <template v-else-if="showRolling && kind === 'daemonset'">
      <el-form-item>
        <template #label>最大不可用 <FieldHelp tip="maxUnavailable：滚动更新期间允许不可用的副本数百分比（K8s 默认 25%）。" /></template>
        <span class="se-num">
          <el-input-number v-model="maxUnavailable" :min="0" :max="100" controls-position="right" placeholder="默认 25" style="width: 160px" />
          <span class="se-pct">%</span>
        </span>
      </el-form-item>
    </template>

    <!-- B5 提示：缩进到内容列（x=140） -->
    <div v-if="b5Hint" class="b5-hint">{{ b5Hint }}</div>
  </el-form>
</template>

<style scoped>
/* 数字输入 + % 后缀贴在一起 */
.strategy-note { margin-top: 8px; font-size: 13px; color: var(--el-text-color-secondary); line-height: 1.6 }
.strategy-note.warning { color: var(--el-color-warning) }
.se-num { display: inline-flex; align-items: center; gap: 4px }
.se-pct { font-size: 13px; color: var(--text-2) }
.b5-hint { padding-left: 140px; font-size: 12px; color: var(--el-color-warning); line-height: 1.6 }
</style>

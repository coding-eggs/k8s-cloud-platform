<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

/**
 * 键值集合展示（标签 / 注解 / nodeSelector 通用）：
 * 窄栏悬浮查看完整值，通栏直接换行。两种布局都支持原位展开。
 */
const props = withDefaults(defineProps<{
  title: string
  data?: Record<string, string> | null
  /** 选择器始终列出全部条件，悬浮查看完整值 */
  selector?: boolean
  /** 通栏详情在小屏上也直接换行 */
  wide?: boolean
  /** popover 弹出方向：左栏用 right，右栏用 left */
  placement?: 'right' | 'left'
}>(), {
  data: () => ({}),
  placement: 'right',
})

const container = ref<HTMLElement>()
const width = ref(0)
const wrap = computed(() => !props.selector && (props.wide || width.value >= 640))
let observer: ResizeObserver | undefined
onMounted(() => {
  if (props.selector || props.wide || !container.value) return
  observer = new ResizeObserver(([entry]) => {
    if (entry) width.value = entry.contentRect.width
  })
  observer.observe(container.value)
})
onBeforeUnmount(() => observer?.disconnect())

const entries = computed<[string, string][]>(() => Object.entries(props.data ?? {}))
const count = computed(() => entries.value.length)
const previewLimit = 3
const expanded = ref(false)
const collapsible = computed(() => !props.selector && count.value > previewLimit)
const visibleEntries = computed(() => collapsible.value && !expanded.value ? entries.value.slice(0, previewLimit) : entries.value)
watch(() => props.data, () => { expanded.value = false })
// 整组标签可能比视口还高，左右两侧都放不下时允许浮窗移入可视区域。
const popperOptions = {
  modifiers: [{ name: 'preventOverflow', options: { padding: 12, altAxis: true, tether: false } }],
}
</script>

<template>
  <span ref="container" class="kv-tags">
    <el-popover v-if="count" :placement="placement" width="min(640px, calc(100vw - 32px))"
      :disabled="wrap || expanded" :popper-options="popperOptions" trigger="hover" popper-class="kv-popper">
      <template #reference>
        <span class="tag-wrap" :class="{ expanded, wrap }">
          <span v-for="[key, val] in visibleEntries" :key="key" class="kv-tag">{{ key }}={{ val }}</span>
        </span>
      </template>
      <div v-if="!wrap && !expanded" class="kv-pop">
        <div class="kv-pop-title">{{ title }}（{{ count }}）</div>
        <div v-for="[key, val] in entries" :key="key" class="kv-pop-line">
          <code class="mono"><el-tag  type="warning" effect="plain">{{key}}</el-tag>: {{ val }}</code>
        </div>
      </div>
    </el-popover>
    <span v-else class="muted">—</span>
    <el-button v-if="collapsible" link type="primary" size="small" class="kv-toggle"
      :aria-expanded="expanded" @click.stop="expanded = !expanded">
      {{ expanded ? '收起' : '查看全部（' + count + '）' }}
    </el-button>
  </span>
</template>

<style scoped>
.kv-tags { display: block; width: 100%; min-width: 0; }
.kv-toggle { margin-top: 6px; }
.tag-wrap.expanded { width: 100%; max-height: min(340px, 50vh); overflow-y: auto; }
.wrap .kv-tag, .expanded .kv-tag { flex: none; white-space: pre-wrap; overflow-wrap: anywhere; }
/* 左对齐 + 每个标签独占一行（标签之间换行） */
.tag-wrap { display: flex; flex-direction: column; align-items: flex-start; gap: 4px; width: fit-content; max-width: 100%; }
/* 单个胶囊限宽（不超过列宽）+ 右侧省略号，长内容不撑破侧栏（完整值看悬浮 popover） */
.kv-tag {
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}
.mono { font-family: Consolas, 'JetBrains Mono', monospace; font-size: 12.5px; }
.muted { color: var(--text-3); }
</style>

<!-- popover 内容 teleport 到 body，scoped 匹配不到 → 用非 scoped 块 + 独有前缀 -->
<style>
.kv-popper .kv-pop { display: flex; flex-direction: column; gap: 6px; max-height: min(340px, 60vh); overflow: auto; }
.kv-popper .el-tag { max-width: 100%; height: auto; min-height: var(--el-tag-height); white-space: normal; line-height: 1.5; }
.kv-popper .kv-pop-title { font-size: 12px; font-weight: 700; color: var(--text-2); margin-bottom: 2px; }
.kv-popper .kv-pop-line { display: flex; align-items: baseline; gap: 6px; font-size: 12.5px; line-height: 1.5; }
.kv-popper .kv-pop-line .eq { color: var(--text-3); flex-shrink: 0; }
.kv-popper .kv-pop-line code {
  font-family: Consolas, 'JetBrains Mono', monospace;
  word-break: break-all;
  min-width: 0;
}
</style>

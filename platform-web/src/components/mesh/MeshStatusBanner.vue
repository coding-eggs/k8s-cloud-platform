<script setup lang="ts">
import { computed } from 'vue'
import { Refresh } from '@element-plus/icons-vue'

/**
 * 服务网格状态横幅（B6）：模块各页顶部一条，展示 istio / ambient / gateway-api 三项状态。
 *
 * <p><b>纯展示组件</b>：数据由调用方用 `useMeshStatus(clusterId)` 取好后经 props 传入 ——
 * 一个页面只该探测一次，横幅不是第二个数据源。
 *
 * <p>措辞口径：探测不到时不武断说"未安装"（未安装 / 未探测 / 集群断开三者在数据上不可区分），
 * 统一写「未探测到」，并把「刷新能力」按钮摆在旁边。
 */
const props = defineProps<{
  /** reason 来自不可用的依赖，warning 仅作提示。 */
  reason: string
  warning: string
  hasGatewayApi: boolean
  gatewayApiVersions: string[]
  hasIstio: boolean
  istioAmbient: boolean
  /** 是否已获取组件旗标 */
  ambientKnown: boolean
  /** 有没有任何来源的答案（false = 未探测） */
  probed: boolean
  /** 当前身份能否刷新能力（写操作，独占 platform:cluster:manage） */
  canRefresh: boolean
}>()

const emit = defineEmits<{ (e: 'refresh'): void }>()

/** 未能确认数据面时，不推断 Istio 的安装模式。 */
const istioText = computed(() => {
  if (!props.ambientKnown) return '未探测'
  if (!props.hasIstio) return '不可用'
  return props.istioAmbient ? 'ambient' : 'ambient 不可用'
})
const istioType = computed(() => {
  if (!props.ambientKnown || !props.hasIstio) return 'info'
  return props.istioAmbient && !props.warning ? 'success' : 'warning'
})

const gatewayText = computed(() => {
  if (!props.probed) return '未探测'
  if (!props.hasGatewayApi) return '未探测到'
  return props.gatewayApiVersions.length ? props.gatewayApiVersions.join(' / ') : '已安装'
})
const gatewayType = computed(() => {
  if (!props.probed) return 'info'
  return props.hasGatewayApi ? 'success' : 'danger'
})
</script>

<template>
  <div class="mesh-banner" :class="{ 'has-notice': reason || warning }" role="status">
    <span class="seg">
      <span class="label">Istio</span>
      <el-tag size="small" :type="istioType">{{ istioText }}</el-tag>
    </span>
    <span class="sep">·</span>
    <span class="seg">
      <span class="label">Gateway API</span>
      <el-tag size="small" :type="gatewayType">{{ gatewayText }}</el-tag>
    </span>
    <span v-if="reason" class="hint">{{ reason }}。已禁用依赖该能力的创建和编辑操作。</span>
    <span v-else-if="warning" class="hint">{{ warning }}</span>
    <span class="spacer" />
    <el-button v-if="canRefresh" size="small" :icon="Refresh" @click="emit('refresh')">刷新能力</el-button>
  </div>
</template>

<style scoped>
.mesh-banner {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  padding: 8px 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--panel);
  font-size: 13px;
  color: var(--text-2);
}
.mesh-banner.has-notice {
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}
.seg {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.label {
  color: var(--text-3);
}
.sep {
  color: var(--text-3);
  opacity: .6;
}
.hint {
  color: var(--text-3);
  overflow-wrap: anywhere;
}
.spacer {
  margin-left: auto;
}
</style>

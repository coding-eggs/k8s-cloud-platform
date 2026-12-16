<script setup lang="ts">
defineProps<{ disabled: boolean; problem?: string }>()
const prefix = defineModel<string>()
</script>

<template>
  <div>
    使用 Istio 组件配置的统一域名和证书，网关解密后通过 HTTP 转发到服务端口。
    <span v-if="!prefix?.trim() || prefix.trim() === '/'" class="all-paths">默认转发全部路径，敏感服务请另设访问控制。</span>
  </div>
  <details class="path">
    <summary>限制访问路径（可选）<code v-if="prefix?.trim() && prefix.trim() !== '/'">{{ prefix.trim() }}</code></summary>
    <el-input v-model="prefix" :disabled="disabled" clearable aria-label="路径前缀" placeholder="路径前缀，例如 /api/v1" />
    <div v-if="problem" class="error">{{ problem }}</div>
    <div v-else>仅转发匹配该前缀的请求，保留原路径。留空或填写 / 转发全部路径。敏感服务仍需单独配置访问控制。</div>
  </details>
</template>

<style scoped>
.all-paths { color: var(--el-color-warning); }
.path { margin-top: 6px; overflow-wrap: anywhere; }
summary { cursor: pointer; color: var(--el-color-primary); width: fit-content; max-width: 100%; }
.path .el-input { margin: 6px 0 4px; }
.error { color: var(--el-color-danger); }
</style>

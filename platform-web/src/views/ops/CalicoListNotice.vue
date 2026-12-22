<script setup lang="ts">
defineProps<{ notice: string; blocked: boolean; canRefresh: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
</script>

<template>
  <div v-if="notice" class="cap-banner" role="status">
    <span>{{ notice }}<template v-if="blocked">，创建和编辑已禁用。</template></span>
    <el-button v-if="canRefresh" size="small" @click="emit('refresh')">刷新能力</el-button>
  </div>
</template>

<style scoped>
.cap-banner {
  display: flex; align-items: center; gap: 12px; margin-bottom: 12px;
  padding: 10px 14px; border: 1px solid var(--el-color-warning-light-5); border-radius: 8px;
  background: var(--el-color-warning-light-9); color: var(--text-2); font-size: 13px;
  overflow-wrap: anywhere;
}
</style>

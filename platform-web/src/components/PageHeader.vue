<script setup lang="ts">
import { useRoute } from 'vue-router'

defineProps<{
  title: string
  description?: string
  icon?: string
}>()

const route = useRoute()
</script>

<template>
  <header class="page-header">
    <div class="ph-left">
      <div class="ph-heading">
        <el-icon aria-hidden="true"><component :is="icon || route.meta.icon || 'Document'" /></el-icon>
        <h1 class="ph-title">{{ title }}</h1>
        <slot name="status" />
      </div>
      <p v-if="description || $slots.description" class="ph-desc">
        <slot name="description">{{ description }}</slot>
      </p>
    </div>
    <div v-if="$slots.default" class="ph-actions">
      <slot />
    </div>
  </header>
</template>

<style scoped>
.page-header {
  display: flex;
  flex: none;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px 20px;
  margin-bottom: var(--section-gap);
  min-height: 38px;
}
.ph-left {
  min-width: 0;
  flex: 1 1 240px;
  overflow-wrap: anywhere;
}
.ph-heading {
  display: flex;
  align-items: center;
  gap: 10px;
}
.ph-heading > .el-icon {
  flex: none;
  color: var(--info);
  font-size: 21px;
}
.ph-title {
  margin: 0;
  font-size: 21px;
  line-height: 1.4;
  font-weight: 600;
  color: var(--text-1);
}
.ph-desc {
  margin: 5px 0 0;
  font-size: 13px;
  line-height: 20px;
  color: var(--muted);
}
.ph-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  max-width: 100%;
  gap: 8px 10px;
  --el-component-size: 36px;
}
.ph-actions:empty { display: none; }
.ph-actions :deep(> .el-button:not(.el-button--small, .is-link, .is-text)) { height: var(--el-component-size); }
.ph-actions :deep(> .el-button.is-circle:not(.el-button--small)) { width: var(--el-component-size); }
.ph-actions :deep(> .el-button + .el-button) { margin-left: 0; }
.ph-actions :deep(> .el-select .el-select__wrapper:not(.el-select__wrapper--small)) {
  min-height: var(--el-component-size);
}
@media (max-width: 640px) {
  .ph-title { font-size: 18px; }
  .ph-actions :deep(> *) { max-width: 100%; }
}
</style>

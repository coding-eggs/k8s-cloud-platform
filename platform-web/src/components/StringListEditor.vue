<script setup lang="ts">
/**
 * 字符串列表编辑器（启动命令 / 参数）：一项一个输入框，值原样保留 ——
 * 不 trim、不丢空项、不按换行拆分（`["sh","-c","a\nb"]` 里的 "a\nb" 是同一个参数）。
 * 只有用户改动某一项时才会产生新数组，没碰过的值保持逐字节不变。
 */
defineProps<{
  placeholder?: string
  disabled?: boolean
}>()

const model = defineModel<string[]>({ default: () => [] })

function add(): void {
  model.value = [...model.value, '']
}
function remove(i: number): void {
  model.value = model.value.filter((_, idx) => idx !== i)
}
function patch(i: number, v: string): void {
  model.value = model.value.map((x, idx) => (idx === i ? v : x))
}
</script>

<template>
  <div class="str-list">
    <div v-for="(item, i) in model" :key="i" class="str-list__row">
      <el-input
        :model-value="item"
        type="textarea"
        :autosize="{ minRows: 1, maxRows: 6 }"
        :placeholder="placeholder"
        :disabled="disabled"
        @update:model-value="(v: string) => patch(i, v)"
      />
      <span class="str-list__idx">{{ i + 1 }}</span>
      <el-button link type="danger" :disabled="disabled" @click="remove(i)">删除</el-button>
    </div>
    <div class="str-list__actions">
      <el-button :disabled="disabled" @click="add">+ 添加一项</el-button>
      <span class="str-list__hint">每项独立传入，回车换行。空格、逗号和换行均保留。</span>
    </div>
  </div>
</template>

<style scoped>
.str-list {
  width: 100%;
  min-width: 0;
}
.str-list__row {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-bottom: 8px;
}
.str-list__row :deep(.el-textarea) {
  flex: 1;
  min-width: 0;
}
.str-list__row :deep(.el-textarea__inner) {
  padding-left: 42px;
}
.str-list__idx {
  position: absolute;
  left: 0;
  top: 6px;
  width: 32px;
  border-right: 1px solid var(--el-border-color);
  line-height: 20px;
  text-align: center;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  pointer-events: none;
  user-select: none;
}
.str-list__row .el-button {
  min-height: 32px;
}
.str-list__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 10px;
}
.str-list__hint {
  line-height: 1.5;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>

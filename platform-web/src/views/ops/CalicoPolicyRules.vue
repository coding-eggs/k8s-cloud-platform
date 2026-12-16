<script setup lang="ts">
import { ArrowDown, ArrowUp, Delete, Plus } from '@element-plus/icons-vue'
import { protocols, ruleDraft, type RuleDraft } from '@/utils/calicoSecurity'

const props = defineProps<{ rules: RuleDraft[]; title: string }>()
const sides = [{ key: 'source', name: '来源' }, { key: 'destination', name: '目标' }] as const

function move(index: number, delta: number) {
  const [entry] = props.rules.splice(index, 1)
  if (entry) props.rules.splice(index + delta, 0, entry)
}
function additional(rule: RuleDraft) {
  return [rule.extra, rule.source.extra, rule.destination.extra].some(obj => Object.keys(obj).length > 0)
}
</script>

<template>
  <section>
    <div class="rule-head">
      <strong>{{ title }}规则（{{ rules.length }}）</strong>
      <el-button type="primary" link :icon="Plus" @click="rules.push(ruleDraft())">添加{{ title }}规则</el-button>
    </div>
    <div v-if="!rules.length" class="note">该方向没有规则。未匹配流量的处理依赖 Calico 模式、层级和其他策略。</div>
    <div v-for="(rule, i) in rules" :key="i" class="rule">
      <div class="controls">
        <span class="index">#{{ i + 1 }}</span>
        <span>动作</span>
        <el-select v-model="rule.action" placeholder="选择动作" style="width: 122px">
          <el-option v-for="a in ['Allow', 'Deny', 'Log', 'Pass']" :key="a" :value="a" />
        </el-select>
        <span>协议</span>
        <el-select v-model="rule.protocol" clearable value-on-clear="" placeholder="不限" style="width: 122px">
          <el-option v-for="p in protocols" :key="p" :value="p" />
        </el-select>
        <div class="actions">
          <el-button link :icon="ArrowUp" aria-label="上移规则" title="上移" :disabled="!i" @click="move(i, -1)" />
          <el-button link :icon="ArrowDown" aria-label="下移规则" title="下移" :disabled="i === rules.length-1" @click="move(i, 1)" />
          <el-button link type="danger" :icon="Delete" aria-label="删除规则" title="删除" @click="rules.splice(i, 1)" />
        </div>
      </div>
      <div v-for="side in sides" :key="side.key" class="matches">
        <span>{{ side.name }}</span>
        <el-input v-model="rule[side.key].nets" :aria-label="side.name + '网络'" placeholder="CIDR，多个用逗号分隔" />
        <el-input v-model="rule[side.key].selector" :aria-label="side.name + '选择器'" placeholder="端点选择器" />
        <el-input v-model="rule[side.key].ports" :aria-label="side.name + '端口'" placeholder="端口，如 80, 443, 8000:8010" />
      </div>
      <p v-if="additional(rule)" class="note">
        此规则还包含其他匹配条件或注解。未显示的字段将保留，请先核对资源 YAML。
      </p>
    </div>
  </section>
</template>

<style scoped>
section { margin: 16px 0; }
.rule-head, .controls, .matches { display: flex; align-items: center; gap: 12px; font-size: 13px; }
.rule-head { justify-content: space-between; }
.rule { border: 1px solid var(--border); border-radius: 8px; padding: 12px 16px; margin-top: 10px; }
.controls { flex-wrap: wrap; }
.controls .index, .matches span { flex: 0 0 38px; color: var(--text-2); }
.matches { margin-top: 10px; }
.matches .el-input { flex: 1; }
.actions { margin-left: auto; }
.note { font-size: 12px; line-height: 1.6; color: var(--text-3); margin-top: 8px; }
@media (max-width: 900px) {
  .matches { display: grid; grid-template-columns: 38px 1fr; }
  .matches span { grid-row: span 3; }
}
</style>

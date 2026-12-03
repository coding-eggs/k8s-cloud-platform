<script setup lang="ts">
import { computed } from 'vue'
import type { AppOverview, AppServiceState } from '@/types'
import { depStatus } from './dependencyUtil'
import { EXEC_STATUS } from './releaseUtil'

const props = defineProps<{ overview: AppOverview }>()
defineEmits<{
  timeline: [releaseNo: number]
  events: [service: string]
  dependency: [key: string]
}>()

const deployed = computed(() => props.overview.services.filter(s => s.state !== 'NOT_RELEASED'))
const ready = computed(() => deployed.value.filter(s => s.state === 'READY').length)
const managed = computed(() => props.overview.dependencies.filter(d => d.type !== 'EXTERNAL'))
const healthyDeps = computed(() => managed.value.filter(d => d.status === 'READY' && d.initStatus !== 'FAILED').length)
const external = computed(() => props.overview.dependencies.length - managed.value.length)
const execution = computed(() => props.overview.activeExecution ?? props.overview.lastExecution)
const stateLabels: Partial<Record<AppServiceState, string>> = {
  FAILED: '异常', MISSING: '线上缺失', UNKNOWN: '状态未知', PENDING: '启动中',
}
const servicesToCheck = computed(() => props.overview.status === 'OFFLINE' ? [] : deployed.value.filter(
  s => s.state !== 'READY' || (s.canary && s.canary.state !== 'READY') || s.ingress?.conflicted,
))
const depsToCheck = computed(() => managed.value.filter(d => d.status !== 'READY' || d.initStatus === 'FAILED'))
</script>

<template>
  <section class="panel app-health">
    <h3>应用概览</h3>
    <dl>
      <div>
        <dt>线上服务就绪</dt>
        <dd>{{ overview.status === 'OFFLINE' ? '已下线' : deployed.length ? ready + ' / ' + deployed.length : '尚未发布' }}</dd>
      </div>
      <div>
        <dt>中间件依赖就绪</dt>
        <dd>{{ managed.length ? healthyDeps + ' / ' + managed.length : '无中间件' }}</dd>
        <small v-if="external">{{ external }} 个外部连接未探测</small>
      </div>
      <div>
        <dt>待发布改动</dt>
        <dd>{{ overview.pendingKeys.length }} 项</dd>
      </div>
      <div>
        <dt>最近发布执行</dt>
        <dd v-if="execution"><el-button link type="primary" @click="$emit('timeline', execution.releaseNo)">
          #{{ execution.releaseNo }} · {{ EXEC_STATUS[execution.status]?.text ?? execution.status }}
        </el-button></dd>
        <dd v-else>暂无执行</dd>
      </div>
    </dl>
    <ul v-if="servicesToCheck.length || depsToCheck.length">
      <li v-for="s in servicesToCheck" :key="'svc-' + s.key">
        <el-button link type="primary" @click="$emit('events', s.key)">{{ s.key }} · 查看事件</el-button>
        <span>{{ s.podIssues?.[0] || (s.ingress?.conflicted ? '入口冲突' : stateLabels[s.state]) || '灰度版本未就绪' }}</span>
      </li>
      <li v-for="d in depsToCheck" :key="'dep-' + d.key">
        <el-button link type="primary" @click="$emit('dependency', d.key)">{{ d.key }} · 查看依赖</el-button>
        <span>{{ d.initStatus === 'FAILED' ? '依赖初始化失败' : depStatus(d).text }}</span>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.app-health { padding: 16px 20px; }
h3 { margin: 0; font-size: 15px; }
dl { display: grid; grid-template-columns: repeat(auto-fit, minmax(135px, 1fr)); gap: 16px; margin: 14px 0 0; }
dt, small { color: var(--el-text-color-secondary); font-size: 12px; }
dd { margin: 4px 0 0; font-weight: 600; font-size: 16px; }
ul { margin: 14px 0 0; padding: 10px 0 0; list-style: none; border-top: 1px solid var(--el-border-color-lighter); }
li { display: flex; flex-wrap: wrap; align-items: baseline; gap: 8px; font-size: 13px; overflow-wrap: anywhere; }
</style>

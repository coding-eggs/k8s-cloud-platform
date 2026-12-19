<script setup lang="ts">
import type { PodResourceClaim } from '@/types'

defineProps<{ claims: PodResourceClaim[]; nodeName?: string | null }>()
const states: Record<string, string> = {
  WAITING: '等待创建申领记录', PENDING: '等待分配设备', ALLOCATED: '已分配', NOT_RESERVED: '未分配给此 Pod',
  DELETING: '正在删除', ENDED: 'Pod 已结束，未找到申领记录', MISSING: '未找到申领记录',
  UNVERIFIED: '无法确认所属 Pod', FORBIDDEN: '无读取权限', UNKNOWN: '暂时无法读取分配结果',
}
const messages: Record<string, string> = {
  FORBIDDEN: '请联系管理员，为此命名空间的 RBAC 模板添加读取 ResourceClaim 的权限（get）。',
  UNVERIFIED: '无法确认这条申领记录属于当前 Pod，已隐藏设备信息。',
  NOT_RESERVED: '当前 Pod 不在这条申领记录的使用者列表中。请刷新或查看调度事件。',
  MISSING: '找不到此 Pod 引用的 ResourceClaim，可能已被清理。请刷新重试。',
  UNKNOWN: '无法获取完整的设备分配结果，请稍后刷新。',
}
function containers(claim: PodResourceClaim, request: string) {
  const names = claim.requests
    .filter(item => item.request === request || (item.request && request.startsWith(item.request + '/'))
      || (!item.request && item.count == null))
    .map(item => item.container)
  return [...new Set(names)].join('、') || '—'
}
</script>

<template>
  <section class="panel claims">
    <h3>设备申请与分配（ResourceClaim）</h3>
    <article v-for="(claim, index) in claims" :key="claim.name || index">
      <header>
        <el-tag size="small" :type="claim.state === 'ALLOCATED' ? 'success' : messages[claim.state] ? 'warning' : 'info'">
          {{ states[claim.state] ?? '未知' }}
        </el-tag>
        <code v-if="claim.name">{{ claim.name }}</code>
        <span v-if="nodeName" class="node">节点 {{ nodeName }}</span>
      </header>
      <div v-for="(item, i) in claim.requests" :key="i" class="request">
        <span>容器 {{ item.container }}</span>
        <span>{{ item.resource.replace(/^deviceclass\.resource\.kubernetes\.io\//, '') }}</span>
        <span v-if="item.count">× {{ item.count }}</span>
      </div>
      <p v-if="messages[claim.state]" class="hint">{{ messages[claim.state] }}</p>
      <el-table v-if="claim.devices.length" :data="claim.devices" size="small">
        <el-table-column label="容器" min-width="95">
          <template #default="{ row }">{{ containers(claim, row.request) }}</template>
        </el-table-column>
        <el-table-column label="设备名" prop="device" min-width="110" />
        <el-table-column label="设备池" prop="pool" min-width="130" />
        <el-table-column label="驱动" prop="driver" min-width="130" />
        <el-table-column label="设备请求名" prop="request" min-width="105" />
      </el-table>
    </article>
  </section>
</template>

<style scoped>
.claims { padding: 16px; flex: none; min-width: 0; }
h3 { margin: 0; font-size: 14px; color: var(--text-2); }
article { margin-top: 12px; overflow-wrap: anywhere; }
header, .request { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; font-size: 13px; }
.request, .node { color: var(--el-text-color-secondary); }
.request { margin: 8px 0; }
.hint { margin: 6px 0 0; font-size: 13px; color: var(--el-color-warning-dark-2); }
</style>

<script setup lang="ts">
import type { NodeResourceSlices } from '@/types'

defineProps<{ slices?: NodeResourceSlices | null }>()
const errors: Record<string, string> = {
  FORBIDDEN: '平台没有权限读取此集群的 ResourceSlice。',
  UNSUPPORTED: '当前集群未提供 resource.k8s.io/v1 ResourceSlice 接口。',
  INCOMPLETE: '未能获取全部设备切片，请刷新重试。',
}
const labels: Record<string, string> = {
  WHOLE: '纳入整卡目录', TAINTED: '受设备污点限制', INCOMPLETE: '等待其余切片', EXCLUDED: '未纳入整卡目录',
}
</script>

<template>
  <section class="slices">
    <h3>GPU 设备切片（ResourceSlice）</h3>
    <el-alert v-if="slices?.state !== 'READY'" type="warning" :closable="false"
              :title="errors[slices?.state ?? ''] ?? '暂时无法读取 ResourceSlice，请稍后刷新。'" />
    <el-empty v-else-if="!slices.items.length" description="当前节点尚未上报 NVIDIA 设备切片" />
    <template v-else>
      <p class="muted">在 Pod 详情中核对驱动、设备池和设备名，即可找到对应的 GPU。已上报的 GPU 可能正在使用中。</p>
      <article v-for="slice in slices.items" :key="slice.name" class="slice">
        <header>
          <strong>{{ slice.name }}</strong>
          <el-tag size="small" :type="slice.received === slice.expected ? 'success' : 'warning'">
            第 {{ slice.generation }} 代 · 已收到 {{ slice.received }} / {{ slice.expected }} 个切片
          </el-tag>
        </header>
        <div class="meta"><span>驱动 {{ slice.driver }}</span><span>设备池 {{ slice.pool }}</span></div>
        <el-table :data="slice.devices" row-key="name" empty-text="当前切片未上报设备">
          <el-table-column label="设备名" prop="name" min-width="120" />
          <el-table-column label="型号" min-width="185">
            <template #default="{ row }">{{ row.product || row.type || '未上报' }}</template>
          </el-table-column>
          <el-table-column label="驱动上报的显存" min-width="110">
            <template #default="{ row }">{{ row.memory ?? '未上报' }}</template>
          </el-table-column>
          <el-table-column label="设备 UUID" min-width="270">
            <template #default="{ row }"><code>{{ row.uuid || '未上报' }}</code></template>
          </el-table-column>
          <el-table-column label="整卡目录状态" min-width="138">
            <template #default="{ row }">
              <el-tag size="small" :type="row.state === 'WHOLE' ? 'success' : 'info'">{{ labels[row.state] ?? '未知' }}</el-tag>
            </template>
          </el-table-column>
        </el-table>
      </article>
    </template>
  </section>
</template>

<style scoped>
.slices { padding: 4px 0 16px; }
h3 { margin: 0 0 12px; font-size: 15px; }
.muted, .meta { font-size: 13px; color: var(--el-text-color-secondary); }
.slice { margin-top: 20px; }
header, .meta { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 16px; overflow-wrap: anywhere; }
.meta { margin: 6px 0 12px; }
code { overflow-wrap: anywhere; }
</style>

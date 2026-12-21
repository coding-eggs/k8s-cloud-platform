<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { clusterApi } from '@/api'
import type { K8sNode, LonghornCheck, LonghornPlan } from '@/types'

const props = defineProps<{
  clusterId: string
  loadNodes?: () => Promise<K8sNode[]>
  initial?: LonghornPlan | null
  locked: boolean
  imageSource: 'PLATFORM' | 'OFFICIAL'
}>()

const plan = ref<LonghornPlan>(props.initial
  ? { ...props.initial, nodes: [...props.initial.nodes] }
  : { nodes: [], diskPath: '/mnt/longhorn', replicas: 2, reservedPercentage: 10 })
const nodes = ref<K8sNode[]>([])
const loading = ref(false)
const checking = ref(false)
const results = ref<LonghornCheck[]>([])
const error = ref('')
const signature = computed(() => JSON.stringify([props.clusterId, plan.value, props.imageSource]))
watch(signature, () => { results.value = []; error.value = '' })

async function refreshNodes() {
  loading.value = true
  try {
    nodes.value = await props.loadNodes?.() ?? []
  } catch {
    ElMessage.error('读取节点列表失败，请重试')
  } finally {
    loading.value = false
  }
}
onMounted(refreshNodes)

function reason(node: K8sNode) {
  if (/wsl|microsoft/i.test(node.kernelVersion ?? '')) return 'WSL 不支持'
  if (node.unschedulable || node.status !== 'True') return '未就绪或已暂停调度'
  if (node.os && node.os !== 'linux') return '需要 Linux'
  return ''
}

function valid() {
  if (!plan.value.nodes.length || plan.value.replicas > plan.value.nodes.length) {
    ElMessage.warning('请选择节点，节点数不能少于副本数')
    return false
  }
  if (!/^\/(mnt|data|srv)(\/[a-zA-Z0-9][a-zA-Z0-9._-]*)+$/.test(plan.value.diskPath)) {
    ElMessage.warning('请填写 /mnt、/data 或 /srv 下的独立挂载点')
    return false
  }
  return true
}

async function inspect() {
  if (!valid() || checking.value) return
  const current = signature.value
  checking.value = true
  results.value = []
  error.value = ''
  try {
    const report = await clusterApi.longhornPreflight({
      clusterId: props.clusterId, plan: plan.value, imageSource: props.imageSource,
    })
    if (current === signature.value) results.value = report.results
  } catch (e) {
    if (current === signature.value) error.value = e instanceof Error ? e.message : '预检失败，请重试'
  } finally {
    checking.value = false
  }
}

function checkedPlan() {
  if (!valid()) return
  if (checking.value || error.value || results.value.some(r => !r.passed)) {
    ElMessage.warning(checking.value ? '请等待节点预检完成' : '请处理预检问题并重新检查节点')
    return
  }
  return { ...plan.value, nodes: [...plan.value.nodes] }
}
defineExpose({ checkedPlan })
</script>

<template>
  <section class="longhorn">
    <h4>Longhorn V1 · 节点与数据盘</h4>
    <p>新增存储类 <code>longhorn</code>，不会改动默认存储类。删除 PVC 后保留卷和数据，需管理员另行处理。</p>
    <el-form label-width="120px" label-position="left">
      <el-form-item label="部署节点" required>
        <div class="row">
          <el-select v-model="plan.nodes" multiple filterable placeholder="选择已准备数据盘的 Linux 节点"
                     :loading="loading" :disabled="checking" class="nodes">
            <el-option v-for="node in nodes" :key="node.name" :value="node.name"
              :label="[node.name, reason(node)].filter(Boolean).join(' · ')"
              :disabled="!!reason(node) || (locked && initial?.nodes.includes(node.name))" />
          </el-select>
          <el-button link type="primary" @click="refreshNodes">刷新节点</el-button>
        </div>
        <p>仅在所选节点运行 Longhorn 和 CSI。使用此存储类的工作负载请选用这些节点，节点标签为 <code>platform.coding/longhorn=true</code>。</p>
      </el-form-item>
      <el-form-item label="磁盘挂载点" required>
        <el-input v-model.trim="plan.diskPath" :disabled="locked || checking" maxlength="200" class="path" />
        <p>每台节点需在相同路径挂载独立的空盘，支持 ext4 和 XFS。平台不会格式化磁盘或创建目录。</p>
      </el-form-item>
      <el-form-item label="每卷副本数">
        <el-input-number v-model="plan.replicas" :min="1" :max="3" :precision="0" :disabled="locked || checking" />
        <span v-if="plan.replicas === 1" class="warn">单副本无法抵御节点故障</span>
        <span v-else>每个副本放在不同节点，至少需要 {{ plan.replicas }} 台。</span>
      </el-form-item>
      <el-form-item label="磁盘预留比例">
        <el-input-number v-model="plan.reservedPercentage" :min="0" :max="90" :precision="0" :disabled="locked || checking" />
        <span>%　预留空间不用于分配副本。磁盘可用空间不足 25% 时停止分配新副本。</span>
      </el-form-item>
      <p v-if="locked">可增加新节点。已有节点、挂载点、磁盘预留和副本数不可在此变更。</p>
      <el-form-item label="节点预检">
        <el-button :loading="checking" @click="inspect">检查所选节点</el-button>
        <p>使用临时 Pod 检查 iSCSI、挂载传播、数据盘和 NFS 客户端。安装或升级前自动复查，不会安装依赖软件。</p>
        <p v-if="error" class="error">{{ error }}</p>
        <div v-for="r in results" :key="r.node" class="result">
          <el-tag :type="r.passed ? 'success' : 'danger'">{{ r.passed ? '通过' : '未通过' }}</el-tag>
          <strong>{{ r.node }}</strong> {{ r.message }}
        </div>
      </el-form-item>
    </el-form>
  </section>
</template>

<style scoped>
.longhorn { margin-bottom: 20px; }
h4 { margin: 0 0 8px; }
p { width: 100%; color: var(--el-text-color-secondary); line-height: 1.6; margin: 6px 0 0; font-size: 13px; }
.longhorn > p { margin-bottom: 18px; }
.row, .result { display: flex; gap: 12px; align-items: center; width: 100%; }
.nodes { max-width: 650px; flex: 1; }
.path { max-width: 480px; }
.result { margin-top: 8px; overflow-wrap: anywhere; line-height: 1.6; white-space: pre-line; }
.el-input-number + span { margin-left: 12px; }
.warn { color: var(--el-color-warning); }
.error { color: var(--el-color-danger); }
</style>

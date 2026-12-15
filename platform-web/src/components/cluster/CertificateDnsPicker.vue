<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { applicationApi, serviceApi, workloadApi } from '@/api'
import type { CertificatePolicy, CertificateQuery } from '@/api/certificates'
import type { K8sService } from '@/types'
import { splitNames } from '@/utils/certificates'
import {
  namespaceServices, normalizeClusterDomain, serviceCertificateNames, serviceDnsOptions, servicesForApplication,
  servicesForWorkload, type CertificateNames, type DnsSource, type DnsWorkload,
} from '@/utils/certificateDns'

const props = defineProps<{
  query: CertificateQuery
  tenantId: string
  source: DnsSource
  policy?: CertificatePolicy | null
  existing: string
  newNames?: CertificateNames
}>()
const emit = defineEmits<{ close: []; add: [additions: string[], names?: CertificateNames] }>()
const title = { app: '应用', workload: '工作负载', service: 'Service' }[props.source]
type Target = { id: string; label: string; workload?: DnsWorkload }
const targets = shallowRef<Target[]>([])
const services = shallowRef<K8sService[]>([])
const targetId = ref('')
const service = ref('')
const domain = ref('cluster.local')
const picked = ref<string[]>([])
const loading = ref(false)
const failed = ref(false)
let current = true

const matches = computed(() => {
  const namespace = props.query.namespace
  if (props.source === 'service') return namespaceServices(services.value, namespace)
  const selected = targets.value.find(t => t.id === targetId.value)
  if (!selected) return []
  return selected.workload
    ? servicesForWorkload(services.value, namespace, selected.workload)
    : servicesForApplication(services.value, namespace, selected.id)
})
const names = computed(() => props.newNames && service.value
  ? serviceCertificateNames(service.value, props.newNames) : undefined)
const options = computed(() => serviceDnsOptions(service.value, props.query.namespace, domain.value, props.policy))
const existing = computed(() => new Set(splitNames(props.existing)))
const available = computed(() => options.value.filter(o => o.allowed && !existing.value.has(o.name)).map(o => o.name))
const additions = computed(() => available.value.filter(name => picked.value.includes(name)))
// 已经手填了该服务的授权域名时，仍可单独补齐空白的证书或 Secret 名称。
const canFillNamesOnly = computed(() => props.newNames && (!props.newNames.name || !props.newNames.secretName)
  && options.value.some(o => o.allowed && existing.value.has(o.name)))
const overLimit = computed(() => existing.value.size + additions.value.length > 100)
const noMatch = computed(() => props.source === 'service'
  ? '当前命名空间没有可选的 Service。'
  : props.source === 'app' ? '此应用没有已发布的 Service。请确认服务已发布并对外提供端口。'
    : '没有 Service 的选择器匹配此工作负载的 Pod 标签。可返回后直接选择 Service 或手动填写域名。')

watch(matches, list => { service.value = list.length === 1 ? list[0]!.name : '' })
watch(service, () => {
  const preferred = options.value.find(o => o.allowed)
  picked.value = preferred && !existing.value.has(preferred.name) ? [preferred.name] : []
})
watch(domain, () => { picked.value = additions.value })

// 仅点击选取入口时查询本次命名空间。工作负载只保留用于匹配的 Pod 标签。
async function load(): Promise<void> {
  if (loading.value) return
  loading.value = true
  failed.value = false
  const { clusterId, namespace } = props.query
  const tenantId = props.tenantId
  const ctx = { clusterId, namespace, tenantId }
  try {
    const [items, apps, workloads] = await Promise.all([
      serviceApi.list(ctx),
      props.source === 'app' ? applicationApi.list(clusterId, tenantId || undefined) : [],
      props.source === 'workload' ? workloadApi.list(ctx) : [],
    ])
    if (!current) return
    services.value = items ?? []
    const rows: Target[] = []
    for (const app of apps ?? []) {
      if (app.namespace !== namespace || app.clusterId !== clusterId || (tenantId && app.tenantId && tenantId !== app.tenantId)) continue
      const display = app.displayName || app.name
      rows.push({ id: app.id, label: display === app.slug ? display : display + ' · ' + app.slug })
    }
    for (const w of workloads ?? []) {
      if (w.namespace !== namespace) continue
      rows.push({ id: w.kind + '/' + w.name, label: w.name + ' · ' + w.kind,
        workload: { namespace, podTemplate: { labels: w.podTemplate?.labels } } })
    }
    targets.value = rows.sort((a, b) => a.label.localeCompare(b.label))
    targetId.value = rows.length === 1 ? rows[0]!.id : ''
  } catch {
    if (current) failed.value = true
  } finally {
    if (current) loading.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => { current = false })
</script>

<template>
  <el-dialog :model-value="true" append-to-body width="min(590px, 94vw)" top="12vh" :close-on-click-modal="false"
             :title="'从' + title + (newNames ? '填写证书' : '添加 DNS') + ' · ' + query.namespace" @close="emit('close')">
    <el-alert v-if="failed" type="warning" :closable="false" title="无法读取关联资源，请检查权限和集群连接。也可以返回手动填写 DNS。">
      <el-button link type="primary" @click="load">重新加载</el-button>
    </el-alert>
    <el-form v-else v-loading="loading" label-width="94px" @submit.prevent>
      <el-form-item v-if="source !== 'service'" :label="title">
        <el-select v-model="targetId" filterable :placeholder="'选择' + title" :no-data-text="'当前命名空间没有可选的' + title">
          <el-option v-for="item in targets" :key="item.id" :value="item.id" :label="item.label" />
        </el-select>
      </el-form-item>
      <el-form-item label="Service">
        <el-select v-model="service" filterable :disabled="!matches.length" placeholder="选择实际访问的 Service">
          <el-option v-for="s in matches" :key="s.name" :value="s.name"
                     :label="s.name + ' · ' + (s.clusterIp === 'None' ? 'Headless' : s.type)" />
        </el-select>
        <div v-if="!loading && !matches.length && (targetId || source === 'service')" class="hint">{{ noMatch }}</div>
      </el-form-item>
      <template v-if="service">
        <el-form-item v-if="names" label="填写预览">
          <div class="preview">
            <div>证书名称 <strong>{{ names.name }}</strong></div>
            <div>Secret 名称 <strong>{{ names.secretName }}</strong></div>
          </div>
        </el-form-item>
        <el-form-item label="集群域">
          <el-input v-model="domain" clearable placeholder="填写实际集群域，留空可省略完整域名" />
          <div v-if="domain && !normalizeClusterDomain(domain)" class="hint invalid">集群域无效，无法生成完整域名。</div>
          <div v-else class="hint">默认值为 cluster.local，请按实际集群配置核对。</div>
        </el-form-item>
        <el-form-item label="DNS 名称" class="names">
          <el-checkbox-group v-model="picked">
            <el-checkbox v-for="o in options" :key="o.name" :value="o.name"
                         :disabled="!o.allowed || existing.has(o.name)">
              {{ o.name }}<span v-if="!o.allowed" class="note">未授权</span><span v-else-if="existing.has(o.name)" class="note">已填写</span>
            </el-checkbox>
          </el-checkbox-group>
          <div v-if="overLimit" class="hint invalid">证书最多可以填写 100 个 DNS 名称。</div>
          <div v-else-if="options.every(o => !o.allowed)" class="hint invalid">当前签发策略未授权这些域名，请联系管理员。</div>
          <div v-else class="hint">仅勾选客户端实际使用的名称。添加后可继续选择其他服务。</div>
        </el-form-item>
      </template>
    </el-form>
    <template #footer>
      <el-button @click="emit('close')">取消</el-button>
      <el-button type="primary" :disabled="(!additions.length && !canFillNamesOnly) || overLimit || loading || failed"
                 @click="emit('add', additions, names)">{{ newNames ? '填入表单' : '添加所选 DNS' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.preview { width: 100%; padding: 8px 12px; border-radius: 6px; background: var(--el-fill-color-light); color: var(--text-2); line-height: 1.8; font-size: 13px; }
.preview div { display: grid; grid-template-columns: 88px minmax(0, 1fr); }
.preview strong { color: var(--el-text-color-primary); font-weight: 500; overflow-wrap: anywhere; }
.hint { width: 100%; margin-top: 5px; color: var(--text-3); font-size: 12px; line-height: 1.55; }
.invalid { color: var(--el-color-warning); }
.names { margin-bottom: 0; }
.names :deep(.el-checkbox-group) { width: 100%; display: grid; gap: 4px; }
.names :deep(.el-checkbox) { height: auto; margin: 0; padding: 4px 0; min-width: 0; white-space: normal; }
.names :deep(.el-checkbox__label) { line-height: 1.5; overflow-wrap: anywhere; }
.note { margin-left: 8px; font-size: 12px; color: var(--text-3); }
</style>

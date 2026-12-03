<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isAxiosError } from 'axios'
import { appPromotionApi, type PromotionOptions, type PromotionPreview, type PromotionSelection } from '@/api/appPromotion'
import { useResourceContext } from '@/stores/context'
import type { AppEnvRow, ApplicationView } from '@/types'
import { errMsg } from './releaseUtil'

const props = defineProps<{ appId: string; releaseNo: number; tenantId?: string; sourceApp?: ApplicationView | null }>()
const emit = defineEmits<{ closed: [] }>()
const visible = ref(true)
const options = ref<PromotionOptions | null>(null)
const loading = ref(false)
const loadError = ref('')
const targetId = ref('')
const selected = ref<string[]>([])
const bindings = ref<Record<string, AppEnvRow[]>>({})
const preview = ref<PromotionPreview | null>(null)
const verifiedSelection = ref('')
const checking = ref(false)
const submitting = ref(false)
const error = ref('')
const note = ref('')
const executionId = ref<number | null>(null)
const { clustersOfTenant } = useResourceContext()
const target = computed(() => options.value?.targets.find(t => t.appId === targetId.value))
const source = computed(() => ({ appId: props.appId, releaseNo: props.releaseNo, tenantId: props.tenantId }))
const selection = computed<PromotionSelection>(() => ({
  ...source.value, targetAppId: targetId.value, serviceKeys: selected.value, envBindings: bindings.value,
}))
const signature = computed(() => JSON.stringify(selection.value))
const checked = computed(() => !!preview.value && verifiedSelection.value === signature.value)
const canSubmit = computed(() => checked.value && !checking.value && !submitting.value
  && !!preview.value?.previewToken && !preview.value.problems.length)
const missing = computed(() => (preview.value?.services ?? []).flatMap(s => s.missingEnv.map(name => ({
  key: s.key, name, references: s.sourceReferences?.[name] ?? [],
}))))
const bindingProblems = computed(() => Object.entries(bindings.value).flatMap(([key, rows]) => rows.flatMap(row => {
  if (row.kind === 'REF' && !row.value?.includes('${')) return [key + ' / ' + row.name + ' 需要填写依赖引用，例如 ${db.host}']
  if (row.kind === 'SECRET' && (!row.secretName?.trim() || !row.secretKey?.trim())) return [key + ' / ' + row.name + ' 需要填写目标 Secret 的名称和键']
  return []
})))
let sequence = 0
onBeforeUnmount(() => { sequence++ })

function targetLabel(t: PromotionOptions['targets'][number]): string {
  const cluster = t.clusterName || clustersOfTenant.value.find(c => c.clusterId === t.clusterId)?.clusterName || t.clusterId
  const app = t.displayName && t.name !== t.displayName ? t.displayName + '（' + t.name + '）' : t.name
  return [cluster, t.namespace, app].join(' / ')
}

async function loadOptions(): Promise<void> {
  const request = ++sequence
  loading.value = true
  loadError.value = ''
  try {
    const result = await appPromotionApi.options(source.value)
    if (request === sequence) options.value = result
  } catch (e) {
    if (request === sequence) loadError.value = errMsg(e, '加载晋级选项失败')
  } finally {
    if (request === sequence) loading.value = false
  }
}
onMounted(loadOptions)

watch(targetId, () => { bindings.value = {} }, { flush: 'sync' })
watch([targetId, selected], () => {
  sequence++
  checking.value = false
  preview.value = null
  verifiedSelection.value = ''
  error.value = ''
  for (const key of Object.keys(bindings.value)) {
    if (!selected.value.includes(key)) delete bindings.value[key]
  }
}, { flush: 'sync' })

function binding(key: string, name: string): AppEnvRow | undefined {
  return bindings.value[key]?.find(row => row.name === name)
}
function bindKind(key: string, name: string, kind: AppEnvRow['kind']): void {
  const rows = (bindings.value[key] ?? []).filter(row => row.name !== name)
  const row = kind === 'SECRET' ? { name, kind, secretName: '', secretKey: '' } : { name, kind, value: '' }
  bindings.value[key] = [...rows, row]
}
function bindValue(key: string, name: string, field: 'value' | 'secretName' | 'secretKey', value: string): void {
  const row = binding(key, name)
  if (row) row[field] = value
}

async function preflight(): Promise<void> {
  if (!targetId.value || !selected.value.length || bindingProblems.value.length || checking.value || submitting.value) return
  const request = ++sequence
  const before = signature.value
  verifiedSelection.value = ''
  error.value = ''
  checking.value = true
  try {
    const result = await appPromotionApi.preview(selection.value)
    if (request !== sequence || before !== signature.value) return
    preview.value = result
    verifiedSelection.value = before
  } catch (e) {
    if (request === sequence) error.value = errMsg(e, '晋级预检失败')
  } finally {
    if (request === sequence) checking.value = false
  }
}

async function submit(): Promise<void> {
  const token = preview.value?.previewToken
  if (!canSubmit.value || !token) return
  submitting.value = true
  error.value = ''
  try {
    executionId.value = await appPromotionApi.create({ ...selection.value, previewToken: token, note: note.value.trim() || undefined })
  } catch (e) {
    // A lost HTTP response can be retried with the same token even after the target has advanced.
    if (isAxiosError(e) && (!e.response || e.response.status >= 500)) {
      error.value = errMsg(e) + '。提交结果待确认，可使用本次预检重试。'
    } else {
      verifiedSelection.value = ''
      error.value = errMsg(e, '提交晋级失败') + '。请重新预检。'
    }
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="'环境晋级 · 源发布 #' + releaseNo" width="min(820px, 95vw)"
    :close-on-click-modal="false" :close-on-press-escape="!submitting" :show-close="!submitting"
    destroy-on-close @closed="emit('closed')">
    <div v-if="executionId !== null && target" class="promotion__body" role="status">
      <el-alert type="success" :closable="false" show-icon title="晋级已提交" />
      <p>{{ targetLabel(target) }} 已创建执行 #{{ executionId }}。可在目标应用查看执行进度和发布日志。</p>
    </div>
    <div v-else v-loading="loading" class="promotion__body">
      <p class="promotion__source"><strong>来源</strong> {{ sourceApp ? [sourceApp.clusterName || sourceApp.clusterId, sourceApp.namespace, sourceApp.displayName || sourceApp.name].join(' / ') : appId }} · 发布 #{{ releaseNo }}</p>
      <template v-if="loadError">
        <el-alert type="error" :closable="false" show-icon :title="loadError" />
        <el-button @click="loadOptions">重试</el-button>
      </template>
      <el-form v-if="options" label-position="top" :disabled="submitting">
        <el-form-item label="目标应用">
          <el-select v-model="targetId" filterable placeholder="选择集群 / 命名空间 / 应用" no-data-text="同租户内没有已发布的其他应用">
            <el-option v-for="t in options.targets" :key="t.appId" :value="t.appId" :label="targetLabel(t)" />
          </el-select>
        </el-form-item>
        <el-form-item label="晋级服务">
          <div v-if="!options.services.length" class="promotion__muted">源快照没有服务。</div>
          <el-checkbox-group v-else v-model="selected" class="promotion__options">
            <div v-for="s in options.services" :key="s.key" class="promotion__service">
              <el-checkbox :value="s.key" :disabled="!s.digest">{{ s.key }}</el-checkbox>
              <code v-if="s.image">{{ s.image }}</code>
              <small v-if="s.digest && !s.image?.includes(s.digest)">摘要 {{ s.digest }}</small>
              <small v-if="s.runName">构建运行 {{ s.runName }}</small>
              <small v-if="!s.digest" class="promotion__warn">源快照缺少可验证的镜像摘要</small>
            </div>
          </el-checkbox-group>
        </el-form-item>
        <template v-if="preview">
          <h3>目标发布差异 <small>当前线上 #{{ preview.targetLiveReleaseNo }}</small></h3>
          <div v-for="s in preview.services" :key="s.key" class="promotion__diff">
            <strong>{{ s.key }}</strong>
            <el-tag v-if="s.draftPending" size="small" type="warning">有独立待发草稿</el-tag>
            <dl>
              <dt>当前镜像</dt><dd><code>{{ s.fromImage || '目标线上无此服务' }}</code></dd>
              <dt>晋级镜像</dt><dd><code>{{ s.toImage || '缺少镜像' }}</code></dd>
            </dl>
          </div>
          <p v-if="preview.pendingKeys?.length" class="promotion__muted">
            目标待发项（单独发布）：{{ preview.pendingKeys.map(key => key === '@app' ? '应用设置' : key).join('、') }}
          </p>
          <p v-else class="promotion__muted">保留目标线上配置。目标草稿中的变更需要单独发布。</p>
          <template v-if="missing.length">
            <h3>绑定目标环境变量</h3>
            <p class="promotion__muted">目标已登记依赖：{{ preview.dependencyKeys.join('、') || '无' }}。敏感值可使用 Secret 引用。</p>
            <div v-for="f in missing" :key="f.key + '/' + f.name" class="promotion__binding">
              <div>{{ f.key }} / <b>{{ f.name }}</b>
                <div v-if="f.references.length" class="promotion__muted">源引用 {{ f.references.join('、') }}</div>
              </div>
              <el-select :model-value="binding(f.key, f.name)?.kind" :aria-label="f.name + ' 绑定类型'" placeholder="选择绑定类型"
                @update:model-value="(v: AppEnvRow['kind']) => bindKind(f.key, f.name, v)">
                <el-option value="LITERAL" label="固定值" /><el-option value="REF" label="依赖引用" /><el-option value="SECRET" label="Secret 引用" />
              </el-select>
              <div v-if="binding(f.key, f.name)?.kind === 'SECRET'" class="promotion__inputs">
                <el-input :model-value="binding(f.key, f.name)?.secretName" :aria-label="f.name + ' Secret 名称'" placeholder="目标 Secret 名称"
                  @update:model-value="(v: string) => bindValue(f.key, f.name, 'secretName', v)" />
                <el-input :model-value="binding(f.key, f.name)?.secretKey" :aria-label="f.name + ' Secret 键'" placeholder="Secret 键"
                  @update:model-value="(v: string) => bindValue(f.key, f.name, 'secretKey', v)" />
              </div>
              <el-input v-else-if="binding(f.key, f.name)" :model-value="binding(f.key, f.name)?.value" :aria-label="f.name + ' 目标值'"
                :placeholder="binding(f.key, f.name)?.kind === 'REF' ? '例如 ${db.host}' : '目标环境的值'"
                @update:model-value="(v: string) => bindValue(f.key, f.name, 'value', v)" />
            </div>
          </template>
          <ul v-if="checked && preview.problems.length" class="promotion__problems" aria-label="晋级阻断原因">
            <li v-for="p in preview.problems" :key="p">{{ p }}</li>
          </ul>
          <ul v-if="bindingProblems.length" class="promotion__problems" aria-label="绑定校验">
            <li v-for="p in bindingProblems" :key="p">{{ p }}</li>
          </ul>
          <ul v-if="checked && preview.warnings.length" class="promotion__warn" aria-label="晋级提示">
            <li v-for="w in preview.warnings" :key="w">{{ w }}</li>
          </ul>
          <p v-if="!checked && !checking" class="promotion__warn">请重新预检并核对目标发布差异。</p>
          <el-form-item label="发布说明"><el-input v-model="note" maxlength="512" placeholder="选填" /></el-form-item>
        </template>
      </el-form>
      <el-alert v-if="error" type="error" show-icon :closable="false" :title="error" />
    </div>
    <template #footer>
      <el-button :disabled="submitting" @click="visible = false">{{ executionId === null ? '取消' : '关闭' }}</el-button>
      <template v-if="executionId === null">
        <el-button :disabled="!targetId || !selected.length || !!bindingProblems.length || submitting" :loading="checking" @click="preflight">{{ preview ? '重新预检' : '预检晋级' }}</el-button>
        <el-button type="primary" :disabled="!canSubmit" :loading="submitting" @click="submit">确认晋级</el-button>
      </template>
      <router-link v-else class="promotion__target-link" :to="{ name: 'application-detail', params: { id: targetId } }" @click="visible = false">
        查看目标应用
      </router-link>
    </template>
  </el-dialog>
</template>

<style scoped>
.promotion__body { min-height: 82px; }
.promotion__body h3 { margin: 20px 0 8px; font-size: 15px; }
.promotion__body h3 small, .promotion__muted, .promotion__service small { color: var(--el-text-color-secondary); font-size: 12px; }
.promotion__source { margin: 0 0 18px; overflow-wrap: anywhere; }
.promotion__source strong { margin-right: 8px; }
.promotion__options { width: 100%; }
.promotion__service, .promotion__diff { padding: 6px 0; border-bottom: 1px solid var(--el-border-color-lighter); }
.promotion__service { display: flex; align-items: center; flex-wrap: wrap; column-gap: 12px; line-height: 1.6; }
.promotion__service small, .promotion__body code { overflow-wrap: anywhere; }
.promotion__diff dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 4px 12px; margin: 6px 0; font-size: 13px; }
.promotion__diff dt { color: var(--el-text-color-secondary); }
.promotion__diff dd { margin: 0; }
.promotion__diff .el-tag { margin-left: 8px; }
.promotion__binding { display: grid; grid-template-columns: minmax(100px, 1fr) 125px minmax(180px, 2fr); gap: 8px; margin: 8px 0; align-items: center; }
.promotion__binding > div { overflow-wrap: anywhere; }
.promotion__inputs { display: flex; gap: 6px; }
.promotion__problems { color: var(--el-color-danger); }
.promotion__warn, .promotion__service .promotion__warn { color: var(--el-color-warning-dark-2); }
.promotion__target-link { margin-left: 12px; color: var(--el-color-primary); }
@media (max-width: 600px) { .promotion__binding { grid-template-columns: 1fr; } }
</style>

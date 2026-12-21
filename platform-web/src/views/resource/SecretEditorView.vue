<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown } from '@element-plus/icons-vue'
import { secretChanges, type SecretRow as KvRow } from '@/utils/secretEdit'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import { secretApi } from '@/api'
import { platformCertificateSecret } from '@/utils/certificates'
import type { K8sSecret } from '@/types'
import { useResourceContext } from '@/stores/context'
import PageHeader from '@/components/PageHeader.vue'
import EmptyState from '@/components/EmptyState.vue'
import LabelEditor from '@/components/workload/LabelEditor.vue'
import FieldHelp from '@/components/workload/FieldHelp.vue'

const route = useRoute()
const router = useRouter()
const { state, ready, currentTenant, currentCluster, load } = useResourceContext()

/** ?name= → 编辑回填；无 name → 创建 */
const editing = ref<string | null>(route.query.name as string | null)

const SECRET_TYPES = [
  'Opaque',
  'kubernetes.io/tls',
  'kubernetes.io/basic-auth',
  'kubernetes.io/dockerconfigjson',
]

/** 各 Secret 类型的用途与必需 key（选中后展示在类型下方） */
const SECRET_TYPE_DESC: Record<string, string> = {
  Opaque: '通用类型，无特殊语义，可存任意 key-value（配置、密码等）。默认类型。',
  'kubernetes.io/tls': 'TLS 证书。需 tls.crt 与 tls.key（可选 ca.crt），用于为 Pod / Ingress 挂载 TLS 证书。',
  'kubernetes.io/basic-auth': 'HTTP Basic 认证。需 username 与 password 两个 key。',
  'kubernetes.io/dockerconfigjson': '私有镜像仓库拉取凭证。需单个 key .dockerconfigjson，值为 docker config JSON（~/.docker/config.json 内容），配合 imagePullSecrets 使用。',
}

const perm = usePermission()
const originalKeys = ref<string[]>([])
const resourceVersion = ref('')
const withoutKeys = computed(() => !!editing.value && !perm.has(apiCodes.secretGet))
const contextKey = computed(() => JSON.stringify([state.tenantId, state.clusterId, state.namespace]))
let loadId = 0

function toggleReplace(row: KvRow) {
  row.keep = !row.keep
  row.value = ''
}
function newRows(): KvRow[] { return [{ key: '', value: '' }] }

const form = reactive({
  name: '',
  type: 'Opaque',
  labels: {} as Record<string, string>,
  rows: newRows() as KvRow[],
  immutable: false,
})

/**
 * 固定 key 的标准类型（apiserver 按类型校验 data 的 key，见 k8s core/v1 validation）：
 * required = 必配，Key 不可改不可删；optional = 可选，经「+ 添加键值对」从下拉里补。
 * 不在表里的类型（Opaque、service-account-token、bootstrap token、平台不支持的类型）保持自由输入。
 */
const SECRET_FIXED_KEYS: Record<string, { required: string[]; optional: string[] }> = {
  'kubernetes.io/tls': { required: ['tls.crt', 'tls.key'], optional: ['ca.crt'] },
  'kubernetes.io/basic-auth': { required: ['username', 'password'], optional: [] },
  'kubernetes.io/dockerconfigjson': { required: ['.dockerconfigjson'], optional: [] },
}

/** 当前类型的固定 key 规格；null = 自由输入 */
const fixedSpec = computed(() => SECRET_FIXED_KEYS[form.type] ?? null)
/** 固定类型下 Key 列只读：新增 key 只能从 optional 里选，杜绝手敲出 apiserver 不认的 key */
const keyLocked = computed(() => !!fixedSpec.value && !withoutKeys.value)
/** 还没被占用的可选 key */
const addableKeys = computed(() => {
  const spec = fixedSpec.value
  if (!spec) return []
  const used = new Set(form.rows.map((r) => r.key.trim()))
  return spec.optional.filter((k) => !used.has(k))
})

/**
 * 回填期间为 true：此时 form.type 从 'Opaque' 变成对象真实类型，会触发下面的 watch，
 * 但线上的行本来就该原样呈现（包括该类型以外的 key），不该被规格重排或修剪。
 */
const hydrating = ref(false)

/**
 * 切类型时按目标类型整理行：
 * - 切到固定类型：只保留 ①该类型必需 key（值按 key 带过来）②当前行里属于该类型 optional 的
 *   （如 tls 的 ca.crt）。上一种类型留下的行一律丢掉 —— 否则 basic-auth → tls 会剩下四行。
 * - 切到自由类型（Opaque 等）：行原样保留（改 key 名要用），但把「key 有、value 空」的空壳行清掉 ——
 *   那是上一种类型铺出来的（basic-auth 的 username/password），留着等于凭空塞两个空 key 进对象。
 * 回填不走这里（见 hydrating）：线上多出来的 key 由「不重建」本身保住，不需要靠留底。
 */
watch(() => form.type, (t) => {
  if (hydrating.value) return
  const spec = SECRET_FIXED_KEYS[t]
  if (!spec) {
    const kept = form.rows.filter((r) => r.key.trim() && r.value !== '')
    form.rows = kept.length ? kept : newRows()
    return
  }
  const values = new Map(form.rows.map((r) => [r.key.trim(), r.value]))
  const rows: KvRow[] = spec.required.map((k) => ({ key: k, value: values.get(k) ?? '' }))
  for (const r of form.rows) {
    const k = r.key.trim()
    if (!k || spec.required.includes(k) || rows.some((x) => x.key === k)) continue
    if (!spec.optional.includes(k)) continue
    rows.push({ key: k, value: r.value })
  }
  form.rows = rows
})

function addFixedRow(key: string): void {
  form.rows.push({ key, value: '' })
}

/** 必需 key 不可删；自由类型至少留一行 */
function canDeleteRow(row: KvRow): boolean {
  const spec = fixedSpec.value
  if (spec) return !spec.required.includes(row.key.trim())
  return !!editing.value || form.rows.length > 1
}

// ---------- 值：从本地文件导入（证书/私钥整段粘贴的替代） ----------
const fileInputRef = ref<HTMLInputElement | null>(null)
const pendingRowIdx = ref(-1)

function pickFile(idx: number): void {
  pendingRowIdx.value = idx
  const el = fileInputRef.value
  if (!el) return
  el.value = '' // 清空才能连续选同一个文件
  el.click()
}

/**
 * 这个值是不是 docker config JSON（`.dockerconfigjson`）。
 *
 * <p>为什么只认这个 key：docker config 是**压缩成一行的长 JSON**，不格式化基本没法看；
 * 而其它 key（证书、私钥、普通配置）格式化成 JSON 要么没意义、要么直接失败。
 */
function isJsonRow(row: KvRow): boolean {
  return row.key.trim() === '.dockerconfigjson'
}

/**
 * 把 JSON 值按 2 空格缩进排开，方便查看/核对 auths 里有哪些 host。
 *
 * <p>⚠️ 这只改**空白**，JSON 语义一个字都不变 —— 保存后 Secret 的内容与原值等价。
 * 解析失败就原样不动并提示，绝不吞掉用户粘贴的东西。
 */
function formatJsonRow(idx: number): void {
  const row = form.rows[idx]
  if (!row) return
  const raw = row.value.trim()
  if (!raw) return
  try {
    row.value = JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    ElMessage.error('这段内容不是合法的 JSON，无法格式化（原值未改动）')
  }
}

function readAsText(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result ?? ''))
    reader.onerror = () => reject(reader.error)
    reader.readAsText(file)
  })
}

async function onFileChosen(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  const idx = pendingRowIdx.value
  pendingRowIdx.value = -1
  if (!file || idx < 0) return
  const row = form.rows[idx]
  if (!row) return
  try {
    const text = await readAsText(file)
    if (row.keep || form.rows[idx] !== row) return
    row.value = text
    // 空 Key 用文件名兜底：TLS 的 key 本来就叫 tls.crt / tls.key
    if (!row.key.trim()) row.key = file.name
    ElMessage.success(`已导入「${file.name}」`)
  } catch {
    ElMessage.error(`读取文件「${file.name}」失败`)
  }
}

// ---------- 编辑回填 ----------
const detailState = ref<'idle' | 'loading' | 'loaded' | 'managed' | 'error'>('idle')

async function loadDetail(): Promise<void> {
  if (!editing.value || !ready.value) return
  const id = ++loadId
  detailState.value = 'loading'
  hydrating.value = true
  try {
    const ctx = { tenantId: state.tenantId!, clusterId: state.clusterId!, namespace: state.namespace! }
    const d = withoutKeys.value
      ? (await secretApi.list(ctx)).find(row => row.name === editing.value)
      : await secretApi.get(editing.value, ctx)
    if (id !== loadId) return
    if (!d || !d.resourceVersion) throw new Error('Secret 版本不可用')
    if (platformCertificateSecret(d) || d.purpose === 'BLOCKED' || d.purpose === 'DEPENDENCY' || d.name === 'platform-registry-pull') {
      detailState.value = 'managed'
      hydrating.value = false
      return
    }
    form.name = d.name
    form.type = d.type || 'Opaque'
    form.labels = { ...(d.labels ?? {}) }
    resourceVersion.value = d.resourceVersion
    originalKeys.value = d.keys ?? []
    form.rows = withoutKeys.value ? newRows() : originalKeys.value.map(key => ({ key, value: '', existing: true, keep: true }))
    form.immutable = d.immutable === true
    originalImmutable.value = d.immutable === true
    // 等 watch(flush: pre) 这一轮跑完再放开，回填才算真正结束
    await nextTick()
    if (id !== loadId) return
    hydrating.value = false
    detailState.value = 'loaded'
  } catch {
    if (id !== loadId) return
    hydrating.value = false
    detailState.value = 'error'
  }
}

onMounted(() => {
  void load()
  if (editing.value && ready.value) void loadDetail()
})
// 上下文晚于挂载才选齐（未持久化上次选择）时补拉详情
watch([ready, contextKey], () => {
  loadId++
  form.rows = newRows()
  detailState.value = 'idle'
  if (ready.value && editing.value) void loadDetail()
})

const formVisible = computed(() => !editing.value || detailState.value === 'loaded')

/** 载入时该 Secret 是否已不可变（持久化值）。据此锁定：已 immutable → data 只读、开关不可再关（K8s 单向闩）；未 immutable → 可自由切换 */
const originalImmutable = ref(false)
const dataLocked = computed(() => !!editing.value && originalImmutable.value)

/** 非平台支持的 Secret 类型（type 不在 SECRET_TYPES 内，如 helm.sh/release.v1）：整体只读、禁止编辑保存 */
const readOnly = computed(() => !!editing.value && !SECRET_TYPES.includes(form.type))

/** 类型下拉选项：标准类型 + 当前实际类型（非标准类型也需可见，即使只读也要能显示出来） */
const typeOptions = computed(() =>
  SECRET_TYPES.includes(form.type) ? SECRET_TYPES : [...SECRET_TYPES, form.type],
)

// ---------- 提交：本地校验 → 组装 body（保留原值的键不提交） ----------
const RFC1123_RE = /^[a-z0-9]([-a-z0-9]*[a-z0-9])?$/
const saving = ref(false)

async function submit(): Promise<void> {
  if (!ready.value || saving.value || readOnly.value) return
  const name = form.name.trim()
  if (!name) { ElMessage.warning('请输入名称'); return }
  if (!editing.value && !RFC1123_RE.test(name)) { ElMessage.warning('名称需符合 RFC1123：小写字母/数字/-，且以字母或数字开头结尾'); return }

  let changes
  try {
    changes = secretChanges(form.rows, originalKeys.value, fixedSpec.value?.required ?? [], withoutKeys.value)
  } catch (error) {
    ElMessage.warning((error as Error).message)
    return
  }

  saving.value = true
  try {
    const ctx2 = { tenantId: state.tenantId!, clusterId: state.clusterId! }
    const body: K8sSecret = { name, namespace: state.namespace!, type: form.type, labels: form.labels, data: changes.data, immutable: form.immutable }
    if (editing.value) {
      body.resourceVersion = resourceVersion.value
      body.removedKeys = changes.removedKeys
      await secretApi.update(editing.value, ctx2, body)
      ElMessage.success('保存成功')
    } else {
      await secretApi.create(ctx2, body)
      ElMessage.success('创建成功')
    }
    router.push('/resources/secrets')
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

function goBack(): void { router.push('/resources/secrets') }

const pageTitle = computed(() => (editing.value ? '编辑 Secret' : '创建 Secret'))
const contextDesc = computed(() => {
  if (!ready.value) return '请在顶栏选择租户 / 集群 / 命名空间'
  return `${currentTenant.value?.name ?? ''} · ${currentCluster.value?.clusterName ?? ''} / ${state.namespace}`
})
</script>

<template>
  <div class="res-editor">
    <PageHeader :title="pageTitle" :description="contextDesc">
      <el-button @click="goBack">返回</el-button>
    </PageHeader>

    <EmptyState v-if="!ready" title="尚未选择上下文" description="请在顶栏依次选择租户、集群、命名空间后，再创建或编辑 Secret。" />

    <template v-else>
      <div v-if="formVisible" class="editor-body">
        <el-alert
          v-if="readOnly"
          type="warning"
          :closable="false"
          show-icon
          :title="`此 Secret 类型（${form.type}）不受本平台支持，已设为只读`"
          description="该类型不是平台提供的标准 Secret 类型（常见于 Helm release 等由控制器管理的资源）。为避免误改，禁止在此编辑；请改用 kubectl / Helm 等原生工具管理。"
        />
        <el-card shadow="never" class="sec-card">
          <template #header><span class="sec-title">{{ editing ? `Secret · ${form.name}` : '基础信息' }}</span></template>
          <el-form label-width="120px" label-position="left">
            <el-form-item label="名称" required>
              <template #label>名称 <FieldHelp tip="K8s 资源名创建后不可修改；命名空间 = 当前上下文" /></template>
              <el-input v-model="form.name" :disabled="!!editing" placeholder="小写字母/数字/-，例如 db-credentials" style="width: 360px" />
            </el-form-item>
            <el-form-item>
              <template #label>类型 <FieldHelp tip="不同类型对 data 的 key 有约定，选中后下方显示该类型的用途与必需 key" /></template>
              <el-select v-model="form.type" style="width: 360px" :disabled="readOnly || !!editing">
                <el-option v-for="t in typeOptions" :key="t" :label="t" :value="t" />
              </el-select>
              <div class="form-tip">{{ SECRET_TYPE_DESC[form.type] }}</div>
              <div v-if="keyLocked" class="form-tip">该类型的 Key 已固定，无需手填；可选 key 通过「+ 添加键值对」补。</div>
            </el-form-item>
            <el-form-item label="标签">
              <LabelEditor v-model="form.labels" :disabled="readOnly" class="sub-editor" style="max-width: 520px" />
            </el-form-item>
            <el-form-item>
              <template #label>immutable <FieldHelp tip="开启后 data 不可再修改（仅可改标签等 metadata）；一旦为 true 无法改回 false。编辑已开启 immutable 的 Secret 时，下方数据区将被锁定。" /></template>
              <el-switch v-model="form.immutable" :disabled="dataLocked || readOnly" />
            </el-form-item>
            <el-form-item label="data">
              <div class="kv-editor">
                <div v-if="editing" class="form-tip">{{ withoutKeys ? '没有查看键名的权限，请填写要新增或替换的键和新值。未提交的键保持不变。' : '已有值不会回显。只有点击替换或删除并保存后，原值才会改变。' }}</div>
                <div v-for="(row, idx) in form.rows" :key="idx" class="kv-row">
                  <div class="kv-row-head">
                    <el-input
                      v-model="row.key"
                      placeholder="Key（如 username）"
                      class="kv-key"
                      :disabled="dataLocked || readOnly || keyLocked || row.existing"
                    />
                    <div class="kv-actions">
                      <el-button v-if="row.existing && !dataLocked && !readOnly" link type="primary" @click="toggleReplace(row)">
                        {{ row.keep ? '替换' : '取消替换' }}
                      </el-button>
                      <el-button v-if="!row.keep && isJsonRow(row)" link type="primary"
                                 :disabled="dataLocked || readOnly || !row.value.trim()"
                                 @click="formatJsonRow(idx)">格式化 JSON</el-button>
                      <el-button v-if="!row.keep" link type="primary" :disabled="dataLocked || readOnly" @click="pickFile(idx)">导入文件</el-button>
                      <el-button link type="danger" :disabled="(dataLocked || readOnly) || !canDeleteRow(row)" @click="form.rows.splice(idx, 1)">删除</el-button>
                    </div>
                  </div>
                  <span v-if="row.keep" class="form-tip">保留原值</span>
                  <el-input v-else
                    v-model="row.value"
                    type="textarea"
                    :autosize="{ minRows: 1, maxRows: 10 }"
                    spellcheck="false"
                    class="kv-value"
                    placeholder="输入新值，或通过「导入文件」填写"
                    :disabled="dataLocked || readOnly"
                  />
                </div>
                <input
                  ref="fileInputRef"
                  type="file"
                  hidden
                  accept=".crt,.cer,.pem,.key,.json,.txt,.yaml,.yml,text/*,application/json"
                  @change="onFileChosen"
                />
                <el-dropdown
                  v-if="keyLocked && addableKeys.length"
                  trigger="click"
                  :disabled="dataLocked || readOnly"
                  @command="addFixedRow"
                >
                  <el-button plain :disabled="dataLocked || readOnly">
                    + 添加键值对<el-icon class="el-icon--right"><ArrowDown /></el-icon>
                  </el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-for="k in addableKeys" :key="k" :command="k">{{ k }}</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <el-button v-else-if="!keyLocked" class="add-row-btn" plain :disabled="dataLocked || readOnly" @click="form.rows.push({ key: '', value: '' })">+ 添加键值对</el-button>
              </div>
            </el-form-item>
          </el-form>
        </el-card>

        <div class="form-actions">
          <el-button @click="goBack">取消 / 返回</el-button>
          <el-button type="primary" :loading="saving" :disabled="readOnly" @click="submit">{{ editing ? '保存' : '创建' }}</el-button>
        </div>
      </div>

      <EmptyState v-else-if="detailState === 'managed'" title="此 Secret 受保护" description="请通过对应的证书、镜像仓库或中间件管理入口维护。" />
      <EmptyState v-else-if="detailState === 'error'" title="加载 Secret 失败" description="请返回列表重试；若该资源已被删除，刷新列表即可。">
        <el-button type="primary" @click="goBack">返回列表</el-button>
      </EmptyState>

      <div v-else class="loading-tip">加载中…</div>
    </template>
  </div>
</template>

<style scoped>
.editor-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.sec-card :deep(.el-card__header) {
  padding: 10px 16px;
}
.sec-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-1);
}
.form-tip {
  width: 100%;
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.5;
}
.sub-editor {
  width: 100%;
}
.kv-editor {
  width: 100%;
}
.kv-row {
  margin-bottom: 10px;
  padding: 8px;
  border: 1px solid var(--border);
  border-radius: 6px;
}
.kv-row-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}
.kv-key {
  width: 260px;
  flex-shrink: 0;
}
/* 长值（证书/私钥/JSON）按原样换行编辑，等宽字体与详情抽屉的 .kv-value 保持一致 */
.kv-value :deep(.el-textarea__inner) {
  font-family: Consolas, 'JetBrains Mono', monospace;
  font-size: 12.5px;
  line-height: 1.5;
}
.kv-actions {
  display: flex;
  flex-shrink: 0;
  gap: 4px;
  margin-left: auto;
}
.add-row-btn {
  width: auto;
}
.form-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 4px 0 16px;
}
.loading-tip {
  padding: 48px;
  text-align: center;
  font-size: 13px;
  color: var(--text-3);
}
</style>

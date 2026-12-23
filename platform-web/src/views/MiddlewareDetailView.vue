<script setup lang="ts">
import PageHeader from '@/components/PageHeader.vue'
/**
 * 中间件实例详情（参考工作负载详情页：概览 / 资源对象 / YAML / 操作记录）。
 *
 * <p>数据来自 `/middleware/instance/detail`（台账 + 规格 + 连接方式 + 集群实时对象）与
 * `/middleware/instance/operations`。编辑只做「副本数 + 资源 + 显示名」——形态与存储不可改，
 * 与后端 scale 的语义一致（Nacos 走 chart，只能改显示名）。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { middlewareApi } from '@/api'
import YamlBlock from '@/components/YamlBlock.vue'
import MiddlewareMetricsPanel from '@/components/middleware/MiddlewareMetricsPanel.vue'
import MiddlewareExposePanel from '@/components/middleware/MiddlewareExposePanel.vue'
import { kibanaChange, kibanaStatus } from '@/components/middleware/kibana'
import { supportsUserManagement } from '@/components/middleware/users'
import { useMiddlewareTenant } from '@/components/middleware/middlewareTenant'
import { useClusterComponents } from '@/composables/useClusterComponents'
import { useResourceContext } from '@/stores/context'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import type { EsIndexDetail, EsIndexSummary, MiddlewareInstanceDetail, MiddlewareOperation, MiddlewareUser, MiddlewareUserCredential } from '@/types'

const route = useRoute()
const router = useRouter()
const ctx = useResourceContext()
// 租户作用域直接取顶栏（资源上下文）：详情/指标/代操作的身份都跟着它
const { tenantId, ensure: ensureTenant } = useMiddlewareTenant()
const instanceId = computed(() => String(route.params.id))

const detail = ref<MiddlewareInstanceDetail | null>(null)
const operations = ref<MiddlewareOperation[]>([])
const loading = ref(false)
const tab = ref('overview')

const instance = computed(() => detail.value?.instance ?? null)
const live = computed(() => detail.value?.live ?? null)
const connection = computed(() => detail.value?.connection ?? null)
const yamlText = computed(() => live.value?.yaml ?? '')

const STATUS_TAG: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  CREATING: { label: '创建中', type: 'warning' },
  READY: { label: '运行中', type: 'success' },
  DEGRADED: { label: '降级', type: 'warning' },
  FAILED: { label: '失败', type: 'danger' },
  DELETING: { label: '删除中', type: 'info' },
}

const OP_STATUS: Record<string, { label: string; type: 'success' | 'warning' | 'danger' | 'info' }> = {
  PENDING: { label: '排队中', type: 'info' },
  RUNNING: { label: '执行中', type: 'warning' },
  SUCCESS: { label: '成功', type: 'success' },
  FAILED: { label: '失败', type: 'danger' },
  UNKNOWN: { label: '未知', type: 'info' },
}

const OP_ACTION: Record<string, string> = { CREATE: '创建', SCALE: '扩容', DELETE: '删除', UPGRADE: '升级' }

/** Nacos 走 chart，没有 scale；单节点/单实例形态副本数固定 */
const fixedReplicas = computed(() => {
  const mode = instance.value?.mode ?? ''
  return mode === 'STANDALONE' || mode === 'SINGLE' ? 1 : null
})
const canScale = computed(() => instance.value?.code !== 'nacos')

/** 只有 Milvus 且创建时开了鉴权才有 root 口令可改 */
const canChangePassword = computed(() =>
  instance.value?.code === 'milvus' && detail.value?.spec?.authEnabled === true)

/**
 * 改 root 口令：留空 = 平台生成。
 *
 * <p>旧口令不用用户提供 —— 后端从 Secret 里读；改完 Secret 会同步更新（Milvus 只在首次初始化时
 * 读 defaultRootPassword，改配置/重启都不会改密码）。
 */
async function changePassword(): Promise<void> {
  const inst = instance.value
  if (!inst) return
  let input = ''
  try {
    const { value } = await ElMessageBox.prompt(
      `新口令（8~72 位）。留空 = 平台生成 32 位随机口令，之后到 Secret ${inst.name}-milvus-auth 的 password 键取。`,
      '改 root 口令',
      {
        confirmButtonText: '确定',
        cancelButtonText: '取消',
        inputType: 'password',
        inputPlaceholder: '留空 = 平台生成',
        inputValidator: (v: string) => !v || (v.length >= 8 && v.length <= 72) || '长度需在 8~72 位之间',
      },
    )
    input = (value ?? '').trim()
  } catch {
    return   // 用户取消
  }
  try {
    await middlewareApi.changePassword({ instanceId: inst.id, newPassword: input || undefined, tenantId: tenantId.value })
    ElMessage.success(input
      ? '口令已更新（Milvus 与 Secret 已同步）'
      : `已改用平台生成的口令：到 Secret ${inst.name}-milvus-auth 的 password 键取`)
    await load()
  } catch {
    /* 拦截器已提示 */
  }
}

/** 监控图的百分比上限：CPU 核数 / 内存字节（spec 里是 K8s quantity 字符串） */
const cpuLimitNum = computed(() => parseCpu(detail.value?.spec?.cpuLimit))
const memoryLimitBytes = computed(() => {
  const m = parseMemory(detail.value?.spec?.memoryLimit)
  return m.value == null ? null : m.value * (m.unit === 'Gi' ? 1024 ** 3 : 1024 ** 2)
})

// ---------------- 用户管理 ----------------
const users = ref<MiddlewareUser[]>([])
const usersLoading = ref(false)
const userRoles = ref<string[]>([])
const userSaving = ref(false)
const userDialog = reactive({ visible: false, mode: 'create' as 'create' | 'password',
  username: '', password: '', role: '' })
/** 一次性明文：只存在这个 reactive 里，关掉就清空，不进 store */
const credential = reactive({ visible: false, username: '', password: '', secretName: '', secretKey: '' })

const showUsers = computed(() => supportsUserManagement(instance.value?.code, detail.value?.spec?.authEnabled))

// ---------------- 索引（Elasticsearch） ----------------
/**
 * 索引不是 K8s 对象，集群里列不出来 —— 由后端到 ES 里现查（`_cat/indices`）。
 * 平台只提供浏览 + 删除整个索引；改结构 / 改数据属于用户自己的运维动作。
 */
const showIndices = computed(() => instance.value?.code === 'elasticsearch')
/** 删索引 = 删数据：只给持中间件写权限的人（租户成员只读，按钮不出现；后端同样拒） */
const perm = usePermission()
const canDeleteIndex = computed(() => perm.has(apiCodes.middlewareWrite))

const esIndices = ref<EsIndexSummary[]>([])
const esLoading = ref(false)
const esError = ref('')
const esKeyword = ref('')
/** 默认隐藏 `.` 开头的系统索引：那是 ES / Kibana 自己的账本，不是用户建的 */
const hideSystemIndices = ref(true)

const visibleIndices = computed(() => {
  const kw = esKeyword.value.trim().toLowerCase()
  return esIndices.value.filter((row) => {
    if (hideSystemIndices.value && row.name.startsWith('.')) return false
    return !kw || row.name.toLowerCase().includes(kw)
  })
})
const hiddenSystemCount = computed(() =>
  hideSystemIndices.value ? esIndices.value.filter((row) => row.name.startsWith('.')).length : 0)

/** 健康色：ES 的 red 是「有主分片没分配」，不是「实例挂了」—— 列表里按索引逐行看 */
const ES_HEALTH_TAG: Record<string, 'success' | 'warning' | 'danger'> = {
  green: 'success',
  yellow: 'warning',
  red: 'danger',
}

const esDetail = reactive({
  visible: false,
  name: '',
  loading: false,
  error: '',
  detail: null as EsIndexDetail | null,
})
const esDetailTab = ref<'mapping' | 'settings' | 'aliases'>('mapping')

async function loadIndices(): Promise<void> {
  const inst = instance.value
  if (!inst) return
  esLoading.value = true
  esError.value = ''
  try {
    esIndices.value = await middlewareApi.esIndices(inst.id, tenantId.value)
  } catch (e) {
    esIndices.value = []
    esError.value = e instanceof Error ? e.message : '读取索引失败'
  } finally {
    esLoading.value = false
  }
}

async function openIndex(name: string): Promise<void> {
  const inst = instance.value
  if (!inst) return
  esDetail.visible = true
  esDetail.name = name
  esDetail.detail = null
  esDetail.error = ''
  esDetail.loading = true
  esDetailTab.value = 'mapping'
  try {
    esDetail.detail = await middlewareApi.esIndex(inst.id, name, tenantId.value)
  } catch (e) {
    esDetail.error = e instanceof Error ? e.message : '读取索引结构失败'
  } finally {
    esDetail.loading = false
  }
}

/**
 * 删除一个索引：要求手输完整索引名确认（数据不可恢复，误点代价太大，普通确认框不够）。
 * 系统索引（. 开头）额外提示：多半是 ES / Kibana 自己的账本，删了对应功能会重建或报错。
 */
async function removeIndex(name: string): Promise<void> {
  const inst = instance.value
  if (!inst) return
  const system = name.startsWith('.')
    ? '这是系统索引（. 开头），通常由 ES / Kibana 自己维护，删除后相关功能可能重建它或报错；其中受限的系统索引（如 .kibana* / .security*）ES 会直接拒绝删除。'
    : ''
  try {
    await ElMessageBox.prompt(
      `删除后索引里的全部文档一并删除，不可恢复。${system}请输入索引名「${name}」确认。`,
      '删除索引',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
        confirmButtonClass: 'el-button--danger',
        inputPlaceholder: name,
        inputValidator: (v: string) => v === name || '索引名不一致',
      },
    )
  } catch {
    return
  }
  try {
    await middlewareApi.esDeleteIndex(inst.id, name, tenantId.value)
    ElMessage.success(`索引 ${name} 已删除`)
    if (esDetail.visible && esDetail.name === name) esDetail.visible = false
    await loadIndices()
  } catch {
    /* 拦截器已提示 */
  }
}

// 页签是 lazy 的：切过去才拉，避免每次打开详情都多打一次 ES
watch(tab, (value) => {
  if (value === 'indices' && showIndices.value && !esIndices.value.length && !esLoading.value) {
    void loadIndices()
  }
})

async function loadUsers(): Promise<void> {
  if (!showUsers.value) return
  usersLoading.value = true
  try {
    users.value = (await middlewareApi.users(instanceId.value, tenantId.value)) ?? []
    userRoles.value = (await middlewareApi.userRoles(instanceId.value, tenantId.value)) ?? []
  } catch {
    users.value = []
  } finally {
    usersLoading.value = false
  }
}

function openCreateUser(): void {
  userDialog.mode = 'create'
  userDialog.username = ''
  userDialog.password = ''
  userDialog.role = userRoles.value[0] ?? ''
  userDialog.visible = true
}

function openUserPassword(username: string): void {
  userDialog.mode = 'password'
  userDialog.username = username
  userDialog.password = ''
  userDialog.role = ''
  userDialog.visible = true
}

async function submitUser(): Promise<void> {
  if (!userDialog.username.trim()) {
    ElMessage.warning('用户名不能为空')
    return
  }
  if (userDialog.mode === 'create' && userRoles.value.length && !userDialog.role) {
    ElMessage.warning('请选择角色')
    return
  }
  userSaving.value = true
  try {
    const credentialOut = userDialog.mode === 'create'
      ? await middlewareApi.createUser({
          instanceId: instanceId.value,
          username: userDialog.username.trim(),
          password: userDialog.password || undefined,
          role: userDialog.role,
          tenantId: tenantId.value,
        })
      : await middlewareApi.changeUserPassword({
          instanceId: instanceId.value,
          username: userDialog.username,
          newPassword: userDialog.password || undefined,
          tenantId: tenantId.value,
        })
    userDialog.visible = false
    showCredential(credentialOut)
    await loadUsers()
  } catch {
    /* 拦截器已提示 */
  } finally {
    userSaving.value = false
  }
}

async function removeUser(username: string): Promise<void> {
  try {
    await ElMessageBox.confirm(`删除账号 ${username}？它的权限会一并消失。`, '删除账号',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await middlewareApi.deleteUser({ instanceId: instanceId.value, username, tenantId: tenantId.value })
    ElMessage.success('账号已删除')
    await loadUsers()
  } catch {
    /* 拦截器已提示 */
  }
}

function showCredential(out: MiddlewareUserCredential): void {
  credential.visible = true
  credential.username = out.username
  credential.password = out.password
  credential.secretName = out.secretName ?? ''
  credential.secretKey = out.secretKey ?? ''
}

function clearCredential(): void {
  credential.visible = false
  credential.password = ''
}

/** 内网 http 下 navigator.clipboard 可能不存在：必须带 execCommand 兜底 */
function copyText(text: string): void {
  if (navigator.clipboard?.writeText) {
    void navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
    return
  }
  const el = document.createElement('textarea')
  el.value = text
  document.body.appendChild(el)
  el.select()
  document.execCommand('copy')
  document.body.removeChild(el)
  ElMessage.success('已复制')
}

watch(tab, (value) => {
  if (value === 'users') void loadUsers()
})

// ---------------- 资源跳转 ----------------
/**
 * 资源页面（工作负载/Pod/PVC/Service/Secret）都按**全局上下文**里的集群+命名空间取对象，
 * 而中间件实例可能不在当前上下文里（管理员在平台视图选的是别的 ns）。
 * 跳转前先把上下文对齐到实例所在的集群/命名空间，否则目标页只会「找不到对象」。
 */
function goResource(path: string): void {
  const inst = instance.value
  if (!inst) return
  // 资源页按「租户 → 集群 → 命名空间」全局上下文查询（不认中间件台账）：
  // 先对齐三级，否则跳到别处只会看到空列表/找不到对象。setTenant 会清空后两级，故按顺序设。
  if (inst.tenantId && ctx.state.tenantId !== inst.tenantId) ctx.setTenant(inst.tenantId)
  if (ctx.state.clusterId !== inst.clusterId) ctx.setCluster(inst.clusterId)
  if (ctx.state.namespace !== inst.namespace) ctx.setNamespace(inst.namespace)
  void router.push(path)
}

const goWorkload = (name: string) => goResource(`/resources/workloads/detail?name=${encodeURIComponent(name)}`)
const goPod = (name: string) => goResource(`/resources/pods/detail?name=${encodeURIComponent(name)}`)
const goService = (name: string) => goResource(`/resources/services?open=${encodeURIComponent(name)}`)
const goPvc = (name: string) => goResource(`/resources/pvcs?open=${encodeURIComponent(name)}`)
const goSecret = (name: string) => goResource(`/resources/secrets?open=${encodeURIComponent(name)}`)

async function load(): Promise<void> {
  loading.value = true
  try {
    detail.value = await middlewareApi.instanceDetail(instanceId.value, tenantId.value)
    // 整页重载（首次进入 / 编辑、扩缩等操作之后）：新操作排在最前面 → 回到第一页
    opPage.value = 1
    await loadOperations()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '加载实例详情失败')
  } finally {
    loading.value = false
  }
}

// ---------------- 操作记录（分页：page/size 发给后端走 PageHelper） ----------------
const opPage = ref(1)
const opSize = ref(10)
const opTotal = ref(0)
const opLoading = ref(false)

async function loadOperations(): Promise<void> {
  opLoading.value = true
  try {
    const res = await middlewareApi.instanceOperations(instanceId.value, opPage.value, opSize.value, tenantId.value)
    operations.value = res?.items ?? []
    opTotal.value = res?.total ?? 0
  } finally {
    opLoading.value = false
  }
}

function onOpPageChange(p: number): void {
  opPage.value = p
  loadOperations().catch((e) => ElMessage.error(e instanceof Error ? e.message : '加载操作记录失败'))
}
function onOpSizeChange(s: number): void {
  opSize.value = s
  opPage.value = 1
  loadOperations().catch((e) => ElMessage.error(e instanceof Error ? e.message : '加载操作记录失败'))
}

// ---------------- 编辑 ----------------
const editVisible = ref(false)
const saving = ref(false)
const editForm = ref<{
  displayName: string
  replicas: number | null
  cpuRequest: number | null
  cpuLimit: number | null
  memoryRequest: number | null
  memoryLimit: number | null
  memoryRequestUnit: 'Mi' | 'Gi'
  memoryLimitUnit: 'Mi' | 'Gi'
  ik: boolean
  /** 业务指标：单向开启（已开启时开关置灰） */
  metricsEnabled: boolean
  /** null 表示无法确认部署状态，保存时不改动 Kibana。 */
  kibana: boolean | null
}>({
  displayName: '',
  replicas: null,
  cpuRequest: null,
  cpuLimit: null,
  memoryRequest: null,
  memoryLimit: null,
  memoryRequestUnit: 'Mi',
  memoryLimitUnit: 'Mi',
  ik: false,
  metricsEnabled: false,
  kibana: null,
})

/**
 * IK 已装：以集群里 CR 的现读结果为准（live.ikInstalled），读不到时退回台账 spec_json。
 * 只看台账会把「创建时就勾了 IK」的实例显示成未安装 —— 那条路径没有回写 spec_json。
 */
const ikInstalled = computed(() =>
  detail.value?.live?.ikInstalled ?? (detail.value?.spec?.ik === true),
)
const supportsIk = computed(() => instance.value?.code === 'elasticsearch')
const supportsKibana = computed(() => instance.value?.code === 'elasticsearch')
const kibanaInstalled = computed(() => supportsKibana.value ? kibanaStatus(live.value) : null)
/** 业务指标是否已开启（只看台账：开启成功后会回写 spec_json） */
const metricsInstalled = computed(() => detail.value?.spec?.metricsEnabled === true)
const componentGate = useClusterComponents(computed(() => editVisible.value ? instance.value?.clusterId : null))
const metricsIssue = computed(() => componentGate.unavailableReason('servicemonitor'))
const metricsNotice = computed(() => componentGate.notice('servicemonitor'))
const metricsBlocked = computed(() => editForm.value.metricsEnabled && !metricsInstalled.value && !!metricsIssue.value)

/** "500m" → 0.5 核；"1" → 1 */
function parseCpu(q?: string | null): number | null {
  if (!q) return null
  const s = String(q).trim()
  if (s.endsWith('m')) return Number(s.slice(0, -1)) / 1000
  const n = Number(s)
  return Number.isFinite(n) ? n : null
}

/** "512Mi" → { 512, 'Mi' }；"1Gi" → { 1, 'Gi' }；纯数字按 Gi */
function parseMemory(q?: string | null): { value: number | null; unit: 'Mi' | 'Gi' } {
  if (!q) return { value: null, unit: 'Mi' }
  const s = String(q).trim()
  if (s.endsWith('Gi')) return { value: Number(s.slice(0, -2)), unit: 'Gi' }
  if (s.endsWith('Mi')) return { value: Number(s.slice(0, -2)), unit: 'Mi' }
  const n = Number(s)
  return { value: Number.isFinite(n) ? n : null, unit: 'Gi' }
}

function openEdit(): void {
  const spec = detail.value?.spec ?? {}
  const memReq = parseMemory(spec.memoryRequest)
  const memLim = parseMemory(spec.memoryLimit)
  editForm.value = {
    displayName: instance.value?.displayName ?? '',
    replicas: typeof spec.replicas === 'number' ? spec.replicas : null,
    cpuRequest: parseCpu(spec.cpuRequest),
    cpuLimit: parseCpu(spec.cpuLimit),
    memoryRequest: memReq.value,
    memoryLimit: memLim.value,
    memoryRequestUnit: memReq.unit,
    memoryLimitUnit: memLim.unit,
    // 已装的开关要如实回显（置灰且处于开启位），否则「已安装」的文案配一个关着的开关
    ik: ikInstalled.value,
    metricsEnabled: metricsInstalled.value,
    kibana: kibanaInstalled.value,
  }
  editVisible.value = true
}

async function submitEdit(): Promise<void> {
  if (!instance.value || metricsBlocked.value) return
  const kibana = kibanaChange(kibanaInstalled.value, editForm.value.kibana)
  if (kibana === false) {
    try {
      await ElMessageBox.confirm(
        `关闭后将删除 Kibana 附属实例（它的 Pod 会被回收）；Elasticsearch 本身与数据都不受影响。`,
        '关闭 Kibana',
        { type: 'warning', confirmButtonText: '关闭 Kibana', cancelButtonText: '取消' },
      )
    } catch {
      return   // 用户在确认框里取消 = 整次保存中止
    }
  }
  saving.value = true
  try {
    if (editForm.value.displayName.trim() && editForm.value.displayName !== instance.value.displayName) {
      await middlewareApi.rename({
        instanceId: instanceId.value,
        displayName: editForm.value.displayName.trim(),
        tenantId: tenantId.value,
      })
    }
    // 业务指标是单向开启：已开启就不再发；Nacos 也走这个通道（只带 metricsEnabled）
    const enableMetrics = editForm.value.metricsEnabled && !metricsInstalled.value
    if (canScale.value || enableMetrics || kibana !== undefined) {
      const cpuReq = editForm.value.cpuRequest
      const cpuLim = editForm.value.cpuLimit
      await middlewareApi.scale({
        instanceId: instanceId.value,
        replicas: canScale.value && fixedReplicas.value === null
          ? (editForm.value.replicas ?? undefined) : undefined,
        cpuRequest: canScale.value && cpuReq != null ? String(cpuReq) : undefined,
        cpuLimit: canScale.value && cpuLim != null ? String(cpuLim) : undefined,
        memoryRequest: canScale.value && editForm.value.memoryRequest != null
          ? `${editForm.value.memoryRequest}${editForm.value.memoryRequestUnit}` : undefined,
        memoryLimit: canScale.value && editForm.value.memoryLimit != null
          ? `${editForm.value.memoryLimit}${editForm.value.memoryLimitUnit}` : undefined,
        // IK 是单向的：只有「从没装过」才发；已装的不再发（开关也置灰）
        ik: editForm.value.ik && !ikInstalled.value ? true : undefined,
        kibana,
        metricsEnabled: enableMetrics ? true : undefined,
        tenantId: tenantId.value,
      })
    }
    ElMessage.success('已提交')
    editVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

// ---------------- 删除 ----------------
async function remove(): Promise<void> {
  if (!instance.value) return
  try {
    await ElMessageBox.confirm(
      `删除实例「${instance.value.displayName}」（${instance.value.namespace}/${instance.value.name}）？\n数据卷默认保留。`,
      '删除实例',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await middlewareApi.remove({ instanceId: instanceId.value, keepPvc: true, tenantId: tenantId.value })
    ElMessage.success('已提交删除')
    router.push('/apps/instances')
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '删除失败')
  }
}

onMounted(async () => {
  // 先等顶栏的租户上下文（ensureDefaults 会落到第一个可用租户），再按它查详情
  await ensureTenant()
  await load()
  // 列表行的「编辑」→ /apps/:id?edit=1：进来直接打开编辑弹窗，然后把 query 去掉（刷新不再弹）
  if (route.query.edit === '1' && instance.value) {
    openEdit()
    void router.replace({ path: route.path })
  }
})

// 顶栏切租户：详情是旧视角，重查（实例若不在新租户下，后端会按归属拒）
watch(tenantId, () => void load())
</script>

<template>
  <div v-loading="loading" class="mw-detail">
    <PageHeader :title="instance?.displayName || instance?.name || '实例详情'" icon="Box">
      <template #status>
        <el-tag v-if="instance" size="small" :type="STATUS_TAG[instance.status]?.type ?? 'info'">
          {{ STATUS_TAG[instance.status]?.label ?? instance.status }}
        </el-tag>
      </template>
      <template #description>
        {{ instance?.code }} · {{ instance?.mode }} · {{ instance?.namespace }}/{{ instance?.name }}
        <span v-if="instance?.message" class="mw-msg">｜{{ instance.message }}</span>
      </template>
      <el-button link @click="router.push('/apps/instances')">← 返回实例列表</el-button>
      <el-button v-if="canChangePassword" @click="changePassword">改密码</el-button>
      <el-button @click="openEdit">编辑</el-button>
      <el-button v-if="!instance?.appName" type="danger" plain @click="remove">删除</el-button>
      <el-tooltip v-else content="该实例由应用创建，请在应用的依赖里移除并选择删除实例" placement="bottom">
        <el-button type="danger" plain disabled>删除</el-button>
      </el-tooltip>
    </PageHeader>

    <el-alert
      v-if="detail?.liveError"
      type="warning"
      :closable="false"
      show-icon
      :title="`集群实时对象读取失败：${detail.liveError}`"
      class="mw-alert"
    />

    <el-tabs v-model="tab" class="mw-tabs">
      <el-tab-pane label="概览" name="overview">
        <div class="mw-grid2">
          <el-card shadow="never" class="panel">
            <template #header><span class="sec-title">基本信息</span></template>
            <el-descriptions :column="1" border size="small">
              <el-descriptions-item label="类型">{{ instance?.code }}</el-descriptions-item>
              <el-descriptions-item label="形态">{{ instance?.mode }}</el-descriptions-item>
              <el-descriptions-item label="版本">{{ instance?.version || '—' }}</el-descriptions-item>
              <el-descriptions-item label="命名空间">{{ instance?.namespace }}</el-descriptions-item>
              <el-descriptions-item label="对象名">{{ instance?.name }}</el-descriptions-item>
              <el-descriptions-item label="创建人">{{ instance?.createdBy || '—' }}</el-descriptions-item>
              <el-descriptions-item label="创建时间">{{ instance?.createdAt || '—' }}</el-descriptions-item>
              <el-descriptions-item label="状态">
                <el-tag size="small" :type="STATUS_TAG[instance?.status ?? '']?.type ?? 'info'">
                  {{ STATUS_TAG[instance?.status ?? '']?.label ?? instance?.status }}
                </el-tag>
              </el-descriptions-item>
            </el-descriptions>
          </el-card>

          <el-card shadow="never" class="panel">
            <template #header><span class="sec-title">规格</span></template>
            <el-descriptions :column="1" border size="small">
              <el-descriptions-item label="节点数">{{ detail?.spec?.replicas ?? '—' }}</el-descriptions-item>
              <el-descriptions-item label="CPU 请求/上限">
                {{ detail?.spec?.cpuRequest || '—' }} / {{ detail?.spec?.cpuLimit || '—' }}
              </el-descriptions-item>
              <el-descriptions-item label="内存请求/上限">
                {{ detail?.spec?.memoryRequest || '—' }} / {{ detail?.spec?.memoryLimit || '—' }}
              </el-descriptions-item>
              <el-descriptions-item label="存储">{{ detail?.spec?.storageSize || '—' }}</el-descriptions-item>
              <el-descriptions-item label="StorageClass">{{ detail?.spec?.storageClass || '集群默认' }}</el-descriptions-item>
              <el-descriptions-item v-if="instance?.code === 'milvus'" label="对象存储">
                {{ detail?.spec?.objectStorageType === 'CUSTOM'
                    ? `自带 S3：${detail?.spec?.objectStorageEndpoint ?? '—'}`
                    : `平台桶：${detail?.spec?.objectStorageBucket ?? '—'}` }}
              </el-descriptions-item>
              <el-descriptions-item v-if="instance?.code === 'milvus'" label="etcd 节点数">
                {{ detail?.spec?.etcdReplicas ?? '—' }}
              </el-descriptions-item>
            </el-descriptions>
          </el-card>
        </div>

        <MiddlewareMetricsPanel
          v-if="instance"
          class="panel"
          :instance-id="instance.id"
          :cluster-id="instance.clusterId"
          :tenant-id="tenantId"
          :cpu-limit="cpuLimitNum"
          :memory-limit="memoryLimitBytes"
          :metrics-enabled="detail?.spec?.metricsEnabled === true"
        />

        <el-card v-if="connection" shadow="never" class="panel mw-conn">
          <template #header><span class="sec-title">连接方式</span></template>
          <div class="mw-conn-block">
            <div class="mw-conn-label">访问地址（集群内）</div>
            <div v-for="l in connection.endpoints" :key="l.label" class="mw-conn-line">
              <span class="mw-conn-key">{{ l.label }}</span>
              <code class="mw-conn-value">{{ l.value }}</code>
            </div>
          </div>
          <div v-if="connection.credentials.length" class="mw-conn-block">
            <div class="mw-conn-label">凭据</div>
            <div v-for="l in connection.credentials" :key="l.label" class="mw-conn-line">
              <span class="mw-conn-key">{{ l.label }}</span>
              <span class="mw-conn-value">{{ l.value }}</span>
            </div>
          </div>
          <p class="mw-form-help">{{ connection.note }}</p>
        </el-card>

        <MiddlewareExposePanel
          v-if="instance"
          :instance-id="instance.id"
          :cluster-id="instance.clusterId"
          :tenant-id="tenantId"
          :can-write="perm.has(apiCodes.middlewareWrite)"
        />
      </el-tab-pane>

      <el-tab-pane label="资源对象" name="resources">
        <el-alert
          v-if="live?.warnings?.length"
          type="warning"
          :closable="false"
          show-icon
          class="mw-alert"
          title="部分资源读不到（其余照常展示）"
        >
          <div v-for="w in live.warnings" :key="w" class="mw-warn-line">{{ w }}</div>
        </el-alert>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">自定义资源（CR）</span></template>
          <el-descriptions v-if="live?.kind" :column="4" border size="small">
            <el-descriptions-item label="Kind">{{ live.kind }}</el-descriptions-item>
            <el-descriptions-item label="名称">{{ live.name }}</el-descriptions-item>
            <el-descriptions-item label="apiVersion">{{ live.apiVersion }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ live.createdAt }}</el-descriptions-item>
          </el-descriptions>
          <el-empty v-else description="未找到 CR" :image-size="60" />
        </el-card>

        <el-card v-if="live?.relatedCrs?.length" shadow="never" class="panel">
          <template #header><span class="sec-title">附属 CR（{{ live.relatedCrs.length }}）</span></template>
          <el-table :data="live.relatedCrs" size="small">
            <el-table-column prop="kind" label="Kind" width="170" />
            <el-table-column prop="name" label="名称" min-width="220" />
            <el-table-column prop="apiVersion" label="apiVersion" width="240" />
            <el-table-column prop="createdAt" label="创建时间" width="170" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">工作负载（{{ live?.workloads?.length ?? 0 }}）</span></template>
          <el-table :data="live?.workloads ?? []" size="small" empty-text="没有由该实例创建的工作负载">
            <el-table-column prop="kind" label="类型" width="110" />
            <el-table-column label="名称" min-width="220">
              <template #default="{ row }">
                <el-button link type="primary" @click="goWorkload(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column label="副本" width="90">
              <template #default="{ row }">
                {{ row.readyReplicas ?? 0 }} / {{ row.desiredReplicas ?? '—' }}
              </template>
            </el-table-column>
            <el-table-column prop="images" label="镜像" min-width="240" show-overflow-tooltip />
            <el-table-column prop="createdAt" label="创建时间" width="170" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">Pod（{{ live?.pods?.length ?? 0 }}）</span></template>
          <el-table :data="live?.pods ?? []" size="small" empty-text="没有 Pod">
            <el-table-column label="名称" min-width="240">
              <template #default="{ row }">
                <el-button link type="primary" @click="goPod(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column prop="phase" label="状态" width="110" />
            <el-table-column prop="readyText" label="就绪" width="90" />
            <el-table-column prop="restarts" label="重启" width="80" />
            <el-table-column prop="node" label="节点" width="120" />
            <el-table-column prop="createdAt" label="创建时间" width="170" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">PVC（{{ live?.pvcs?.length ?? 0 }}）</span></template>
          <el-table :data="live?.pvcs ?? []" size="small" empty-text="没有 PVC">
            <el-table-column label="名称" min-width="240">
              <template #default="{ row }">
                <el-button link type="primary" @click="goPvc(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column prop="phase" label="状态" width="110" />
            <el-table-column prop="capacity" label="容量" width="100" />
            <el-table-column prop="storageClass" label="StorageClass" width="140" />
            <el-table-column prop="createdAt" label="创建时间" width="170" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">Service（{{ live?.services?.length ?? 0 }}）</span></template>
          <el-table :data="live?.services ?? []" size="small" empty-text="没有 Service">
            <el-table-column label="名称" min-width="220">
              <template #default="{ row }">
                <el-button link type="primary" @click="goService(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column prop="type" label="类型" width="110" />
            <el-table-column prop="clusterIp" label="ClusterIP" width="140" />
            <el-table-column prop="ports" label="端口" min-width="160" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">凭据 Secret（{{ live?.secrets?.length ?? 0 }}）</span></template>
          <el-table :data="live?.secrets ?? []" size="small" empty-text="没有与该实例关联的 Secret">
            <el-table-column label="名称" min-width="240">
              <template #default="{ row }">
                <el-button link type="primary" @click="goSecret(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column prop="type" label="类型" width="200" />
            <el-table-column prop="keys" label="键（不含值）" min-width="180" />
            <el-table-column prop="createdAt" label="创建时间" width="170" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">状态条件（CR status.conditions）</span></template>
          <el-table :data="live?.conditions ?? []" size="small" empty-text="CR 没有 status.conditions">
            <el-table-column prop="type" label="类型" width="170" />
            <el-table-column label="状态" width="90">
              <template #default="{ row }">
                <!-- False 不一定是故障（如 ECK 的 ResourcesAwareManagement=False 只是提示），
                     真正的严重性由页面顶部的实例状态表达 -->
                <el-tag size="small" :type="row.status === 'True' ? 'success' : row.status === 'False' ? 'warning' : 'info'">
                  {{ row.status ?? '—' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="reason" label="原因" width="180" />
            <el-table-column prop="message" label="说明" min-width="260" show-overflow-tooltip />
            <el-table-column prop="lastTransitionTime" label="变更时间" width="180" />
          </el-table>
        </el-card>

        <el-card shadow="never" class="panel">
          <template #header><span class="sec-title">事件（最近 {{ live?.events?.length ?? 0 }} 条）</span></template>
          <el-table :data="live?.events ?? []" size="small" empty-text="没有相关事件">
            <el-table-column label="级别" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.type === 'Warning' ? 'danger' : 'info'">
                  {{ row.type ?? '—' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="object" label="对象" min-width="220" />
            <el-table-column prop="reason" label="原因" width="150" />
            <el-table-column prop="message" label="说明" min-width="300" show-overflow-tooltip />
            <el-table-column prop="count" label="次数" width="70" />
            <el-table-column prop="lastTimestamp" label="时间" width="170" />
          </el-table>
        </el-card>
      </el-tab-pane>

      <el-tab-pane v-if="showIndices" label="索引" name="indices" lazy>
        <div class="mw-indices">
          <div class="mw-indices-actions">
            <el-input v-model="esKeyword" placeholder="按名称过滤" clearable style="width: 220px" />
            <el-checkbox v-model="hideSystemIndices">隐藏系统索引（. 开头）</el-checkbox>
            <span v-if="hiddenSystemCount" class="mw-form-help">已隐藏 {{ hiddenSystemCount }} 个</span>
            <el-button size="small" :loading="esLoading" @click="loadIndices">刷新</el-button>
            <span class="mw-form-help">
              共 {{ esIndices.length }} 个索引；点索引名看 mapping / settings / aliases
            </span>
          </div>
          <el-alert v-if="esError" :title="esError" type="error" :closable="false" show-icon class="mw-indices-error" />
          <el-table :data="visibleIndices" v-loading="esLoading" size="small"
                    empty-text="没有索引（或都被过滤掉了）">
            <el-table-column label="索引" min-width="260">
              <template #default="{ row }">
                <el-button link type="primary" class="mono" @click="openIndex(row.name)">{{ row.name }}</el-button>
              </template>
            </el-table-column>
            <el-table-column label="健康" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="ES_HEALTH_TAG[row.health] ?? 'info'">{{ row.health ?? '—' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="90" />
            <el-table-column label="主/副本" width="100">
              <template #default="{ row }">{{ row.primaries ?? '—' }} / {{ row.replicas ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="文档数" width="120">
              <template #default="{ row }">{{ row.docs == null ? '—' : row.docs.toLocaleString() }}</template>
            </el-table-column>
            <el-table-column label="存储" width="100">
              <template #default="{ row }">{{ row.storeSize ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="创建时间" width="210">
              <template #default="{ row }">{{ row.createdAt ?? '—' }}</template>
            </el-table-column>
            <el-table-column v-if="canDeleteIndex" label="操作" width="80" fixed="right">
              <template #default="{ row }">
                <el-button link type="danger" @click="removeIndex(row.name)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <el-tab-pane label="YAML" name="yaml">
        <div class="panel">
          <YamlBlock v-if="yamlText" :yaml="yamlText" />
          <el-empty v-else description="读不到 CR 的 YAML" :image-size="60" />
        </div>
      </el-tab-pane>

      <el-tab-pane v-if="showUsers" label="用户" name="users" lazy>
        <div class="mw-users">
          <div class="mw-users-actions">
            <el-button type="primary" size="small" @click="openCreateUser">新增用户</el-button>
            <span v-if="instance?.code === 'kafka'" class="mw-form-help">仅列出平台创建的账号。使用账号连接时请选择 SCRAM-SHA-512 认证端口（默认 9093）。</span>
            <span v-else class="mw-form-help">内置账号只能改口令，平台创建的账号可改口令或删除。新口令只显示一次。</span>
          </div>
          <el-table :data="users" v-loading="usersLoading" size="small">
            <el-table-column prop="username" label="用户名" min-width="160" />
            <el-table-column label="角色" width="120">
              <template #default="{ row }">{{ row.role || '—' }}</template>
            </el-table-column>
            <el-table-column label="类型" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.builtin ? 'info' : 'success'">
                  {{ row.builtin ? '内置' : '平台创建' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="口令位置" min-width="240">
              <template #default="{ row }">
                <code class="mono">{{ row.secretName }} / {{ row.secretKey }}</code>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="150" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openUserPassword(row.username)">改口令</el-button>
                <el-button v-if="!row.builtin" link type="danger" @click="removeUser(row.username)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </el-tab-pane>

      <el-tab-pane label="操作记录" name="operations">
        <el-table v-loading="opLoading" :data="operations" class="panel" size="small" empty-text="还没有操作记录">
          <el-table-column label="操作" width="90">
            <template #default="{ row }">{{ OP_ACTION[row.action] ?? row.action }}</template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag size="small" :type="OP_STATUS[row.status]?.type ?? 'info'">
                {{ OP_STATUS[row.status]?.label ?? row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="operator" label="操作人" width="120" />
          <el-table-column prop="startedAt" label="开始" width="170" />
          <el-table-column prop="finishedAt" label="结束" width="170" />
          <el-table-column prop="message" label="说明" min-width="220" />
        </el-table>
        <div v-if="opTotal > 0" class="mw-op-pager">
          <el-pagination
            :current-page="opPage"
            :page-size="opSize"
            :total="opTotal"
            :page-sizes="[10, 20, 50]"
            layout="total, sizes, prev, pager, next"
            @current-change="onOpPageChange"
            @size-change="onOpSizeChange"
          />
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- ============ 索引结构（ES） ============ -->
    <!-- JSON 是 YAML 的子集，这里沿用全站唯一的只读块，不再另造一个 JSON 查看器 -->
    <el-drawer v-model="esDetail.visible" :title="`索引 ${esDetail.name}`" size="60%">
      <div v-loading="esDetail.loading" class="mw-index-detail">
        <el-alert v-if="esDetail.error" :title="esDetail.error" type="error" :closable="false" show-icon />
        <el-tabs v-model="esDetailTab">
          <el-tab-pane label="Mapping" name="mapping">
            <YamlBlock v-if="esDetail.detail" :yaml="esDetail.detail.mapping" max-height="65vh" />
          </el-tab-pane>
          <el-tab-pane label="Settings" name="settings">
            <YamlBlock v-if="esDetail.detail" :yaml="esDetail.detail.settings" max-height="65vh" />
          </el-tab-pane>
          <el-tab-pane label="Aliases / Filter" name="aliases">
            <YamlBlock v-if="esDetail.detail" :yaml="esDetail.detail.aliases" max-height="65vh" />
            <div class="mw-form-help">
              别名的 filter 就是「这个名字下能看到哪些文档」；没有别名的索引这里会显示 <code>{}</code>。
            </div>
          </el-tab-pane>
        </el-tabs>
      </div>
    </el-drawer>

    <!-- ============ 编辑 ============ -->
    <el-dialog v-model="editVisible" title="编辑实例" width="560px" :close-on-click-modal="false">
      <el-form class="mw-edit-form" label-width="120px" label-position="left">
        <el-form-item label="显示名">
          <el-input v-model="editForm.displayName" placeholder="显示名（只改台账）" />
        </el-form-item>
        <el-form-item label="业务指标">
          <el-switch v-model="editForm.metricsEnabled" :disabled="metricsInstalled || (!!metricsIssue && !editForm.metricsEnabled)" active-text="采集业务指标" />
          <div v-if="metricsNotice" class="mw-form-help" role="status">
            {{ metricsNotice }}
            <el-button v-if="!componentGate.loading.value" link type="primary" @click="componentGate.load()">重新探测</el-button>
          </div>
          <div v-if="!metricsIssue" class="mw-form-help">
            {{ metricsInstalled
              ? '已开启（单向，不支持关闭）'
              : '开启后装 exporter 并建采集资源：PG/RabbitMQ 不重启，其余会滚动重启（Nacos 会重新 upgrade）' }}
          </div>
        </el-form-item>
        <el-form-item v-if="supportsKibana" label="Kibana">
          <template v-if="editForm.kibana === null || kibanaInstalled === null">
            <span class="mw-msg">暂时无法确认 Kibana 是否已部署</span>
            <div class="mw-form-help">仍可调整 Elasticsearch 规格，保存时会保留 Kibana 现状。</div>
          </template>
          <template v-else>
            <el-switch v-model="editForm.kibana" active-text="部署 Kibana 控制台" />
            <div class="mw-form-help">
              关闭会删除 Kibana 实例，Elasticsearch 和数据不受影响。重新开启时将按当前 Elasticsearch 版本部署。
            </div>
          </template>
        </el-form-item>
        <template v-if="canScale">
          <el-form-item label="节点数">
            <el-input-number
              v-model="editForm.replicas"
              :disabled="fixedReplicas !== null"
              :min="fixedReplicas ?? 1"
              :max="9"
            />
            <div v-if="fixedReplicas !== null" class="mw-form-help">该形态节点数固定为 {{ fixedReplicas }}</div>
          </el-form-item>
          <el-form-item label="CPU 请求">
            <el-input-number v-model="editForm.cpuRequest" :min="0.1" :step="0.1" :precision="2" />
            <span class="mw-unit">核</span>
          </el-form-item>
          <el-form-item label="CPU 上限">
            <el-input-number v-model="editForm.cpuLimit" :min="0.1" :step="0.1" :precision="2" />
            <span class="mw-unit">核</span>
          </el-form-item>
          <el-form-item label="内存请求">
            <el-input-number v-model="editForm.memoryRequest" :min="1" :precision="0" />
            <el-select v-model="editForm.memoryRequestUnit" class="mw-unit-select">
              <el-option label="Mi" value="Mi" />
              <el-option label="Gi" value="Gi" />
            </el-select>
          </el-form-item>
          <el-form-item label="内存上限">
            <el-input-number v-model="editForm.memoryLimit" :min="1" :precision="0" />
            <el-select v-model="editForm.memoryLimitUnit" class="mw-unit-select">
              <el-option label="Mi" value="Mi" />
              <el-option label="Gi" value="Gi" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="supportsIk" label="IK 分词器">
            <el-switch v-model="editForm.ik" :disabled="ikInstalled" active-text="安装 IK 中文分词器" />
            <div class="mw-form-help">
              {{ ikInstalled
                ? '已安装（不支持在线卸载）'
                : '保存后会滚动重启 ES，并由 initContainer 下载 analysis-ik（Pod 需能访问 get.infini.cloud）' }}
            </div>
          </el-form-item>
          <p class="mw-form-help">存储与形态不可在线修改；要改请删除后重建。</p>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="metricsBlocked" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- ============ 用户管理：新增 / 改口令 ============ -->
    <el-dialog v-model="userDialog.visible" width="520px" append-to-body
               :title="userDialog.mode === 'create' ? '新增用户' : '改口令'">
      <el-form label-width="90px">
        <el-form-item label="用户名">
          <el-input v-model="userDialog.username" :disabled="userDialog.mode === 'password'" spellcheck="false" />
          <div class="mw-form-help">3~32 位小写字母/数字/下划线；内置账号名不可用</div>
        </el-form-item>
        <el-form-item v-if="userDialog.mode === 'create'" label="角色">
          <el-select v-model="userDialog.role" style="width: 100%" :placeholder="userRoles.length ? '选择角色' : '该实例暂无可用角色'">
            <el-option v-for="r in userRoles" :key="r" :label="r" :value="r" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="instance?.code === 'kafka'" label="口令">
          <span class="mw-form-help">由 Kafka 自动生成，提交后只显示一次。</span>
        </el-form-item>
        <el-form-item v-else label="口令">
          <el-input v-model="userDialog.password" type="password" show-password placeholder="留空 = 平台生成" />
          <div class="mw-form-help">8~72 位</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="userDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="userSaving" @click="submitUser">确定</el-button>
      </template>
    </el-dialog>

    <!-- ============ 一次性明文口令 ============ -->
    <el-dialog v-model="credential.visible" title="口令只显示这一次" width="520px" append-to-body
               @close="clearCredential">
      <p class="mw-cred-line mono">{{ credential.username }} / {{ credential.password }}</p>
      <el-button size="small" @click="copyText(credential.password)">复制口令</el-button>
      <p class="mw-form-help">
        已写入 Secret <code>{{ credential.secretName }}</code> 的 <code>{{ credential.secretKey }}</code> 键。关闭后不再显示。
        <template v-if="instance?.code === 'postgresql'">CloudNativePG 会自动同步口令，请稍后再用新口令连接。</template>
      </p>
      <template #footer>
        <el-button type="primary" @click="clearCredential">知道了</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.mw-op-pager { display: flex; justify-content: flex-end; margin-top: 12px; }
.mw-detail { padding-bottom: 24px; }
.mw-msg { color: var(--warning, #e6a23c); }
.mw-alert { margin-bottom: 12px; }
.mw-warn-line { font-size: 12.5px; line-height: 1.7; }
.mw-tabs { margin-top: 4px; }
.mw-grid2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.panel { margin-bottom: 12px; }
.sec-title { font-weight: 600; }
.mw-conn-block { margin-bottom: 12px; }
.mw-conn-label { font-size: 12.5px; color: var(--text-3); margin-bottom: 6px; }
.mw-conn-line { display: flex; gap: 10px; padding: 3px 0; font-size: 13px; }
.mw-conn-key { color: var(--text-3); min-width: 120px; }
.mw-conn-value { color: var(--text-1); word-break: break-all; }
.mw-form-help { flex-basis: 100%; font-size: 12px; color: var(--text-3); }
.mw-unit { color: var(--text-3); font-size: 12.5px; }
.mw-unit-select { width: 80px; margin-left: 8px; }
.mw-edit-form :deep(.el-form-item__label) { justify-content: flex-start; text-align: left; }
.mw-edit-form :deep(.el-form-item__content) { flex-wrap: wrap; justify-content: flex-start; }
.mw-users-actions { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; }
.mw-indices-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 10px; }
.mw-indices-error { margin-bottom: 10px; }
.mw-cred-line { font-size: 15px; word-break: break-all; margin: 0 0 10px; }
</style>

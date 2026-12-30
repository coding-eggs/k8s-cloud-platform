/** RBAC 策略规则（与后端 PolicyRuleDTO 对应） */
export interface PolicyRule {
  apiGroups?: string[]
  resources?: string[]
  verbs?: string[]
  resourceNames?: string[]
}

// 复用工作负载编辑器的容器子结构（与后端 ContainerDTO 同构）
import type {
  Affinity,
  ContainerPort,
  EnvFrom,
  EnvVar,
  K8sExposedService,
  Lifecycle,
  OwnerRef,
  Probe,
  Resources,
  Toleration,
  VolumeDef,
  VolumeMount,
} from './types/workload'
import type { MetricSeriesResponse } from './types/metrics'

/** K8s 集群（kubeconfig 不下发，恒为 null） */
export interface K8sCluster {
  probedVersions?: Partial<Record<'version' | 'containerRuntime' | 'istioVersion' | 'calicoVersion',
    { value?: string | null; sampledAt: number }>>
  clusterId: string
  clusterName: string
  kubeconfig?: string | null
  version?: string | null
  istioVersion?: string | null
  calicoVersion?: string | null
  containerRuntime?: string | null
  prometheusUrl?: string | null
  grafanaUrl?: string | null
  /** 平台访问该集群对象存储(S3)的地址；空 = 按组件安装位置推导集群内地址 */
  objectStorageUrl?: string | null
  /** 镜像仓库地址 host[:端口]；空 = 用 Harbor 安装记录/平台默认 */
  imageRegistryHost?: string | null
  /** 镜像仓库项目；空 = platform */
  imageRegistryProject?: string | null
  description?: string | null
  ipStack?: 'IPV4' | 'IPV6' | 'IPV4_AND_IPV6' | null
  status?: 'CONNECTED' | 'DISCONNECTED' | 'CONNECTING' | 'ERROR' | null
  enabled: number
  lastHeartbeatTime?: string | null
  createdAt?: string | null
  updatedAt?: string | null
  /** 集群 API 能力（JSON：group → versions[]），运行时 discovery 探测后持久化 */
  capability?: string | null
  /** 集群画像（S3.6）：MANAGEMENT=平台自身所在集群；BUSINESS=业务集群 */
  clusterRole?: 'MANAGEMENT' | 'BUSINESS' | null
}

/**
 * 集群下拉选项（窄投影，POST /cluster/options）：只含定位、启停与 IP 栈。
 *
 * 供「只需要一个集群选择框」的页面（命名空间管理/编辑/概览）使用，权限码 platform:allocation:list；
 * 与 /cluster/list（platform:cluster:manage，含版本/描述/内网地址等登记信息）区分粒度，
 * 避免这些页面为了一个下拉框去要平台管理权限。
 */
export interface K8sClusterOption {
  clusterId: string
  clusterName: string
  enabled: number
  ipStack?: 'IPV4' | 'IPV6' | 'IPV4_AND_IPV6' | null
}

/**
 * 集群概览（镜像后端 ClusterOverviewDTO）。
 *
 * ⚠️ **聚合段为 null 表示「读不到」而不是「为 0」**（集群未连接 / 聚合超时）：UI 必须显示「—」，
 * 不能把 null 当 0 渲染 —— 「一个异常 Pod 都没有」与「不知道有没有」是相反结论。
 */
export interface K8sClusterOverview {
  containerRuntime?: string | null
  sampledAt?: number | null
  serverVersion?: string | null
  nodeSummary?: K8sNodeSummary | null
  /** 需要关注的节点：未 Ready **或** 有 pressure（不是字面上的 notReady 列表） */
  unhealthyNodes?: K8sNodeHealth[] | null
  resourceCapacity?: K8sResourceCapacity | null
  resourceTotal?: K8sClusterResourceTotal | null
  storage?: K8sStorageStat | null
  abnormalPods?: K8sAbnormalPod[] | null
  /** 异常 Pod 总数（未封顶）；null = 聚合不可用 */
  abnormalPodTotal?: number | null
  /** 异常 Pod 按 reason 分组计数（**全量**，不受明细 200 条封顶影响），按严重度降序；null = 聚合不可用 */
  abnormalPodReasonCounts?: Record<string, number> | null
  unhealthyWorkloads?: K8sUnhealthyWorkload[] | null
  /** 不健康工作负载总数（未封顶）；null = 聚合不可用 */
  unhealthyWorkloadTotal?: number | null
}

/** 节点健康合计（total / ready / notReady） */
export interface K8sNodeSummary {
  total: number
  ready: number
  notReady: number
}

/** 节点健康投影；ready 的节点也可能带 pressure（它是调度提示，不是 NotReady） */
export interface K8sNodeHealth {
  name?: string | null
  ready: boolean
  /** MemoryPressure / DiskPressure / PIDPressure 中命中的那些 */
  pressures?: string[] | null
  version?: string | null
}

/** Σ node.status.allocatable —— 「allocatable / allocated / used」三口径里的 allocatable（核 / 字节） */
export interface K8sResourceCapacity {
  cpuAllocatable?: number | null
  memoryAllocatable?: number | null
}

/** 集群资源总量：allocated 口径（= Σ pod requests）+ 对象计数 */
export interface K8sClusterResourceTotal {
  cpuRequest?: number | null
  memRequest?: number | null
  cpuLimit?: number | null
  memLimit?: number | null
  podCount: number
  /** Pod 状态分桶（异常 = podCount − 三者之和） */
  podRunning?: number
  podPending?: number
  podSucceeded?: number
  deploymentCount: number
  statefulsetCount: number
  daemonsetCount: number
  serviceCount: number
  namespaceCount: number
  pvcCount: number
  pvCount: number
}

/** 单命名空间资源明细行（「资源明细」tab，懒加载 /cluster/resource-breakdown） */
export interface K8sNamespaceResourceStat {
  namespace: string
  podCount: number
  /** Pod 分桶（后端 NamespaceStatDTO.podRunning 等；与异常互斥，abnormal = podCount − 三者） */
  podRunning?: number
  podPending?: number
  podSucceeded?: number
  deployCount: number
  stsCount: number
  dsCount: number
  svcCount: number
  pvcCount: number
  cpuRequest?: number | null
  memRequest?: number | null
  cpuLimit?: number | null
  memLimit?: number | null
  /** 该 ns 的 ResourceQuota（requests.cpu/memory）；无配额时 null（≠ 0） */
  quotaCpuHard?: number | null
  quotaMemHard?: number | null
  quotaCpuUsed?: number | null
  quotaMemUsed?: number | null
  /** limits 配额（ResourceQuota limits.cpu / limits.memory）：约束 limits 之和，与上面的 requests 配额是两条线；未设 → null */
  quotaLimitCpuHard?: number | null
  quotaLimitMemHard?: number | null
  quotaLimitCpuUsed?: number | null
  quotaLimitMemUsed?: number | null
  quotaPodsHard?: number | null
  quotaPodsUsed?: number | null
  quotaPvcHard?: number | null
  quotaPvcUsed?: number | null
}

/** 异常 Pod 明细行；reason 是归组用的最严重原因（CrashLoopBackOff > OOMKilled > … > Pending） */
export interface K8sAbnormalPod {
  namespace?: string | null
  name?: string | null
  phase?: string | null
  reason?: string | null
  restarts: number
  node?: string | null
  ageSeconds?: number | null
}

/** 不健康工作负载（readyReplicas < replicas 的 Deployment / StatefulSet） */
export interface K8sUnhealthyWorkload {
  namespace?: string | null
  name?: string | null
  /** Deployment / StatefulSet */
  kind?: string | null
  readyReplicas: number
  replicas: number
}

// ===== 租户概览（Phase 4；字段与后端 TenantOverviewDTO / NamespaceStatEntry 等 DTO 逐字一致）=====

/**
 * 命名空间配额三档（后端 QuotaState，判定集中在 platform-api 的 QuotaClassifier）。
 * OK=有 ResourceQuota 且含 requests.cpu + requests.memory；MISSING=无任何 ResourceQuota；
 * PARTIAL=有 quota 但缺 requests.cpu / requests.memory 任一 key。前端只消费该结果，不自行按 key 判。
 */
export type K8sQuotaState = 'OK' | 'MISSING' | 'PARTIAL'

/**
 * 一个命名空间的事实切片（后端 NamespaceSnapshotDTO）—— 租户概览明细 / 命名空间详情共用一行。
 * 作用域：凡带 namespace 的都归这里（异常 Pod、不健康工作负载都带 ns）；集群键里不放这些。
 */
export interface K8sNamespaceSnapshot {
  /** 资源明细行（复用 K8sNamespaceResourceStat，与后端 NamespaceStatDTO 逐字段一致） */
  stat: K8sNamespaceResourceStat
  /** 该 ns 异常 Pod 总数（**全量**计数，不是名单条数） */
  abnormalPodCount: number
  /** 该 ns 的 reason 分组计数（同样全量） */
  abnormalPodReasonCounts: Record<string, number>
  /** 异常 Pod 名单（severity 排序 + 每 ns 封顶） */
  abnormalPods: K8sAbnormalPod[]
  unhealthyWorkloadCount: number
  unhealthyWorkloads: K8sUnhealthyWorkload[]
  /** 采样时刻：epoch 毫秒 */
  sampledAt: number
}

export interface ExtensionSource {
  releaseName?: string
  releaseNamespace?: string
  managedBy?: string
  component?: string
  controller?: string
  controllerGroup?: string
}

export interface ClusterCrd extends ExtensionSource {
  serviceSource?: ExtensionSource
  name: string
  group: string
  kind: string
  scope: 'Namespaced' | 'Cluster'
  servedVersions: string[]
  storageVersion?: string
  storedVersions: string[]
  state: 'PENDING' | 'ESTABLISHED' | 'CONFLICT' | 'TERMINATING'
  reason?: string
  createdAt?: string
  owner?: string
  conversionTarget?: string
  conversionStatus?: AdmissionWebhook['status']
}

export interface CrdInstance {
  name: string
  namespace?: string
  createdAt?: string
  owner?: string
}

export interface CrdInstancePage {
  items: CrdInstance[]
  continueToken?: string
  remaining?: number
}

export type NativeKind = 'ValidatingAdmissionPolicy' | 'ValidatingAdmissionPolicyBinding'
interface NativeMatch {
  namespaceSelector?: { matchLabels?: Record<string, string> }
  resourceRules?: {
    resources?: string[]
    operations?: string[]
    apiGroups?: string[]
    apiVersions?: string[]
    scope?: string
  }[]
}
export interface NativeSpec extends Record<string, unknown> {
  policyName?: string
  validationActions?: string[]
  failurePolicy?: string
  validations?: { expression: string; message?: string }[]
  matchConstraints?: NativeMatch
  matchResources?: NativeMatch
}
export interface NativeEntry {
  kind: NativeKind
  name: string
  uid: string
  resourceVersion: string
  managedBy?: string
  spec: NativeSpec
  warnings: string[]
  pending: boolean
}
export interface NativeInventory {
  supported: boolean
  policies: NativeEntry[]
  bindings: NativeEntry[]
}
export interface NativeChange {
  clusterId: string
  kind: NativeKind
  name: string
  action: 'CREATE' | 'UPDATE' | 'DELETE'
  uid?: string
  resourceVersion?: string
  spec?: NativeSpec
  confirmation?: string
  previewId?: string
}
export interface NativePreview {
  yaml: string
  bindings: string[]
  deny: boolean
  previewId: string
}

export type WebhookTarget = Pick<AdmissionWebhook, 'type' | 'configuration' | 'name' | 'uid' | 'resourceVersion'> & { clusterId: string }
export interface WebhookChange extends WebhookTarget {
  action: 'UPDATE' | 'PAUSE' | 'RESUME' | 'CLEANUP'
  failurePolicy?: AdmissionWebhook['failurePolicy']
  timeoutSeconds?: number
  confirmation: string
}
export interface WebhookPreview {
  yaml: string
  namespaces?: string[] | null
  clusterScope: boolean
  hookCount: number
}

export interface AdmissionWebhook extends ExtensionSource {
  serviceSource?: ExtensionSource
  uid: string
  resourceVersion: string
  paused: boolean
  type: 'Validating' | 'Mutating'
  configuration: string
  name: string
  createdAt?: string
  owner?: string
  target: string
  status: 'READY_ENDPOINT' | 'MISSING_SERVICE' | 'MISSING_PORT' | 'NO_ENDPOINT' | 'UNKNOWN' | 'URL' | 'EXTERNAL_NAME'
  failurePolicy: 'Fail' | 'Ignore'
  timeoutSeconds: number
  matchPolicy: string
  namespaceSelector?: string
  objectSelector?: string
  conditions: string[]
  rules: {
    operations: string[]
    apiGroups: string[]
    apiVersions: string[]
    resources: string[]
    scope: string
  }[]
}

/** 明细行（后端 NamespaceStatEntry）= 命名空间切片 + 所属集群 + 配额三档状态 */
export interface K8sNamespaceStatEntry {
  clusterId: string
  snapshot: K8sNamespaceSnapshot
  quotaState: K8sQuotaState
}

/**
 * 租户概览里「一个集群」的小计行（后端 TenantClusterSummaryDTO）。
 * namespaceCount 是**范围**（分配表里该集群下属于本租户的命名空间数），不因取不到数而变；
 * available=false 时 total 为 null（本页少算这一块，并已显式标记）。
 */
export interface K8sTenantClusterSummary {
  clusterId: string
  /** 集群名（取自 k8s_cluster）；集群已不存在时为 null */
  clusterName?: string | null
  /** 该集群下属于本租户的命名空间数（=范围，来自分配表） */
  namespaceCount: number
  /** 本次请求是否取到该集群的切片 */
  available: boolean
  /** 本次未计入统计的命名空间，以及面向用户的原因。 */
  namespaceErrors?: Record<string, string>
  /** 该集群的切片小计（复用 K8sClusterResourceTotal）；available=false 时为 null */
  total?: K8sClusterResourceTotal | null
}

/**
 * 租户概览首屏（后端 TenantOverviewDTO）。合计恒等于明细逐行相加（spec §6.1）。
 * 逐集群降级：某集群取不到数时它的行不进合计，但 id 出现在 unavailableClusters、
 * 该集群小计 available=false —— 首屏显式提示，不整页失败。
 */
export interface K8sTenantOverview {
  tenantId: string
  /** 各行（= 各命名空间切片）中**最旧**的采样时刻（epoch 毫秒）；无数据 → 0 */
  sampledAt: number
  /** Σ 各行（复用 K8sClusterResourceTotal，与后端 ClusterTotalDTO 逐字段一致） */
  total: K8sClusterResourceTotal
  /** Σ 有配额的行的 hard；无任何配额行 → null（前端据此不给占用百分比） */
  quotaCpuHard?: number | null
  quotaMemHard?: number | null
  /** Σ 有配额的行的 used */
  quotaCpuUsed?: number | null
  quotaMemUsed?: number | null
  /** Σ 设了 limits 配额的行的 hard / used；都没设 → null */
  quotaLimitCpuHard?: number | null
  quotaLimitMemHard?: number | null
  quotaLimitCpuUsed?: number | null
  quotaLimitMemUsed?: number | null
  /** 未配置 ResourceQuota 且需要提醒的命名空间名（不含受保护命名空间） */
  namespacesWithoutQuota: string[]
  /** 有配额但缺 requests.cpu / requests.memory 任一 key 的命名空间名（QuotaState.PARTIAL） */
  namespacesPartialQuota: string[]
  /** 部分命名空间未成功采样，或 requests 配额未覆盖所有命名空间 */
  requestsQuotaCoverageIncomplete?: boolean
  /** 异常 Pod 总数（全量，未封顶） */
  abnormalPodTotal: number
  /** reason 分组计数（全量求和，严重度降序） */
  abnormalPodReasonCounts: Record<string, number>
  /** 异常 Pod 名单（跨集群合并后按 severity 排序 + 封顶 50） */
  abnormalPods: K8sAbnormalPod[]
  /** 不健康工作负载总数（全量，未封顶） */
  unhealthyWorkloadTotal: number
  /** 不健康工作负载名单（跨集群合并后排序 + 封顶） */
  unhealthyWorkloads: K8sUnhealthyWorkload[]
  /** 逐集群小计（含不可用集群，其 available=false、total=null） */
  clusters: K8sTenantClusterSummary[]
  /** 与合计同批采样。旧服务或明细单独授权时仍走明细接口。 */
  breakdown?: K8sNamespaceStatEntry[] | null
  /** 本次没有任何可用快照的集群 id */
  unavailableClusters: string[]
}

/** 存储统计：PV 容量（total vs bound）+ PVC 状态计数 */
export interface K8sStorageStat {
  pvCount: number
  pvcBound: number
  pvcPending: number
  pvcLost: number
  /** Σ PV spec.capacity.storage（字节） */
  pvCapacityBytes?: number | null
  /** Σ 已 Bound PV 的容量（字节） */
  pvBoundBytes?: number | null
}

/** 租户 */
export interface PlatformTenant {
  id: string
  name: string
  serviceAccount: string
  status: number
  createdAt?: string | null
  updatedAt?: string | null
}

/** token 内租户上下文（与后端 UserTenantInfo 对应；base token 无此对象） */
export interface UserTenantInfo {
  userId?: string
  tenantId: string
  tenantName?: string | null
  serviceAccount?: string | null
}

/** token 的 data claim / /user/me 返回体（与后端 TokenUserInfo 对应） */
export interface TokenUserInfo {
  username?: string
  displayName?: string | null
  email?: string | null
  /** 1正常 0禁用 */
  status?: number
  tenantInfo?: UserTenantInfo | null
  canSwitchToPlatform?: boolean
  /** /user/me 返回的受限卷、Service 暴露和控制面调度资格，不授予平台角色。 */
  canManageRestrictedResources?: boolean
  /** 兼容仅返回应用宿主机目录使用资格的旧版 API。 */
  canUseAppHostPath?: boolean
  /** 平台域角色 code（如 admin） */
  platformRoles?: string[] | null
  /** 当前上下文权限点闭包 */
  permissions?: string[] | null
}

/** RBAC 角色（platform_role；内置角色 builtIn=1 不可删/不可改 code+scope，权限集仍可重存） */
export interface PlatformRole {
  id: string
  name: string
  code: string
  description?: string | null
  /** 角色族：PLATFORM / TENANT */
  scope: 'PLATFORM' | 'TENANT' | string
  /** 内置角色：1 不可删、code/scope 不可改；0 可编辑（后端为 Byte → JSON number） */
  builtIn?: number | null
  /** 1 启用 0 禁用 */
  status?: number | null
  createdAt?: string | number | null
  updatedAt?: string | number | null
}

/** RBAC 权限点行（platform_permission；⚠️ code 不唯一 —— 一行 = 一个 URL 规则，ANY-of 种子按行落库） */
export interface PlatformPermission {
  id: string
  /** 权限域：API / K8S / Page */
  domain?: string | null
  /** 资源：API 域 = URL 模式 */
  resource?: string | null
  /** 动作：API 域 = HTTP 方法（本平台全 POST） */
  action?: string | null
  /** 权限点 code（同 code 可覆盖多个 URL → 前端按 code 聚合渲染） */
  code: string
  description?: string | null
  createdAt?: string | number | null
}

/** 权限点目录中的一条规则行（/permission/catalog；带 id 供行级编辑/删除） */
export interface PermissionRuleView {
  id: string
  /** API 域 = URL 模式；Page 域 = 前端路由 path */
  resource?: string | null
  /** API 域 = HTTP 方法；Page 域 = VIEW */
  action?: string | null
  /** 行级说明（同 code 的多行各写各的，不合并） */
  description?: string | null
}

/** 同一权限码（code）覆盖的全部规则行 —— 目录 / 反查 / 角色勾选共用的分组单位 */
export interface PermissionGroup {
  code: string
  domain?: string | null
  rules: PermissionRuleView[]
}

/** 按实际请求反查的结果（/permission/match；判据与运行时判权同源） */
export interface PermissionMatchResult {
  method: string
  path: string
  /** 命中规则总数（= matched 各组 rules 之和） */
  totalRules: number
  matched: PermissionGroup[]
}

/** 平台用户（/user/list|get 响应 password 已置 null，不外泄 hash） */
export interface PlatformUser {
  id: string
  username: string
  displayName?: string | null
  email?: string | null
  /** 1正常 0禁用 */
  status?: number | null
  type?: string | null
  /** LOCAL/LDAP/OIDC */
  source?: string | null
  lastLoginAt?: string | number | null
  createdAt?: string | number | null
  updatedAt?: string | number | null
}

/** 租户成员行（/tenant/member/list；owner = 持有内置 tenant-admin） */
export interface TenantMemberView {
  userId: string
  username?: string | null
  displayName?: string | null
  /** 该成员在本租户内被授予的角色 id 列表 */
  roleIds?: string[] | null
  owner: boolean
}

/** 命名空间分配 */
export interface NamespaceAllocation {
  expiresAt?: number
  lifecycle?: string
  lifecycleError?: string
  lifecycleAttemptAt?: number
  requested?: boolean
  id: string
  tenantId: string
  clusterId: string
  namespace: string
  roleTemplateId?: string | null
  createTime?: string | null
}

/** waypoint 引用候选（= 后端 WaypointRefDTO 的窄投影：名字 + 处理哪类流量） */
export interface WaypointRef {
  name: string
  /** istio.io/waypoint-for：service（缺省）/ workload / all / none */
  waypointFor?: string | null
}

/** 命名空间视图（K8s 命名空间 + 分配信息合并，api 侧加工） */
export interface NamespaceView {
  allocationId?: string
  allocationLifecycle?: string
  allocationExpiresAt?: number | null
  name: string
  phase?: string | null
  creationTimestamp?: string | null
  managedBy: boolean
  /** 是否可编辑/删除/设配额（false = 命中受保护系统命名空间名单） */
  editable: boolean
  allocatedTenantName?: string | null
  /** 描述（metadata.annotations["description"]） */
  description?: string | null
  labels?: Record<string, string> | null
  /** Calico 绑定 IPv4 地址池（ns annotation；null/空=默认分配） */
  ipv4Pools?: string[] | null
  /** Calico 绑定 IPv6 地址池（ns annotation；null/空=默认分配） */
  ipv6Pools?: string[] | null
  /** Istio ambient 数据面模式（ns label istio.io/dataplane-mode；ambient / none；null/空=未设，即不纳入网格） */
  dataplaneMode?: string | null
  /** Istio L7 waypoint（ns label istio.io/use-waypoint；= waypoint Gateway 名 或 none；null/空=未设） */
  useWaypoint?: string | null
}

/** 资源量对（cpu 核 / memory 字节，基础单位）—— 与后端 ResourcePairDTO 对齐（D7 冻结契约） */
export interface ResourcePair {
  cpu?: number | null
  memory?: number | null
}

/** LimitRange 单条限制项；defaultValue ⇄ K8s spec.limits[].default */
export interface K8sLimitRangeItem {
  type: 'Container' | 'PersistentVolumeClaim'
  max?: ResourcePair | null
  min?: ResourcePair | null
  defaultValue?: ResourcePair | null
  defaultRequest?: ResourcePair | null
}

/** LimitRange（平台单份，对象名固定 default） */
export interface K8sLimitRange {
  name?: string | null
  namespace?: string | null
  limits?: K8sLimitRangeItem[] | null
  /** 该 ns 存在多份 LimitRange（只读告警旗标） */
  multiple?: boolean | null
  resourceVersion?: string | null
  creationTime?: string | null
}

/** 配额已用量（只读，来自 status.used），字段与约束项一一对应 */
export interface K8sResourceQuotaUsed {
  pods?: number | null
  limitsCpu?: number | null
  limitsMemory?: number | null
  requestsCpu?: number | null
  requestsMemory?: number | null
  persistentVolumeClaims?: number | null
}

/** ResourceQuota（平台单份，对象名固定 default）。值为基础单位：cpu=核、memory=字节 */
export interface K8sResourceQuota {
  name?: string | null
  namespace?: string | null
  pods?: number | null
  limitsCpu?: number | null
  limitsMemory?: number | null
  requestsCpu?: number | null
  requestsMemory?: number | null
  persistentVolumeClaims?: number | null
  used?: K8sResourceQuotaUsed | null
  multiple?: boolean | null
  resourceVersion?: string | null
  creationTime?: string | null
}

/** RBAC 模板视图（rules 已解析为结构化规则） */
export interface RbacTemplate {
  id: string
  syncFailedClusters?: string[]
  name: string
  description?: string | null
  rules: PolicyRule[]
  builtIn: number
  createdAt?: string | null
  updatedAt?: string | null
}

/** ConfigMap（基础表单字段，与后端 ConfigMapDTO 对应） */
export interface K8sConfigMap {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  data?: Record<string, string> | null
  /** 二进制数据（值为 base64 字符串，对应 K8s binaryData） */
  binaryData?: Record<string, string> | null
  /** 不可变：true 后 data/binaryData 不可再修改 */
  immutable?: boolean | null
  creationTime?: string | null
}

/** Secret 列表及详情仅返回元数据，详情可包含键名。 */
export interface K8sSecret {
  keys?: string[]
  keyCount?: number
  resourceVersion?: string
  removedKeys?: string[]
  /** 服务端按凭据归属与用途分类，区分用户自建和平台托管的证书、拉取凭据。 */
  purpose?: 'GENERAL' | 'REFERENCE' | 'USER_TLS' | 'USER_PULL' | 'PULL' | 'TLS' | 'DEPENDENCY' | 'BLOCKED'
  annotations?: Record<string, string> | null
  name: string
  namespace: string
  labels?: Record<string, string> | null
  type: string
  /** 仅写入或单独授权查看原值时使用 */
  data?: Record<string, string> | null
  /** 不可变：true 后 data 不可再修改 */
  immutable?: boolean | null
  creationTime?: string | null
}

/** Service 端口（targetPort 为字符串：数字或命名端口） */
export interface K8sServicePort {
  name?: string | null
  port?: number | null
  targetPort?: string | null
  nodePort?: number | null
  protocol?: string | null
  /** 应用层协议（如 http/grpc）：透传保留，UI 不编辑 */
  appProtocol?: string | null
}

/** Service */
export interface K8sService {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  type: string
  ports?: K8sServicePort[] | null
  /** Pod 选择器（label map）：绑定工作负载/Pod 时由后端解析填充；留空=端点由外部管理。仅非 ExternalName */
  selector?: Record<string, string> | null
  /** 集群 IP：''/null=自动分配，'None'=headless（无虚拟 IP），或具体 IP；编辑时不可改 */
  clusterIp?: string | null
  /** 双栈集群 IP 列表（最多 2，[0] 须等于 clusterIp） */
  clusterIps?: string[] | null
  /** 节点额外接受的 IP（K8s 不管理） */
  externalIps?: string[] | null
  /** IP 族（IPv4 / IPv6，双栈最多 2） */
  ipFamilies?: string[] | null
  /** SingleStack / PreferDualStack / RequireDualStack */
  ipFamilyPolicy?: string | null
  internalTrafficPolicy?: string | null
  externalTrafficPolicy?: string | null
  /** ClientIP 会话保持秒数（1–86400，默认 10800）；仅 sessionAffinity=ClientIP 生效 */
  sessionAffinityTimeoutSeconds?: number | null
  /** 忽略 ready/not-ready，未就绪 Pod 也纳入端点 */
  publishNotReadyAddresses?: boolean | null
  /** 会话保持：None / ClientIP */
  sessionAffinity?: string | null
  allocateLoadBalancerNodePorts?: boolean | null
  healthCheckNodePort?: number | null
  loadBalancerClass?: string | null
  loadBalancerSourceRanges?: string[] | null
  /** ExternalName 别名（CNAME，小写 RFC-1123） */
  externalName?: string | null
  /** selector 绑定来源（平台侧）：type=workload|pod + name。后端据此解析 selector；非 K8s 字段、不落库 */
  selectorRef?: { type: 'workload' | 'pod'; name: string } | null
  creationTime?: string | null
}

/** PVC（spec 创建后不可变，phase = Bound/Pending/Lost） */
export interface K8sPvc {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  storageClassName?: string | null
  accessModes?: string[] | null
  storage?: number | null
  /** 数据来源（可选，spec.dataSourceRef）：从已有对象填充新卷 */
  dataSourceRef?: { apiGroup?: string | null; kind?: string | null; name?: string | null; namespace?: string | null } | null
  phase?: string | null
  /**
   * 这块卷**真能不能**在线扩容（`unsupported` / `csi` / `unbacked`；读不到对应存储类时 `null`）。
   *
   * ⚠️ 由后端算好带下来，**前端别自己拿 `storageClassName` 去猜** —— 判据要 `CSIDriver` 名单，
   * 前端拿不到；而只看存储类上的 `allowVolumeExpansion` 是假绿灯（2026-10-16 就是这么撞上的：
   * 两个 SC 都写着 true、两个都做不到）。`null` 按「不许扩」处理，与后端同一口径。
   */
  expansion?: string | null
  /**
   * `status.conditions` 里 **status=True 的那些 type**（如 `Resizing` / `FileSystemResizePending`）。
   * ⚠️ 扩容的中间态**不在 `phase` 上** —— 扩容期间 `phase` 一直是 `Bound`，只有这里看得出来。
   */
  conditions?: string[] | null
  creationTime?: string | null
}

/** VolumeSnapshot（snapshot.storage.k8s.io/v1）。写入只用 sourcePvcName / volumeSnapshotClassName，其余只读 */
export interface K8sVolumeSnapshot {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  sourcePvcName?: string | null
  volumeSnapshotClassName?: string | null
  /** status 还没出现时为 null */
  readyToUse?: boolean | null
  /** 字节；驱动可能不报（null）或报 0 */
  restoreSize?: number | null
  errorMessage?: string | null
  errorTime?: string | null
  boundContentName?: string | null
  /** 存储后端真正打下快照的时间（status.creationTime） */
  snapshotTime?: string | null
  creationTime?: string | null
  /** 非空 = 正在删除 */
  deletionTimestamp?: string | null
}

/** 快照类窄投影（租户可读；不含 parameters） */
export interface VolumeSnapshotClassOption {
  name: string
  driver?: string | null
  /** Delete / Retain */
  deletionPolicy?: string | null
  isDefault?: boolean | null
}

/** POST /volumesnapshots/capability：门控 + 表单候选 */
export interface VolumeSnapshotCapability {
  available: boolean
  /** 是否可以读取已有快照，与能否创建和恢复分开判断。 */
  snapshotApiAvailable?: boolean
  warning?: string | null
  /** NO_CRD / NO_CLASS 或驱动不可用的具体原因 */
  reason?: string | null
  classes: VolumeSnapshotClassOption[]
  /** 每个存储类按 provisioner == driver 匹配到的快照类；snapshotClasses 为空 = 不支持快照 */
  storageClasses: { name: string; provisioner?: string | null; snapshotClasses: string[]; unavailableReason?: string | null; warning?: string | null }[]
}

/** VolumeSnapshotClass（平台只读，完整对象） */
export interface K8sVolumeSnapshotClass {
  name: string
  driver?: string | null
  deletionPolicy?: string | null
  isDefault?: boolean | null
  parameters?: Record<string, string> | null
  creationTime?: string | null
}

/** VolumeSnapshotContent（平台只读） */
export interface K8sVolumeSnapshotContent {
  name: string
  driver?: string | null
  deletionPolicy?: string | null
  volumeSnapshotClassName?: string | null
  snapshotName?: string | null
  snapshotNamespace?: string | null
  readyToUse?: boolean | null
  restoreSize?: number | null
  snapshotHandle?: string | null
  /** 指向的快照已不存在；后端对照失败时为 null（不标） */
  orphan?: boolean | null
  creationTime?: string | null
}

/** StorageClass（集群级，只读：供工作负载编辑器下拉选择 storageClassName） */
export interface K8sStorageClass {
  name: string
  unavailableReason?: string | null
  warning?: string | null
  provisioner?: string | null
  reclaimPolicy?: string | null
  allowVolumeExpansion?: boolean | null
  /**
   * **真能不能在线扩容**（unsupported / csi / unbacked）。
   * ⚠️ 与 allowVolumeExpansion 不是一回事：那个只表示「允许」，非 CSI 的 provisioner
   * （nfs-subdir、local-path）改了也只会把请求改大，status.capacity 一动不动。
   */
  expansion?: string | null
  /** 是否集群默认存储类（注解 storageclass.kubernetes.io/is-default-class = "true"）；一个集群至多一个 */
  isDefault?: boolean | null
  creationTime?: string | null
}

/** PersistentVolume（集群级，只读：供 PVC 详情查看绑定的 PV） */
export interface K8sPersistentVolume {
  name: string
  labels?: Record<string, string> | null
  capacity?: number | null
  accessModes?: string[] | null
  storageClassName?: string | null
  reclaimPolicy?: string | null
  phase?: string | null
  claimNamespace?: string | null
  claimName?: string | null
  creationTime?: string | null
}

/** Pod 容器详情（spec + status 合并，与后端 PodContainerDTO 对应） */
export interface PodContainerDetail {
  name?: string | null
  image?: string | null
  command?: string[] | null
  args?: string[] | null
  workingDir?: string | null
  imagePullPolicy?: string | null
  envs?: EnvVar[] | null
  envFrom?: EnvFrom[] | null
  ports?: ContainerPort[] | null
  resources?: Resources | null
  lifecycle?: Lifecycle | null
  livenessProbe?: Probe | null
  readinessProbe?: Probe | null
  startupProbe?: Probe | null
  volumeMounts?: VolumeMount[] | null
  // ---- status ----
  init?: boolean | null
  ready?: boolean | null
  restartCount?: number | null
  state?: string | null
  /** 运行态原因（waiting/terminated 的 reason，如 ImagePullBackOff / CrashLoopBackOff / OOMKilled） */
  reason?: string | null
  /** 运行态详细信息（waiting/terminated 的 message） */
  message?: string | null
  startedAt?: string | null
}

/** Pod（只读：由工作负载控制器管理） */
export interface K8sPod {
  uid?: string
  resourceClaims?: PodResourceClaim[] | null
  name: string
  namespace: string
  labels?: Record<string, string> | null
  /** 对象自身注解（metadata.annotations；与标签同层） */
  annotations?: Record<string, string> | null
  phase?: string | null
  nodeName?: string | null
  podIp?: string | null
  serviceAccountName?: string | null
  restarts?: number | null
  containers?: string[] | null
  containerDetails?: PodContainerDetail[] | null
  /** 状态原因（非就绪/失败时的说明；健康时为空） */
  statusReason?: string | null
  creationTime?: string | null
}

/** 工作负载端口（基础表单：仅容器端口） */
export interface K8sWorkloadPort {
  containerPort?: number | null
}

/** 工作负载（kind = deployment/statefulset/daemonset，一个 DTO 三种 kind） */
export interface K8sWorkload {
  /** 列表中该实例的 Kubernetes UID，历史和回滚操作必须携带。 */
  uid?: string
  terminatingReplicas?: number | null
  kind: string
  name: string
  namespace: string
  labels?: Record<string, string> | null
  replicas?: number | null
  readyReplicas?: number | null
  /** Deployment 是否暂停更新（仅 deployment 有意义） */
  paused?: boolean | null
  /** 状态原因（未完全就绪时的说明；正常时为空） */
  statusReason?: string | null
  images?: string[] | null
  ports?: K8sWorkloadPort[] | null
  creationTime?: string | null
  /** 属主引用（由 Operator/控制器创建的才有；非空即「op 管理」→ 禁用编辑） */
  ownerReferences?: OwnerRef[] | null
  /** 对外暴露的 Service（仅 list/get 返回，api 侧 join 计算）：绑定到本工作负载的 NodePort/LB Service */
  exposedServices?: K8sExposedService[] | null
  /** Pod 模板（列表也回带 —— 后端 DTO 全量）；此处只声明列表用到的部分：网格标签回显
   *  （istio.io/dataplane-mode / istio.io/use-waypoint）与「镜像」列的容器名+镜像。
   *  编辑面用 types/workload 的 WorkloadDetail。 */
  podTemplate?: {
    labels?: Record<string, string> | null
    spec?: { containers?: { name: string; image?: string | null }[] | null } | null
  } | null
}

/** ServiceMonitor 端点鉴权 Secret 引用（name + key） */
export interface K8sSmSecretRef {
  name?: string | null
  key?: string | null
}

/** ServiceMonitor Relabeling / MetricRelabeling 单条规则 */
export interface K8sSmRelabeling {
  sourceLabels?: string[] | null
  targetLabel?: string | null
  regex?: string | null
  replacement?: string | null
  separator?: string | null
  modulus?: number | null
  /** replace / keep / drop / hashmod / labelmap / labeldrop / labelkeep */
  action?: string | null
}

/** ServiceMonitor 抓取端点（spec.endpoints[] 项） */
export interface K8sSmEndpoint {
  port?: string | null
  path?: string | null
  interval?: string | null
  scrapeTimeout?: string | null
  /** http / https */
  scheme?: string | null
  /** 抓取 URL 附加参数（map[string][]string） */
  params?: Record<string, string[]> | null
  basicAuth?: { username?: K8sSmSecretRef | null; password?: K8sSmSecretRef | null } | null
  bearerTokenSecret?: K8sSmSecretRef | null
  /** Bearer Token 文件路径（容器内挂载）；平台 UI 不编辑，仅透传保留 */
  bearerTokenFile?: string | null
  tlsConfig?: { insecureSkipVerify?: boolean | null; serverName?: string | null } | null
  relabelings?: K8sSmRelabeling[] | null
  metricRelabelings?: K8sSmRelabeling[] | null
}

/** ServiceMonitor selector 表达式（spec.selector.matchExpressions[] 项） */
export interface K8sSmMatchExpression {
  key?: string | null
  /** In / NotIn / Exists / DoesNotExist */
  operator?: string | null
  values?: string[] | null
}

/** ServiceMonitor（monitoring.coreos.com/v1 CRD） */
export interface K8sServiceMonitor {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  /** spec.selector.matchLabels（必填）：由后端据 serviceRef 解析填充；查询时原样返回 */
  matchLabels?: Record<string, string> | null
  /** spec.selector.matchExpressions：与 matchLabels 并存，ANDed；支持按表达式选 Service */
  matchExpressions?: K8sSmMatchExpression[] | null
  /** 绑定的目标 Service（平台侧）：选择后据此反查 labels 生成 matchLabels；非 K8s 字段、不落库 */
  serviceRef?: { name: string; namespace: string } | null
  namespaceSelector?: { any?: boolean | null; matchNames?: string[] | null } | null
  jobLabel?: string | null
  podTargetLabels?: string[] | null
  sampleLimit?: number | null
  targetLimit?: number | null
  labelLimit?: number | null
  bodySizeLimit?: string | null
  attachMetadata?: { node?: boolean | null } | null
  /** spec.endpoints（必填） */
  endpoints?: K8sSmEndpoint[] | null
  creationTime?: string | null
}

/** PrometheusRule 里的一条规则（alert 与 record 二选一，expr 必填） */
export interface K8sPrometheusRuleRule {
  alert?: string | null
  record?: string | null
  expr?: string | null
  /** ⚠️ 后端 Java 字段是 for_（for 是关键字），JSON 键就是 for_ */
  for_?: string | null
  keepFiringFor?: string | null
  labels?: Record<string, string> | null
  annotations?: Record<string, string> | null
  /**
   * 平台侧字段：严重度下拉。本质是 `labels.severity` ——
   * 保存时后端拼进 labels，读详情时再摘回本字段供编辑页回显。
   */
  severity?: string | null
  /**
   * 平台侧字段：摘要。本质是 `annotations.summary` ——
   * 保存时后端拼进 annotations，读详情时再摘回本字段供编辑页回显。
   */
  summary?: string | null
  /** 平台侧字段：详情（`annotations.description`），同样由后端拼/摘 */
  description?: string | null
  /** 平台侧字段：排障链接（`annotations.runbook_url`），同样由后端拼/摘 */
  runbookUrl?: string | null
}

/** PrometheusRule 的一组规则（spec.groups[]） */
export interface K8sPrometheusRuleGroup {
  name?: string | null
  interval?: string | null
  queryOffset?: string | null
  limit?: number | null
  labels?: Record<string, string> | null
  partialResponseStrategy?: string | null
  rules?: K8sPrometheusRuleRule[] | null
}

/** 单条规则的运行状态（仅查询返回，由后端读 Prometheus /api/v1/rules 附着） */
export interface K8sRuleHealth {
  group?: string | null
  name?: string | null
  /** ok | err | unknown */
  health?: string | null
  lastError?: string | null
  /** inactive | pending | firing；recording 规则为 null */
  state?: string | null
  activeAlerts?: number | null
}

/** loaded = 在 Prometheus 里找到了；missing = 没找到且过了宽限期；unknown = 拉不到 */
export interface K8sRuleRuntime {
  loadState?: 'loaded' | 'missing' | 'unknown' | null
  rules?: K8sRuleHealth[] | null
}

/** PrometheusRule（monitoring.coreos.com/v1 CRD） */
export interface K8sPrometheusRule {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  /** spec.groups（必填，至少一组） */
  groups?: K8sPrometheusRuleGroup[] | null
  creationTime?: string | null
  /** 仅查询返回；拉不到 Prometheus 时为 null */
  runtime?: K8sRuleRuntime | null
  /**
   * 平台侧字段（**不是 K8s 对象的一部分**）：规则选中的通知方式 code。
   * 保存时后端写进绑定表，并给 alert 规则代打 `labels.platform_notify` 后剥离，不下发集群。
   */
  notifyChannel?: string | null
  /** 平台侧字段：收件人用户 id（只进绑定表，不下发） */
  notifyUserIds?: string[] | null
}

/** 告警的来源规则：由哪个 PrometheusRule 的哪个组定义（查询时按 (namespace, alertname) 反查） */
export interface AlertSource {
  cr: string
  group: string
}

/** 告警事件（平台库 platform_alert_event 里的一行；一次 firing 会话一行） */
export interface PlatformAlertEvent {
  id: number
  clusterId: string
  /** 来自 labels.namespace（规则作者自报）；null = 不属于任何租户 */
  namespace?: string | null
  alertname: string
  severity?: string | null
  /** firing | resolved */
  status: string
  fingerprint: string
  /** 原始 labels 的 JSON 串 */
  labels?: string | null
  /** 原始 annotations 的 JSON 串 */
  annotations?: string | null
  startsAt: string
  endsAt?: string | null
  receivedAt: string
  /**
   * 来源规则（反查得到的）。空数组 = 规则已改名/删除（历史告警）；
   * null = 没做反查（后端读不到 PrometheusRule）。
   */
  sources?: AlertSource[] | null
  /**
   * 通知方式的显示名（后端把 labels.platform_notify 的渠道 code 翻成名字）。
   * null = 规则没绑通知方式，按默认渠道发送。
   */
  notifyChannelName?: string | null
  /** 最新一次投递的状态（PENDING / SENT / FAILED / UNKNOWN），null 表示还没有投递记录 */
  deliveryStatus?: string | null
  /** 投递失败或结果未知时的提示 */
  deliveryError?: string | null
  /** 所在集群的显示名（查询时补的；查不到回落 clusterId） */
  clusterName?: string | null
  /** 命名空间归属的租户显示名；null = 没分配给任何租户 */
  tenantName?: string | null
}

/** 告警列表查询（筛选 + 游标）；租户身份由后端按 token 自动收窄 */
export interface AlertQuery {
  clusterId: string
  from?: string | null
  to?: string | null
  namespace?: string | null
  status?: string | null
  severity?: string | null
  alertname?: string | null
  /** 默认 false：心跳告警不进首屏 */
  showWatchdog?: boolean
  cursorStartsAt?: string | null
  cursorId?: number | null
  limit?: number
}

/** 自检结果：三个数字定位链路断在哪一层 */
export interface AlertSelfTestResult {
  status: number
  rowCount: number
  ids: number[]
  error?: string | null
}

/** PodMonitor endpoint Secret 引用（与后端 PodMonitorEndpointDTO.SecretRef 同构） */
export interface K8sPmSecretRef { name?: string | null; key?: string | null }

/** PodMonitor Relabeling/MetricRelabeling 单条规则（与后端 PodMonitorEndpointDTO.Relabeling 同构） */
export interface K8sPmRelabeling {
  sourceLabels?: string[] | null
  targetLabel?: string | null
  regex?: string | null
  replacement?: string | null
  separator?: string | null
  modulus?: number | null
  /** replace / keep / drop / hashmod / labelmap / labeldrop / labelkeep */
  action?: string | null
}

/** PodMonitor 抓取端点（spec.podMetricsEndpoints[] 项；port 数字/名字由后端拆 portNumber） */
export interface K8sPmEndpoint {
  /** 端口名或端口号（单一字段） */
  port?: string | null
  path?: string | null
  interval?: string | null
  scrapeTimeout?: string | null
  /** http / https */
  scheme?: string | null
  params?: Record<string, string[]> | null
  basicAuth?: { username?: K8sPmSecretRef | null; password?: K8sPmSecretRef | null } | null
  bearerTokenSecret?: K8sPmSecretRef | null
  tlsConfig?: { insecureSkipVerify?: boolean | null; serverName?: string | null } | null
  /** 标签冲突时以指标自带标签为准（PodMonitor 特有建模） */
  honorLabels?: boolean | null
  relabelings?: K8sPmRelabeling[] | null
  metricRelabelings?: K8sPmRelabeling[] | null
}

/** PodMonitor selector 表达式（spec.selector.matchExpressions[] 项） */
export interface K8sPmMatchExpression {
  key?: string | null
  /** In / NotIn / Exists / DoesNotExist */
  operator?: string | null
  values?: string[] | null
}

/** PodMonitor（monitoring.coreos.com/v1 CRD） */
export interface K8sPodMonitor {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  /** spec.selector.matchLabels（必填）：由后端据 podRef 解析填充；查询时原样返回 */
  matchLabels?: Record<string, string> | null
  matchExpressions?: K8sPmMatchExpression[] | null
  /** 绑定的目标 Pod（平台侧）：选择后据此反查 labels 生成 matchLabels；非 K8s 字段、不落库 */
  podRef?: { name: string; namespace: string } | null
  namespaceSelector?: { any?: boolean | null; matchNames?: string[] | null } | null
  jobLabel?: string | null
  podTargetLabels?: string[] | null
  sampleLimit?: number | null
  targetLimit?: number | null
  labelLimit?: number | null
  bodySizeLimit?: string | null
  attachMetadata?: { node?: boolean | null } | null
  /** spec.podMetricsEndpoints（必填；注意非 ServiceMonitor 的 endpoints） */
  podMetricsEndpoints?: K8sPmEndpoint[] | null
  creationTime?: string | null
}

/** 集群 API 能力快照（group → versions[]）；空对象 = 未探测。后端 POST /cluster/capability/get */
export type K8sClusterCapability = Record<string, string[]>

// ---- 集群组件（S1.2）----

/** 组件状态四态 —— ⚠️ UNKNOWN 不是 NOT_INSTALLED：探测失败时不能说"没装" */
export type K8sComponentState = 'INSTALLED_HEALTHY' | 'INSTALLED_UNHEALTHY' | 'NOT_INSTALLED' | 'UNKNOWN'

/** 一条组件的完整状态（平台侧投影，`POST /cluster/components`） */
/** 组件里一个 Helm release 的版本声明（组件页「版本」列的展开明细） */
export interface K8sComponentRelease {
  releaseName: string
  namespace: string
  /** 内置 chart 目录名 */
  chartCode: string
  chartVersion: string
  /** chart 的应用版本（Chart.yaml 的 appVersion）；与 chart 版本是两套编号 */
  appVersion?: string | null
  /** 组件本体：availableVersions / 升级目标只认它 */
  primary: boolean
}

export type GpuComponentOwnership = 'ABSENT' | 'PLATFORM' | 'EXTERNAL' | 'UNKNOWN'

export type GpuCdiSupport = 'ALWAYS_ENABLED' | 'DEFAULT_ENABLED' | 'DEFAULT_DISABLED' | 'UNSUPPORTED' | 'UNKNOWN'

export interface GpuOperatorPreflight {
  draAvailable: boolean
  apiServerDraExtendedResource?: boolean | null
  kubeletDraExtendedResource?: Record<string, boolean>
  privilegedPodCheck?: 'PASSED' | 'DENIED' | 'UNKNOWN' | 'PENDING'
  allocationConflict: boolean
  kubernetesVersion?: string
  operatorOwnership: GpuComponentOwnership
  releaseOwnership: GpuComponentOwnership
  nfdOwnership: GpuComponentOwnership
  controllers: {
    namespace: string
    name: string
    image?: string | null
    version?: string | null
    ready?: boolean | null
    readyReplicas?: number | null
    desiredReplicas?: number | null
    ownership: GpuComponentOwnership
  }[]
  nfdWorkloads: string[]
  standalonePlugins: string[]
  pluginState: 'ABSENT' | 'EXTERNAL' | 'UNKNOWN'
  discoveredGpuNodes: number | null
  reportedGpuNodes: number | null
  availableGpuNodes?: number | null
  nodes: {
    name: string
    os?: string | null
    osImage?: string | null
    kernelVersion?: string | null
    runtime?: string | null
    cdiSupport?: GpuCdiSupport
    discovery?: string | null
    product?: string | null
    resourceKeys: string[]
    driver?: GpuOwner | null
    toolkit?: GpuOwner | null
    skipDriver?: boolean | null
    wslGpuHint?: boolean | null
    availability?: 'AVAILABLE' | 'OFFLINE' | 'NOT_READY' | 'CORDONED' | 'NO_REPORT' | 'NO_CAPACITY' | 'UNKNOWN' | null
  }[]
  namespacePolicy: 'PRIVILEGED' | 'BASELINE' | 'RESTRICTED' | 'UNLABELED' | 'ABSENT' | 'UNKNOWN'
  prerequisitesAccess: 'ALLOWED' | 'DENIED' | 'UNKNOWN'
  missingPermissions: string[]
  unknownScopes: string[]
}

export interface LonghornPlan {
  nodes: string[]
  diskPath: string
  replicas: number
  reservedPercentage: number
}
export interface LonghornCheck {
  node: string
  passed: boolean
  message: string
}

export interface ComponentHealthIssue {
  category: 'OFFLINE' | 'NODE' | 'WORKLOAD' | 'SCHEDULING' | 'CONFIG' | 'PENDING' | 'STALE' | 'UNKNOWN'
  message: string
}

export interface ComponentWorkload {
  name: string
  namespace: string
  kind: string
  ready?: number | null
  desired?: number | null
  issues?: ComponentHealthIssue[] | null
}

export interface K8sComponentStatus {
  /** 空数组表示不涉及该类工作负载。没有数据时保留未知状态。 */
  coreServices?: ComponentWorkload[] | null
  nodeCoverage?: ComponentWorkload[] | null
  workloadName?: string | null
  workloadKind?: string | null
  healthIssues?: ComponentHealthIssue[] | null
  longhorn?: LonghornPlan | null
  extensionGroups?: string[]
  gpuPreflight?: GpuOperatorPreflight | null
  gpuBlockReason?: string | null
  code: string
  name: string
  state: K8sComponentState
  version?: string | null
  namespace?: string | null
  ready?: number | null
  desired?: number | null
  detail?: string | null
  /** 它支撑的平台功能 code（依赖关系只在后端目录里写一遍） */
  features: string[]
  /** 当前画像的配方支持的操作。字段缺失或为空时不开放组件写操作。 */
  supportedActions?: K8sComponentAction[]
  /** 平台可安装的 chart 版本（空 = 没有 recipe，不支持安装）；⚠️ chart 版本，与上面 version 不是一套编号 */
  availableVersions?: string[]
  /**
   * **已装**的 chart 版本（组件本体 = 主 release），来自最近一次成功操作记录；
   * 无记录 / 记录是历史脏数据 → 空。「版本 → chart」行显示它，不是 availableVersions。
   */
  installedChartVersion?: string | null
  /** 组件包含的每个 release 的 chart / 应用版本（单 release 组件只有一条；Istio 六个） */
  releases?: K8sComponentRelease[]
  /** 可编辑配置项（⚙️，来自 recipe）；契约值（🔒）不在其中 */
  editableFields?: K8sEditableField[]
  /** 安装/升级成功后是否下发平台告警联动（Secret + AlertmanagerConfig） */
  platformAlerting?: boolean
  /** 告警回调地址的平台默认值（表单预填；clusterId 由后端拼） */
  defaultAlertWebhookUrl?: string | null
  alertGatewayUrls?: string[] | null
  /** 当前生效的告警回调地址（上次成功操作的快照）—— 编辑表单预填它 */
  alertWebhookUrl?: string | null
  /** 安装时是否需要填 Thanos Receive 地址（Prometheus 的 remoteWrite 目标） */
  thanosRemoteWrite?: boolean
  /** Thanos Receive 地址的平台默认值（表单预填） */
  defaultThanosReceiveUrl?: string | null
  /** 当前生效的 Thanos Receive 地址（上次成功操作的快照）—— 编辑表单预填它 */
  thanosReceiveUrl?: string | null
  /** 安装时是否同时安装 Thanos（管理集群的 Prometheus：要选命名空间/凭证 Secret、填 MinIO） */
  thanosInstall?: boolean
  /** 当前生效的 Thanos 安装参数（上次成功快照）—— 编辑表单预填 */
  thanosInstallCurrent?: K8sThanosInstall | null
  /** 安装时是否要填 Calico 的 Pod CIDR / 封装方式 */
  calicoNetwork?: boolean
  /** 当前集群的 HostEndpoint 自动创建设置。缺少实况时，已安装组件不推断开关值。 */
  calicoHostEndpoint?: {
    enabled?: boolean | null
    editable: boolean
    reason?: string | null
    resourceVersion?: string | null
  } | null
  /** Calico 表单预填默认值 */
  defaultPodCidr?: string | null
  defaultEncapsulation?: string | null
  /** 安装时是否要选 Tekton profile（lite / basic / all） */
  tektonProfile?: boolean
  /** Tekton profile 默认值（表单预填） */
  defaultTektonProfile?: string | null
  /** 当前生效的 Tekton profile（上次成功快照）—— 编辑表单预填 */
  tektonProfileCurrent?: string | null
  /** 安装时是否要暴露「语言 / 追踪 / 日志」表单（OTel 采集栈） */
  otelInstrumentation?: boolean
  /** 安装时是否同时安装 Tempo（管理集群：要填 MinIO 地址/桶/凭证） */
  tempoInstall?: boolean
  /** 安装时是否要填 Tempo 地址（collector 的 traces 导出目标） */
  tempoRemoteWrite?: boolean
  /** Tempo 地址的平台默认值（表单预填） */
  defaultTempoEndpoint?: string | null
  /** 当前生效的 Tempo 地址（上次成功快照）—— 编辑表单预填 */
  tempoEndpoint?: string | null
  /** 当前生效的 OTel 安装参数（上次成功快照）—— 编辑表单预填 */
  otelInstallCurrent?: K8sOtelInstall | null
  /** 安装时是否要选对象存储（SeaweedFS）的 StorageClass / 容量 / 副本数 */
  seaweedStorage?: boolean
  /** 当前生效的对象存储参数（上次成功快照）—— 编辑表单预填 */
  seaweedCurrent?: K8sSeaweedInstall | null
  /** 安装时是否要填 Harbor 访问域名 */
  harborRegistry?: boolean
  /**
   * 镜像能否指向平台 Harbor。`false` = 该组件固定走上游官方（calico 这类自举组件），
   * 安装表单里不给这个选项 —— 判据在后端 `ImageMirroring`，前端不要自己按 code 判断。
   */
  imageMirroring?: boolean
  /** 组件快照中记录的镜像来源 */
  imageSourceCurrent?: 'PLATFORM' | 'OFFICIAL' | null
  platformImageSource?: string | null
  platformImageIssue?: string | null
  platformImageWarning?: string | null
  featureBlocks?: Record<string, string> | null
  featureWarnings?: Record<string, string> | null
  /** 依赖降级但功能仍可使用。 */
  featureWarning?: string | null
  /** 当前生效的 Harbor 参数（上次成功操作快照） */
  harborCurrent?: K8sHarborInstall | null
  /** Istio 组件当前的应用网关域名和 Secret 名，不回填 PEM。 */
  istioHttpsCurrent?: K8sIstioHttps | null
}

export interface K8sIstioHttps {
  hostname: string
  secretName: string
}

export interface K8sIstioHttpsInstall extends K8sIstioHttps {
  tlsCert?: string
  tlsKey?: string
}

// ===== 对象存储（S3 桶 / 凭据 / 对象浏览） =====

/** 平台台账里的一个桶 */
export interface ObjectStorageBucket {
  id: string
  clusterId: string
  bucket: string
  tenantId: string
  displayName?: string | null
  status: string
  createdBy?: string | null
  createdAt?: string | null
  /** 当前有效凭据数 */
  credentialCount: number
  /** 桶容量上限（字节）；null/未设 = 不限（由 SeaweedFS 每桶 quota 执行） */
  quotaBytes?: number | null
  /** 是否允许匿名读（知道完整路径即可下载，列不出目录） */
  anonymousRead?: boolean
}

/** 桶的当前用量（S3 没有桶大小 API：由后端列举求和，超上限时 truncated=true，展示成「≥」） */
export interface ObjectStorageBucketStat {
  bucket: string
  bytes: number
  objectCount: number
  truncated: boolean
}

/** 一组访问凭据（secretKey 只在发放/查看时返回，不落库） */export interface ObjectStorageCredential {
  id: string
  bucketId: string
  identityName: string
  accessKey: string
  status: string
  createdBy?: string | null
  createdAt?: string | null
}

export interface ObjectStorageCredentialSecret {
  accessKey: string
  secretKey?: string | null
}

/** 某租户的桶配额与用量 */
export interface ObjectStorageQuota {
  tenantId: string
  used: number
  maxBuckets: number
  updatedBy?: string | null
  updatedAt?: string | null
}

export interface ObjectStorageObjectItem {
  key: string
  size: number
  lastModified?: string | null
  etag?: string | null
}

export interface ObjectStorageObjectPage {
  items: ObjectStorageObjectItem[]
  /** 当前前缀下的子目录（S3 CommonPrefixes，以 / 结尾）：文件浏览器逐层下钻用 */
  folders?: string[] | null
  /** 下一页游标；null = 已到末尾 */
  nextToken?: string | null
}

export interface ObjectStorageObjectStat {
  key: string
  size: number
  etag?: string | null
  contentType?: string | null
  lastModified?: string | null
}

/** 对象存储（SeaweedFS）安装参数：StorageClass 必填，容量是带单位的 quantity */
/** Harbor 安装参数（仅 harborRegistry 的组件） */
export interface K8sHarborInstall {
  /** route 走 istio external-gateway（必须域名）；另两种可直接用 IP */
  exposeMode: 'route' | 'loadBalancer' | 'nodePort'
  /** 访问地址（不带 scheme/path/端口）：route 用域名；另两种用节点/LB 的 IP 或域名 */
  host: string
  /** nodePort 模式（默认 30002） */
  nodePort?: number | null
  /** loadBalancer 模式（默认 80） */
  port?: number | null
  /** 数据库来源 */
  databaseMode: 'internal' | 'external'
  dbHost?: string
  dbPort?: number | null
  dbUsername?: string
  /** 库名（默认 registry，外部库需预先建好） */
  dbName?: string
  dbSslMode?: 'disable' | 'require' | 'verify-ca' | 'verify-full'
  /** 仅入参：首次安装必填，编辑留空 = 沿用已有 Secret */
  dbPassword?: string
  /** Redis 来源 */
  redisMode: 'internal' | 'external'
  /** 外部 Redis 地址 host:port（sentinel 暂不支持） */
  redisAddr?: string
  redisUsername?: string
  /** 仅入参：首次安装必填，编辑留空 = 沿用已有 Secret */
  redisPassword?: string
  /** 暂停 Harbor 应用，允许从外部切换到内置数据源 */
  migrationPaused?: boolean
  /** 对外用 HTTPS：route 模式在网关 443 终止；另两种用 chart 自带 TLS */
  https?: boolean
  httpsPort?: number | null
  httpsNodePort?: number | null
  /** 仅入参：证书链 PEM（含中间证书）。留空 = 沿用集群里已有的 harbor-tls */
  tlsCert?: string
  /** 仅入参：私钥 PEM（无口令） */
  tlsKey?: string
  /** 出网代理（http://host:port）：复制/扫描是 Harbor 在集群里发起的，节点够不到上游时必填 */
  httpProxy?: string
  /** 单独设置的 HTTPS 代理，只有主动修改代理地址时才跟随 HTTP 代理 */
  httpsProxy?: string
  /** 不走代理的地址（逗号分隔）；留空 = 平台补「集群内 + 内网」 */
  noProxy?: string
}

/** 镜像清单的一行：某个内置 chart 用到的镜像与它在平台 Harbor 的地址 */
export interface ComponentImageItem {
  chart: string
  upstream: string
  mirrored: string
}

/** 租户镜像项目（Harbor 组件面板） */
export interface K8sRegistryProject {
  id: string
  clusterId: string
  tenantId?: string | null
  tenantName: string
  host: string
  projectName: string
  credentialId?: string | null
  status: 'SYNCING' | 'READY' | 'ERROR'
  message?: string | null
  lastSyncedAt?: string | null
}

export interface K8sSeaweedInstall {
  storageClass: string
  masterSize: string
  volumeSize: string
  filerSize: string
  masterReplicas: number
  volumeReplicas: number
  s3Replicas: number
  /** 是否装 admin 管理台（口令由平台生成进 Secret platform-seaweedfs-admin） */
  adminEnabled?: boolean
  /** 平台后端访问 S3 的地址（默认集群内地址；业务集群/平台在集群外时要填暴露后的地址） */
  s3Endpoint?: string
}

/** Calico 网络参数和 HostEndpoint 设置可独立提交。 */
export interface K8sCalicoInstall {
  podCidr?: string
  encapsulation?: string
  hostEndpointAutoCreate?: boolean
  hostEndpointResourceVersion?: string
}

/** Thanos 安装参数（凭证在 Secret 里，不进表单） */
export interface K8sThanosInstall {
  namespace: string
  secretName: string
  endpoint: string
  bucket: string
  insecureSkipVerify: boolean
}

/** Secret 引用（OTel 表单用） */
export interface K8sSecretRef {
  namespace: string
  name: string
}

/** Tempo 的 MinIO 存储参数（管理集群） */
export interface K8sTempoStorage {
  /** 存储来源：PLATFORM=平台对象存储（默认）/ EXTERNAL=自己填外部地址 */
  source?: 'PLATFORM' | 'EXTERNAL'
  /** 平台桶的归属租户，首次安装可留空使用默认租户 */
  tenantId?: string
  endpoint: string
  /** 平台存储填逻辑名，外部存储填真实桶名。默认 tempo。 */
  bucketName: string
  credentialSecret: K8sSecretRef
  insecureSkipVerify: boolean
  /** 明文 HTTP（表单的「传输方式」）；null/缺省时后端按 endpoint 的 scheme 推断 */
  plaintext?: boolean | null
}

/** ES 日志参数（应用日志走 OTel logs → collector → ES） */
export interface K8sEsConfig {
  endpoint: string
  /** monitor 下、含 username/password 两个 key 的 Secret */
  credentialSecret: K8sSecretRef
  insecureSkipVerify: boolean
}

/** OTel 采集栈的安装参数 */
export interface K8sOtelInstall {
  tempoEndpoint: string
  samplingPercentage: number
  gatewayReplicas: number
  logsEnabled: boolean
  /** Tempo 保留期（Go duration，如 168h） */
  tempoRetention?: string
  /** collector → Tempo 传输：plaintext / tls / tls-skip-verify */
  tempoTlsMode?: string
  /** collector gateway 的资源限制（四个 quantity；空 = 平台默认 200m/256Mi → 1/1Gi） */
  gatewayCpuRequest?: string
  gatewayMemoryRequest?: string
  gatewayCpuLimit?: string
  gatewayMemoryLimit?: string
  tempoStorage?: K8sTempoStorage
  es?: K8sEsConfig
}

// ---- 链路追踪（批次三，平台自研视图） ----

/** 日志查询中心的一行（collector 写进 ES 的应用日志） */
export interface K8sLogEntry {
  time?: string | null
  severity?: string | null
  severityNumber?: number | null
  body?: string | null
  traceId?: string | null
  spanId?: string | null
  /** 日志所属 trace 是否被采样（false = Tempo 里没有这条 trace，别给链路入口） */
  sampled?: boolean | null
  service?: string | null
  cluster?: string | null
  namespace?: string | null
  pod?: string | null
  workload?: string | null
  attributes?: Record<string, string> | null
  /** ES 的 sort 值，翻页用（原样回传） */
  sort?: unknown[] | null
}

/** 日志查询条件 */
export interface K8sLogQuery {
  tenantId?: string
  clusterName?: string
  namespace?: string
  workload?: string
  /** Pod 名（模糊匹配；表格不展示，但可查询） */
  pod?: string
  keyword?: string
  severity?: string
  startMillis?: number
  endMillis?: number
  limit?: number
  searchAfter?: unknown[] | null
}

export interface TraceSummary {
  traceId: string
  rootService?: string | null
  rootName?: string | null
  startTimeUnixNano?: string | null
  durationMs?: number | null
  /** 涉及的服务数（Tempo serviceStats 条目数） */
  serviceCount?: number | null
  /** span 总数 */
  spanCount?: number | null
}

export interface TraceSpan {
  spanId: string
  parentSpanId?: string | null
  name: string
  serviceName?: string | null
  clusterName?: string | null
  namespace?: string | null
  startTimeUnixNano?: string | null
  endTimeUnixNano?: string | null
  durationMs?: number | null
  statusCode?: string | null
  attributes?: Record<string, string> | null
}

export interface TraceDetail {
  traceId: string
  spans: TraceSpan[]
}

/** 组件的一个可编辑配置项；key 是路径形式，apply 时原样回传 */
export interface K8sEditableField {
  key: string
  label: string
  /**
   * 控件类型：storageClass = 集群 StorageClass 下拉；size = 带单位的容量输入；
   * resources = requests/limits × cpu/memory 四格资源输入；
   * select = 枚举下拉（候选值见 options）；ports = Service 端口列表表格；
   * duration = 时长输入（30d / 12h）；
   * windowMiB = 网格缓冲窗口（values 里是字节数字符串，表单按 MiB 数字框）；
   * intString = 整数框（values 里是字符串，容器环境变量）；
   * json = 多行 JSON 文本域（其余按 defaultValue 的 JS 类型）
   */
  type: 'string' | 'number' | 'boolean' | 'json' | 'storageClass' | 'node' | 'size' | 'resources' | 'select' | 'ports' | 'duration' | 'portRange' | 'windowMiB' | 'intString'
  /** 分组标题；前端按组渲染小节 */
  group?: string
  /** type=select 的候选值 */
  options?: string[]
  defaultValue: unknown
  /** 当前生效值（上次成功操作的 values 快照）；无安装记录时**字段不出现**（null 也按无值处理）→ 表单用 defaultValue */
  currentValue?: unknown
}

/** 组件安装/升级操作（S3.6）。chart 版本与应用版本是两套编号 —— from/to 指 chart 版本 */
export type K8sComponentOperationStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'UNKNOWN' | 'CANCELED' | 'PARTIAL'

/** 被阻断的预检没有可提交的确认版本。 */
export interface K8sComponentUninstallPreview {
  clusterId: string
  clusterName?: string | null
  componentCode: string
  releases: { namespace: string; releaseName: string; chartCode: string; chartVersion: string }[]
  impact?: string | null
  retained?: string | null
  confirmRelease?: string | null
  revision?: string | null
  blockReason?: string | null
}

/** EDIT 用于兼容已有接口和操作记录，页面编辑仍提交 UPGRADE。 */
export type K8sComponentAction = 'INSTALL' | 'UPGRADE' | 'EDIT' | 'REUSE' | 'UNINSTALL'

export interface K8sComponentOperation {
  id: number
  clusterId: string
  componentCode: string
  action: K8sComponentAction
  profile: string
  fromVersion?: string | null
  toVersion?: string | null
  status: K8sComponentOperationStatus
  message?: string | null
  /** helm 输出的尾部（失败时是排查的主要依据） */
  logTail?: string | null
  operator?: string | null
  startedAt?: string | null
  finishedAt?: string | null
}

/** 一个功能的可用性旗标（租户侧窄投影，`POST /cluster/component-flags`）—— 有意不含版本/命名空间 */
export interface K8sComponentFlag {
  available: boolean
  reason?: string | null
  /** 功能仍可用时的降级提示，不参与禁用判断。 */
  warning?: string | null
  missing: string[]
}

/** HPA 指标目标（对应后端 HpaMetricTargetDTO） */
export interface K8sHpaMetricTarget {
  type?: 'Utilization' | 'AverageValue' | 'Value' | null
  averageUtilization?: number | null
  value?: number | null
  averageValue?: number | null
}

/** HPA 跨版本对象引用（scaleTargetRef / object.describedObject） */
export interface K8sHpaObjectRef {
  apiVersion?: string | null
  kind?: string | null
  name?: string | null
  namespace?: string | null
}

/** HPA 单条指标（type 决定哪个子字段有值，五类互斥） */
export interface K8sHpaMetric {
  type: 'Resource' | 'ContainerResource' | 'Pods' | 'Object' | 'External'
  resource?: { name?: string | null; target?: K8sHpaMetricTarget | null } | null
  containerResource?: { container?: string | null; name?: string | null; target?: K8sHpaMetricTarget | null } | null
  pods?: { metricName?: string | null; target?: K8sHpaMetricTarget | null } | null
  object?: { describedObject?: K8sHpaObjectRef | null; metricName?: string | null; selector?: Record<string, string> | null; target?: K8sHpaMetricTarget | null } | null
  external?: { metricName?: string | null; metricSelector?: Record<string, string> | null; target?: K8sHpaMetricTarget | null } | null
}

/** HPA 扩缩容速率策略 */
export interface K8sHpaScalingPolicy {
  type?: 'Pods' | 'Percent' | null
  value?: number | null
  periodSeconds?: number | null
}

/** HPA 扩缩容行为规则（scaleUp / scaleDown） */
export interface K8sHpaBehaviorRule {
  stabilizationWindowSeconds?: number | null
  selectPolicy?: 'Max' | 'Min' | 'Disabled' | null
  policies?: K8sHpaScalingPolicy[] | null
}

/** HPA 扩缩容行为（v2.1+） */
export interface K8sHpaBehavior {
  scaleUp?: K8sHpaBehaviorRule | null
  scaleDown?: K8sHpaBehaviorRule | null
}

/** HPA（HorizontalPodAutoscaler，autoscaling/v2 全保真；v1 集群仅 CPU） */
export interface K8sHpa {
  name: string
  namespace: string
  labels?: Record<string, string> | null
  minReplicas?: number | null
  maxReplicas?: number | null
  currentReplicas?: number | null
  scaleTargetRef?: K8sHpaObjectRef | null
  metrics?: K8sHpaMetric[] | null
  behavior?: K8sHpaBehavior | null
  creationTime?: string | null
}

/** 资源管理上下文级联（/context） */
export interface ResourceContextCluster {
  clusterId: string
  clusterName: string
  /** 集群 IP 栈：决定 Service 编辑器展示单栈还是双栈表单 */
  ipStack?: 'IPV4' | 'IPV6' | 'IPV4_AND_IPV6' | null
  namespaces: string[]
}

export interface ResourceContextTenant {
  tenantId: string
  name: string
  status: number
  clusters: ResourceContextCluster[]
}

export interface ResourceContext {
  tenants: ResourceContextTenant[]
}

// ===== 节点（集群级，admin）=====

/** 节点 Taint */
export interface NodeTaint {
  key?: string | null
  value?: string | null
  effect?: string | null
}

/** 节点 Condition */
export interface NodeCondition {
  type?: string | null
  status?: string | null
  reason?: string | null
  message?: string | null
  lastHeartbeatTime?: string | null
  lastTransitionTime?: string | null
}

/** K8s 节点（集群级；capacity/allocatable 为原始字符串如 "8" / "16Gi"） */
/**
 * 节点地址窄投影（/nodes/addresses）：只回 name + 两个 IP + Ready。
 * 供工作负载列表页点击 nodePort 直连用 —— 只需要"哪台机器能连"，
 * 容量/标签/污点这些集群拓扑不在这份数据里。
 */
export interface NodeAddress {
  name?: string | null
  /** 内网 IP（status.addresses[type=InternalIP]） */
  internalIp?: string | null
  /** 外网 IP（未设置则为空） */
  externalIp?: string | null
  ready?: boolean | null
}

export interface GpuOwner {
  expected: string
  observed: string
  evidence?: string
  version?: string
}
export interface GpuResource {
  product?: string
  nominalGb?: number
  memoryMiB?: number
  driver?: string
  capacity?: number | null
  allocatable?: number | null
  requested?: number | null
  remaining?: number | null
}
export interface NodeGpu {
  discovery: string
  mode: string
  product?: string
  specId?: string
  nominalGb?: number
  memoryMiB?: number
  observedAt: string
  cuda: string
  driver: GpuOwner
  toolkit: GpuOwner
  resources: Record<string, GpuResource>
  reasons: string[]
  telemetry: string
  devices: { uuid: string; usedMiB?: number; freeMiB?: number; totalMiB?: number; sampledAt: string; workloads: string[] }[]
}
export type DeviceClassState = 'SUPPLY_UNKNOWN' | 'NO_DEVICES' | 'READY' | 'CLASS_MISSING' | 'CLASS_CONFLICT' | 'CLASS_UNKNOWN'
export interface GpuDeviceClassDetail {
  specId: string
  state: DeviceClassState
  expression?: string | null
  actualYaml?: string | null
  expectedYaml?: string | null
}
export interface DeviceClassCheck {
  uid: string
  resourceVersion: string
  errors: string[]
  dependencies: { kind: string; namespace: string; name: string; node?: string | null; reason: string }[]
}
export interface GpuSpec {
  id: string
  product: string | null
  nominalGb: number | null
  allocatable?: number
  remaining?: number
  quotaMode: string
  deviceClass?: {
    state: DeviceClassState
    quotasKnown: boolean
    quotas: { namespace: string; name: string; managed: boolean; hard: number | null; used: number | null }[]
  } | null
  bindings?: { node: string; namespace: string; pod: string; container: string }[] | null
  supply: { node: string; resourceKey: string; measuredMiB?: number }[]
}
export type GpuValidationStatus = 'PENDING' | 'WAITING' | 'RUNNING' | 'PASSED' | 'FAILED' | 'BLOCKED'
export interface GpuValidation {
  groupKey: string
  pool?: string
  specId?: string
  product?: string
  architecture?: string
  officialStatus: 'LISTED' | 'UNLISTED' | 'UNKNOWN'
  officialSource?: string
  scope: 'NODE' | 'POOL'
  nodes: string[]
  status: GpuValidationStatus
  id?: string
  attempt?: number
  representative?: string
  deviceUuid?: string
  image?: string
  driverVersion?: string
  toolkitVersion?: string
  pluginVersion?: string
  operatorVersion?: string
  baseline?: Record<string, string>
  jobUid?: string
  jobName?: string
  actualProduct?: string
  computation?: string
  finishedAt?: string
  message?: string
}
export interface PodResourceClaim {
  name?: string | null
  state: string
  requests: { container: string; resource: string; request?: string | null; count?: string | null }[]
  devices: { request: string; driver: string; pool: string; device: string }[]
}

export interface NodeResourceSlices {
  state: string
  items: {
    name: string; driver: string; pool: string; generation: number; received: number; expected: number
    devices: {
      name: string; type?: string | null; uuid?: string | null; product?: string | null
      memory?: string | null; state: string
    }[]
  }[]
}

export interface K8sNode {
  gpu?: NodeGpu | null
  resourceSlices?: NodeResourceSlices | null
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  /** Ready condition 的 status：True/False/Unknown */
  status?: string | null
  unschedulable?: boolean | null
  roles?: string[] | null
  kubeletVersion?: string | null
  os?: string | null
  arch?: string | null
  kernelVersion?: string | null
  containerRuntimeVersion?: string | null
  osImage?: string | null
  podCidr?: string | null
  internalIp?: string | null
  externalIp?: string | null
  cpuCapacity?: number | null
  memoryCapacity?: number | null
  cpuAllocatable?: number | null
  memoryAllocatable?: number | null
  podsLimit?: number | null
  conditions?: NodeCondition[] | null
  taints?: NodeTaint[] | null
  creationTime?: string | null
  cpuRequestMillicores?: number | null
  memRequestBytes?: number | null
  podCount?: number | null
}

/** 节点 Drain 结果 */
export interface NodeDrainPreview {
  observedAt: string
  workloads: {
    namespace: string
    owner: string
    readyReplicas: number | null
    affectedReady: number
    readinessNote: string | null
    pods: { name: string; emptyDir: boolean; skipReason: string | null; budget: string; action: 'EVICT' | 'SKIP' | 'PDB_BLOCK' | 'BLOCKED' | 'FORCE_DELETE' | 'UNKNOWN' }[]
  }[]
}

export interface NodeDrainResult {
  evicted?: string[] | null
  skipped?: string[] | null
  errors?: string[] | null
}

/** 节点相关事件（节点自身 + 该节点 kubelet 上报，含 Pod 级） */
export interface NodeEvent {
  reason?: string | null
  message?: string | null
  type?: string | null
  count?: number | null
  firstTimestamp?: string | null
  lastTimestamp?: string | null
  /** 涉及对象类型（involvedObject.kind）：Node / Pod / … */
  kind?: string | null
  /** 涉及对象名（involvedObject.name） */
  objectName?: string | null
  /** 涉及对象命名空间 */
  namespace?: string | null
}

/** 节点当前用量（列表页 CPU%/内存%） */
export interface NodeCurrentMetric {
  cpuPercent?: number | null
  memPercent?: number | null
}

// ===== 网络 Calico（集群级，admin；/calico/**）=====

/** K8s condition（Calico CRD status.conditions 项） */
export interface K8sCondition {
  type?: string | null
  status?: string | null
  reason?: string | null
  message?: string | null
  lastTransitionTime?: string | null
}

/** IPPool（projectcalico.org/v3 CRD，集群级；无租户/命名空间维度） */
export interface K8sIpool {
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  /** CIDR（必填），如 10.48.0.0/16 */
  cidr?: string | null
  /** 块前缀长度（null=Calico 默认，v4 通常 26 / v6 122） */
  blockSize?: number | null
  /** 节点选择器（如 projectcalico.org/node==worker） */
  nodeSelector?: string[] | null
  natOutgoing?: boolean | null
  disabled?: boolean | null
  ipv4hierarchicalPortAllocation?: boolean | null
  blocks?: string[] | null
  /** 只读：status.conditions */
  conditions?: K8sCondition[] | null
  creationTime?: string | null
}

export type CalicoSecurityKind = 'globalNetworkPolicy' | 'hostEndpoint'

export interface CalicoMatch {
  nets?: string[]
  selector?: string
  ports?: (number | string)[]
  [key: string]: unknown
}
export interface CalicoPolicyRule {
  action: string
  protocol?: string | number
  source?: CalicoMatch
  destination?: CalicoMatch
  [key: string]: unknown
}
export interface CalicoSecuritySpec {
  namespaceSelector?: string
  serviceAccountSelector?: string
  tier?: string
  order?: number
  selector?: string
  types?: ('Ingress' | 'Egress')[]
  preDNAT?: boolean
  applyOnForward?: boolean
  doNotTrack?: boolean
  ingress?: CalicoPolicyRule[]
  egress?: CalicoPolicyRule[]
  node?: string
  interfaceName?: string
  expectedIPs?: string[]
  profiles?: string[]
  ports?: { name: string; protocol: string; port: number }[]
  [key: string]: unknown
}
export interface CalicoSecurityResource {
  clusterId: string
  name: string
  kind?: string
  apiVersion?: string
  resourceVersion?: string
  creationTime?: string
  managed?: boolean
  readOnlyReason?: string
  labels?: Record<string, string>
  annotations?: Record<string, string>
  spec: CalicoSecuritySpec
}

/** IPPool IPAM 派生汇总（非 CRD，后端算）。计数为 number（后端 long；IPv6 饱和值展示时按量级格式化） */
export interface PoolIpamSummary {
  poolName?: string | null
  cidr?: string | null
  blockSize?: number | null
  capacity?: number | null
  allocated?: number | null
  free?: number | null
  reserved?: number | null
  blockCount?: number | null
}

/** 单个已物化 IPAM 块统计（三态划分 free+reserved+allocated=totalIps） */
export interface IpamBlockStat {
  cidr: string
  node?: string | null
  totalIps?: number | null
  allocated?: number | null
  free?: number | null
  reserved?: number | null
}

/** 单块 per-IP 明细（status 三态；allocated 由 pod.status.podIP 反查） */
export interface IpamIpDetail {
  ip: string
  status: 'free' | 'reserved' | 'allocated'
  podName?: string | null
  podNamespace?: string | null
  node?: string | null
}

/** IPReservation（projectcalico.org/v3 CRD，集群级；spec.reservedCIDRs = CIDR 列表，单 IP = "ip/32"、范围 = "cidr"） */
export interface K8sIpReservation {
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  /** spec.reservedCIDRs：保留 CIDR 列表（单 IP = "ip/32"，范围 = "cidr"） */
  reservedCidrs?: string[] | null
  creationTime?: string | null
}

// ===== BGP* 只读（projectcalico.org/v3 CRD，集群级；view-only，无写入口）=====

/** Secret 引用（BGP 密码；只存引用不存密文） */
export interface BgpSecretKeyRef {
  name?: string | null
  namespace?: string | null
  key?: string | null
}

/** BGPConfiguration spec.service*IPs 单项 */
export interface BgpServiceBlock {
  cidr?: string | null
}

/** BGP community 名称↔值映射项 */
export interface BgpCommunity {
  name?: string | null
  value?: string | null
}

/** 按前缀的宣告配置项 */
export interface BgpPrefixAdvertisement {
  cidr?: string | null
  communities?: string[] | null
}

/** BGPConfiguration（只读；asNumber 为 numorstring → string） */
export interface BgpConfiguration {
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  logSeverityScreen?: string | null
  nodeToNodeMeshEnabled?: boolean | null
  /** numorstring：64512 或 "AS64512" */
  asNumber?: string | null
  listenPort?: number | null
  serviceClusterIPs?: BgpServiceBlock[] | null
  serviceExternalIPs?: BgpServiceBlock[] | null
  serviceLoadBalancerIPs?: BgpServiceBlock[] | null
  communities?: BgpCommunity[] | null
  prefixAdvertisements?: BgpPrefixAdvertisement[] | null
  /** spec.nodeMeshPassword.secretKeyRef */
  nodeMeshPassword?: BgpSecretKeyRef | null
  /** None / NodeIP */
  bindMode?: string | null
  ignoredInterfaces?: string[] | null
  // 新版字段（旧版 Calico 缺席 → null）
  serviceLoadBalancerAggregation?: string | null
  localWorkloadPeeringIPV4?: string | null
  localWorkloadPeeringIPV6?: string | null
  programClusterRoutes?: string | null
  ipv4NormalRoutePriority?: number | null
  ipv6NormalRoutePriority?: number | null
  conditions?: K8sCondition[] | null
  creationTime?: string | null
}

/** BGPPeer（只读；真实 schema：peerIP、nodeSelector 为字符串） */
export interface BgpPeer {
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  node?: string | null
  /** 节点选择器表达式（字符串，非列表） */
  nodeSelector?: string | null
  /** 对端地址，可带端口：10.0.0.1:179 */
  peerIp?: string | null
  asNumber?: string | null
  localAsNumber?: string | null
  peerSelector?: string | null
  keepOriginalNextHop?: boolean | null
  /** Auto / Self / Keep（新版） */
  nextHopMode?: string | null
  /** spec.password.secretKeyRef */
  password?: BgpSecretKeyRef | null
  /** UseNodeIP / None */
  sourceAddress?: string | null
  maxRestartTime?: string | null
  keepaliveTime?: string | null
  numAllowedLocalASNumbers?: number | null
  ttlSecurity?: number | null
  reachableBy?: string | null
  filters?: string[] | null
  localWorkloadSelector?: string | null
  /** Auto / Manual（新版） */
  reversePeering?: string | null
  conditions?: K8sCondition[] | null
  creationTime?: string | null
}

/** BGPFilter 规则单项（v4/v6 共用；展示向扁平化：prefixLength→min/max、communities.values、operations 判别联合） */
export interface BgpFilterRule {
  cidr?: string | null
  prefixLengthMin?: number | null
  prefixLengthMax?: number | null
  /** RemotePeers */
  source?: string | null
  /** 出接口匹配（真实 JSON key = "interface"，Java 保留字故后端字段名 iface） */
  iface?: string | null
  /** Equal / NotEqual / In / NotIn */
  matchOperator?: string | null
  /** eBGP / iBGP */
  peerType?: string | null
  communityValues?: string[] | null
  asPathPrefix?: string[] | null
  priority?: number | null
  /** Accept / Reject */
  action?: string | null
  operations?: BgpFilterOperation[] | null
}

/** BGPFilter 规则操作（判别联合 → 三个互斥字段） */
export interface BgpFilterOperation {
  addCommunity?: string | null
  prependAsPath?: string[] | null
  setPriority?: number | null
}

/** BGPFilter（spec = exportV4/importV4/exportV6/importV6 四条规则列表） */
export interface BgpFilter {
  name: string
  clusterId?: string | null
  labels?: Record<string, string> | null
  exportV4?: BgpFilterRule[] | null
  importV4?: BgpFilterRule[] | null
  exportV6?: BgpFilterRule[] | null
  importV6?: BgpFilterRule[] | null
  conditions?: K8sCondition[] | null
  creationTime?: string | null
}

/** BGP 编辑器下拉候选（/calico/form-options，只读）；Secret 引用按命名空间另走级联接口 */
export interface CalicoFormOption {
  namespaces: string[]
  workloads: WorkloadOption[]
}

/** Secret 引用候选：命名空间 + 名称 + data keys */
export interface SecretRefOption {
  namespace: string
  name: string
  keys: string[]
}

/** 工作负载候选：Deployment / StatefulSet */
export interface WorkloadOption {
  namespace: string
  kind: string
  name: string
}

// ==================== 服务网格 Gateway API（B6） ====================
// 字段名与后端 DTO 一一对应（Jackson 直接序列化），也与 Gateway API v1 的 CRD 字段同名。
// ⚠️ 与 spec（2026-09-15）不同、按 v1.6 CRD 实测修正过的几处：
//   · allowedRoutes 是 { namespaces: { from, selector }, kinds[] }，不是 namespacesFrom/namespaceSelector
//   · listener tls.mode 只有 Terminate / Passthrough
//   · route 的父引用叫 parentRefs，元素是 group/kind/namespace/name/sectionName/port
//   · backendRef 的权重字段是 weight（0–1000000，缺省 1），不是百分比

/** 标签选择器（allowedRoutes.namespaces.selector，结构同 metav1.LabelSelector） */
export interface K8sLabelSelector {
  matchLabels?: Record<string, string> | null
  matchExpressions?: { key?: string | null; operator?: string | null; values?: string[] | null }[] | null
}

/** spec.parametersRef：group/kind/name 必填；namespace 仅在目标为命名空间级资源时给 */
export interface K8sGatewayClassParametersRef {
  group?: string | null
  kind?: string | null
  name?: string | null
  namespace?: string | null
}

/** GatewayClass（gateway.networking.k8s.io/v1，集群级；平台管理面） */
export interface K8sGatewayClass {
  name: string
  controllerName?: string | null
  parametersRef?: K8sGatewayClassParametersRef | null
  description?: string | null
  conditions?: K8sCondition[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

/** listener.tls.certificateRefs[]：缺省 group=core、kind=Secret、namespace=Gateway 所在命名空间 */
export interface K8sGatewayCertRef {
  group?: string | null
  kind?: string | null
  name?: string | null
  namespace?: string | null
}

/** listener.tls：mode 只有 Terminate / Passthrough（HTTPS 固定 Terminate） */
export interface K8sGatewayTls {
  mode?: string | null
  certificateRefs?: K8sGatewayCertRef[] | null
}

/** allowedRoutes.kinds[] */
export interface K8sGatewayRouteGroupKind {
  group?: string | null
  kind?: string | null
}

/** allowedRoutes.namespaces：from ∈ All / Same / Selector / None；from=Selector 时 selector 生效 */
export interface K8sGatewayRouteNamespaces {
  from?: string | null
  selector?: K8sLabelSelector | null
}

/** listener.allowedRoutes：限制哪些 Route 能挂到本 listener */
export interface K8sGatewayAllowedRoutes {
  namespaces?: K8sGatewayRouteNamespaces | null
  kinds?: K8sGatewayRouteGroupKind[] | null
}

/** spec.listeners[] 项 */
export interface K8sGatewayListener {
  name?: string | null
  hostname?: string | null
  port?: number | null
  /** HTTP / HTTPS / TLS / TCP / UDP */
  protocol?: string | null
  tls?: K8sGatewayTls | null
  allowedRoutes?: K8sGatewayAllowedRoutes | null
}

/** spec.infrastructure（parametersRef 未建模，只在 YAML tab 可见） */
export interface K8sGatewayInfrastructure {
  labels?: Record<string, string> | null
  annotations?: Record<string, string> | null
}

/** spec.addresses[] / status.addresses[] */
export interface K8sGatewayAddress {
  type?: string | null
  value?: string | null
}

/** status.listeners[] */
export interface K8sGatewayListenerStatus {
  name?: string | null
  attachedRoutes?: number | null
  supportedKinds?: K8sGatewayRouteGroupKind[] | null
  conditions?: K8sCondition[] | null
}

/** Gateway（gateway.networking.k8s.io/v1，命名空间级、租户域） */
/** ListenerSet（gateway.networking.k8s.io/v1，命名空间级，只读）。owners / platformManaged 由 platform-api 补全 */
export interface K8sListenerSet {
  name: string
  namespace?: string | null
  clusterId?: string | null
  parentNamespace?: string | null
  parentName?: string | null
  listeners?: { name?: string | null; hostname?: string | null; port?: number | null; protocol?: string | null }[] | null
  conditions?: K8sCondition[] | null
  listenerStatuses?: { name?: string | null; attachedRoutes?: number | null; conditions?: K8sCondition[] | null }[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
  /** 平台维护（应用网关端口的 platform-ingress） */
  platformManaged?: boolean | null
  /** 平台维护时每条 listener 的归属；appId 为空 = 分配表里没有（残留） */
  owners?: K8sListenerOwner[] | null
}

export interface K8sListenerOwner {
  listenerName?: string | null
  port?: number | null
  appId?: string | null
  appName?: string | null
  serviceKey?: string | null
  /** APP / MIDDLEWARE：MIDDLEWARE 时 appId = 实例 id、appName = 实例名、serviceKey = 端点 key */
  ownerKind?: 'APP' | 'MIDDLEWARE' | string | null
}

export interface K8sGateway {
  name: string
  namespace?: string | null
  gatewayClassName?: string | null
  listeners?: K8sGatewayListener[] | null
  infrastructure?: K8sGatewayInfrastructure | null
  addresses?: K8sGatewayAddress[] | null
  conditions?: K8sCondition[] | null
  listenerStatuses?: K8sGatewayListenerStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

/**
 * 路由父引用（parentRefs）的 Gateway 候选 —— **窄投影**（后端 `ParentGatewayRefDTO`）。
 *
 * <p>与 {@link K8sGateway} 的区别：只有这四个字段。候选里会包含**平台代管**的
 * `istio-system/external-gateway`（对外网关），而租户对那个命名空间没有任何 K8s 权限 ——
 * 所以后端刻意不回 TLS 引用 / status / addresses。
 */
export interface ParentGatewayRef {
  name: string
  namespace: string
  /** parentRef.sectionName 的候选；空 = 该网关没有具名监听器 */
  listenerNames: string[]
  /** istio.io/waypoint-for 标签值（无则 null）—— 前端据此标 waypoint 后缀 */
  waypointFor: string | null
}

/** Route → 父资源引用（spec.parentRefs[]；HTTP/GRPC/TCP/TLS/UDP 共用） */
export interface K8sRouteParentRef {
  group?: string | null
  kind?: string | null
  namespace?: string | null
  name?: string | null
  /** 目标 Gateway 的 listener 名 */
  sectionName?: string | null
  port?: number | null
}

/** Route → 后端引用（rule.backendRefs[]；weight 0–1000000，缺省 1） */
export interface K8sRouteBackendRef {
  group?: string | null
  kind?: string | null
  name?: string | null
  namespace?: string | null
  port?: number | null
  weight?: number | null
}

/** rule.matches[].path：type ∈ Exact / PathPrefix / RegularExpression */
export interface K8sHrPathMatch {
  type?: string | null
  value?: string | null
}

/** rule.matches[].headers[] / queryParams[]：type ∈ Exact（缺省）/ RegularExpression */
export interface K8sHrValueMatch {
  type?: string | null
  name?: string | null
  value?: string | null
}

/** rule.matches[] 项（四维 AND） */
export interface K8sHrMatch {
  path?: K8sHrPathMatch | null
  method?: string | null
  headers?: K8sHrValueMatch[] | null
  queryParams?: K8sHrValueMatch[] | null
}

/** 头操作：set / add / remove */
export interface K8sHrHeaderFilter {
  set?: { name?: string | null; value?: string | null }[] | null
  add?: { name?: string | null; value?: string | null }[] | null
  remove?: string[] | null
}

/** 路径重写：type=ReplaceFullPath 配 replaceFullPath；ReplacePrefixMatch 配 replacePrefixMatch */
export interface K8sHrPathModifier {
  type?: string | null
  replaceFullPath?: string | null
  replacePrefixMatch?: string | null
}

/** RequestRedirect（statusCode 仅 301/302，缺省 302） */
export interface K8sHrRequestRedirect {
  scheme?: string | null
  hostname?: string | null
  path?: K8sHrPathModifier | null
  port?: number | null
  statusCode?: number | null
}

/** URLRewrite（hostname 与 path 至少给一个） */
export interface K8sHrUrlRewrite {
  hostname?: string | null
  path?: K8sHrPathModifier | null
}

/** RequestMirror（backendRef 无 weight —— 这里是 BackendObjectReference） */
export interface K8sHrRequestMirror {
  backendRef?: K8sRouteBackendRef | null
  percent?: number | null
}

/** filter.extensionRef（group/kind/name 三者都必填） */
export interface K8sHrExtensionRef {
  group?: string | null
  kind?: string | null
  name?: string | null
}

/**
 * rule.filters[] 项。已建模 6 种 type；`CORS` / `ExternalAuth` 未建模 —— 后端 fetch-overlay
 * 会按 type 保留整个元素，前端只在 YAML tab 里看得到它们。
 */
export interface K8sHrFilter {
  type?: string | null
  requestHeaderModifier?: K8sHrHeaderFilter | null
  responseHeaderModifier?: K8sHrHeaderFilter | null
  requestRedirect?: K8sHrRequestRedirect | null
  urlRewrite?: K8sHrUrlRewrite | null
  requestMirror?: K8sHrRequestMirror | null
  extensionRef?: K8sHrExtensionRef | null
}

/**
 * rule。name/matches/filters/backendRefs 已建模；
 * timeouts / retry / sessionPersistence 未建模 → 后端 fetch-overlay 原样保留（YAML tab 可见）。
 */
export interface K8sHrRule {
  name?: string | null
  matches?: K8sHrMatch[] | null
  filters?: K8sHrFilter[] | null
  backendRefs?: K8sRouteBackendRef[] | null
}

/** status.parents[] 项（5 类 Route 共用：HTTP/GRPC/TCP/TLS/UDP） */
export interface K8sRouteParentStatus {
  parentRef?: K8sRouteParentRef | null
  controllerName?: string | null
  conditions?: K8sCondition[] | null
}

/** HTTPRoute（gateway.networking.k8s.io/v1，命名空间级、租户域） */
export interface K8sHttpRoute {
  name: string
  namespace?: string | null
  parentRefs?: K8sRouteParentRef[] | null
  hostnames?: string[] | null
  rules?: K8sHrRule[] | null
  parentStatuses?: K8sRouteParentStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

// ---------- GRPCRoute（骨架同 HTTPRoute，差异在 matches 与 filters）----------

/** gRPC 方法匹配：service/method 是服务名与方法名，不含斜杠前缀 */
export interface K8sGrpcMethodMatch {
  type?: string | null
  service?: string | null
  method?: string | null
}

/** gRPC 请求头（metadata）匹配 */
export interface K8sGrpcHeaderMatch {
  type?: string | null
  name?: string | null
  value?: string | null
}

/** rule.matches[] 项：只有 method 与 headers（无 path、无 queryParams） */
export interface K8sGrpcMatch {
  method?: K8sGrpcMethodMatch | null
  headers?: K8sGrpcHeaderMatch[] | null
}

/** rule.filters[] 项：只有 4 种 type（无 RequestRedirect / URLRewrite） */
export interface K8sGrpcFilter {
  type?: string | null
  requestHeaderModifier?: K8sHrHeaderFilter | null
  responseHeaderModifier?: K8sHrHeaderFilter | null
  requestMirror?: K8sHrRequestMirror | null
  extensionRef?: K8sHrExtensionRef | null
}

export interface K8sGrpcRule {
  name?: string | null
  matches?: K8sGrpcMatch[] | null
  filters?: K8sGrpcFilter[] | null
  backendRefs?: K8sRouteBackendRef[] | null
}

/** GRPCRoute（自 Gateway API v1.1 GA，单挂 v1） */
export interface K8sGrpcRoute {
  name: string
  namespace?: string | null
  parentRefs?: K8sRouteParentRef[] | null
  hostnames?: string[] | null
  rules?: K8sGrpcRule[] | null
  parentStatuses?: K8sRouteParentStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

// ---------- L4 路由（TCP / TLS / UDP）----------

/**
 * L4 路由的一条规则：只有 name + backendRefs。
 * ⚠️ 没有 matches —— L4 不做七层匹配；TLSRoute 的 SNI 匹配在 spec.hostnames（见 K8sTlsRoute），
 * 不是旧实验 API 的 rules[].matches[].sniHostname（Gateway API 所有 v1.x 版本都没有它）。
 */
export interface K8sL4RouteRule {
  name?: string | null
  backendRefs?: K8sRouteBackendRef[] | null
}

/** TCPRoute（CRD 版本 v1 / v1alpha2 由后端按集群 capability 分派；rules 在 CRD 里 maxItems=1） */
export interface K8sTcpRoute {
  name: string
  namespace?: string | null
  parentRefs?: K8sRouteParentRef[] | null
  rules?: K8sL4RouteRule[] | null
  parentStatuses?: K8sRouteParentStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

/** UDPRoute（与 TCPRoute 同构） */
export interface K8sUdpRoute {
  name: string
  namespace?: string | null
  parentRefs?: K8sRouteParentRef[] | null
  rules?: K8sL4RouteRule[] | null
  parentStatuses?: K8sRouteParentStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

/** TLSRoute（比 TCP/UDP 多 hostnames，即 SNI 匹配） */
export interface K8sTlsRoute {
  name: string
  namespace?: string | null
  parentRefs?: K8sRouteParentRef[] | null
  /** SNI 名（空 = 匹配全部 SNI） */
  hostnames?: string[] | null
  rules?: K8sL4RouteRule[] | null
  parentStatuses?: K8sRouteParentStatus[] | null
  creationTime?: string | null
  labels?: Record<string, string> | null
}

/**
 * 服务网格探测结果（/mesh/status）。hasGatewayApi=false 是模块的硬门禁（create 禁用 + 横幅提示）；
 * hasIstio / istioAmbient 是信息性展示。
 */
export interface MeshStatus {
  hasIstio: boolean
  istioAmbient: boolean
  hasGatewayApi: boolean
  gatewayApiVersions: string[]
}

/** 拓扑里的一个节点。⚠️ id = `命名空间/工作负载` —— 同名 workload 跨命名空间很常见，
 *  只存 workload 名会把两条边粘成一个节点。 */
export interface MeshTopologyNode {
  id: string
  namespace: string
  workload: string
  /** 外部网关（istio-system 里那些）：它是"外部入口"，画得跟业务节点不一样 */
  gateway: boolean
  /** waypoint 代理本身。默认随中转边一起隐藏；勾「显示 waypoint」后弱化显示 */
  waypoint?: boolean
}

/** 拓扑里的一条边。⚠️ p95Ms 为 null = 窗口内没有延迟样本，UI 要显示「—」而不是 0。 */
export interface MeshTopologyEdge {
  source: string
  target: string
  /** `L7` = 有请求数/响应码/延迟；`L4` = 只有连接与字节（没有错误率、没有请求延迟）。 */
  level: 'L7' | 'L4'
  rps: number
  /** 5xx / 总量，0..1。仅 L7 有意义。 */
  errorRate: number
  p95Ms?: number | null
  /** L4 的流量口径：字节/秒。仅 L4 边，或同一对端点也有 L4 流量的 L7 边。 */
  bytesPerSec?: number | null
  /** ztunnel 记的 waypoint 中转连接（一端是 waypoint）。默认隐藏，勾「显示 waypoint」才画 */
  waypointHop?: boolean
}

export interface MeshTopology {
  nodes: MeshTopologyNode[]
  edges: MeshTopologyEdge[]
  windowSeconds: number
  /** ⚠️ false = 这个集群**没在采集**网格指标，不是"没有流量"。两种空态文案不同。 */
  meshMetricsAvailable: boolean
}

/**
 * 审计日志行（S0.1）。没有单条详情端点：列表即返回全部字段，详情为行展开。
 */
export interface AuditLog {
  viewType?: string | null
  accessMode?: string | null
  executionIdentity?: string | null
  requestId?: string | null
  executionId?: string | null
  id: number
  occurredAt: string
  actorUsername: string
  actorDisplayName?: string | null
  tenantId?: string | null
  clusterId?: string | null
  namespace?: string | null
  /** 写操作 = 动作码（<resource>:<verb>）；DENIED = 被拒的权限码 */
  action?: string | null
  targetName?: string | null
  result: 'SUCCESS' | 'FAILED' | 'DENIED'
  errorCode?: string | null
  errorMsg?: string | null
  /** 仅 DENIED 有值 */
  httpMethod?: string | null
  /** 仅 DENIED 有值 */
  requestPath?: string | null
  clientIp?: string | null
  userAgent?: string | null
  /** 仅写操作有值 */
  durationMs?: number | null
}

/**
 * 审计列表查询：筛选 + 游标分页（游标 = 上一页最后一条的 occurredAt + id）。
 */
export interface AuditQuery {
  accessMode?: string | null
  requestId?: string | null
  executionId?: string | null
  from?: string | null
  to?: string | null
  actorUsername?: string | null
  clusterId?: string | null
  namespace?: string | null
  result?: string | null
  action?: string | null
  cursorOccurredAt?: string | null
  cursorId?: number | null
  limit?: number
}

/**
 * 凭据（S0.2）。**本类型不含凭据内容** —— 后端永不回显，只有 hasSecret（有没有配）
 * 与 fingerprint（哪一份）两种派生形态。加字段前先读后端 spec 的「永不回显」一节。
 */
export interface CredentialView {
  id: string
  name: string
  /**
   * GIT / HARBOR（镜像仓库）/ DOCKERHUB（**私有** Docker Hub：用户名 + PAT）。
   * 公共镜像的来源是平台的**内置档**，不走凭据表 —— 所以这里的 DOCKERHUB 专指私有仓库
   */
  type: 'GIT' | 'HARBOR' | 'DOCKERHUB'
  /** host 基址 */
  endpoint: string
  /** endpoint 归一后的 host[:port]（后端算好，前端别再自己解析） */
  host: string
  /**
   * 这条连接固定的 Harbor 项目（平台建的租户 robot 才有，如 platform / t-xxx）。
   * 浏览根层每一行项目对应一条 robot，点进去要换成**那个项目自己的**凭据。
   */
  project?: string | null
  /** BASIC = 用户名+密码/令牌；NONE = 匿名（无凭据，出站不带 Authorization 头） */
  authType: 'BASIC' | 'NONE'
  hasSecret: boolean
  /** 明文认证字段 JSON 的 SHA-256 前 16 位 */
  fingerprint?: string | null
  description?: string | null
  enabled: boolean
  /**
   * 1 = 允许在流水线里使用（**默认 0/关**）。它不是凭据内容，可以回显（就是个开关）。
   * ⚠️ 2026-10-30 起按归属隔离：只有**本租户**的流水线能引用它；
   * 平台级连接只有管理员看得见、用得上（平台级只剩内置 Docker Hub 对所有人可见）
   */
  usableByPipelines?: number | null
  /** 上次测试通过的时刻；测失败不改它 */
  lastVerifiedAt?: string | null
  /** 上次测试的失败原因；成功则 null */
  lastVerifyError?: string | null
  /** 归属租户；null = 平台级 */
  tenantId?: string | null
  /** 租户名（列表展示用；平台级为 null） */
  tenantName?: string | null
  /** MANUAL / HARBOR（Harbor 自动维护，页面只读） */
  source?: 'MANUAL' | 'HARBOR'
  createdAt?: string | null
  updatedAt?: string | null
}

/**
 * 新建凭据。`authType=BASIC` 时 username / secret 必填；
 * **`NONE`（匿名）时两者都必须为空**（后端会拒掉「匿名 + 带凭据」）。
 */
export interface CredentialCreateBody {
  name: string
  type: 'GIT' | 'HARBOR' | 'DOCKERHUB'
  endpoint: string
  authType: 'BASIC' | 'NONE'
  username?: string
  secret?: string
  description?: string | null
  enabled?: boolean
  /** 允许在流水线里使用（默认关）。⚠️ 连接按归属隔离：只有**本租户**的流水线能引用它 */
  usableByPipelines?: boolean
}

/** 更新凭据。username / secret **留空 = 保持不变**；authType 变更时必须重填。 */
export interface CredentialUpdateBody {
  id: string
  name: string
  type: 'GIT' | 'HARBOR' | 'DOCKERHUB'
  endpoint: string
  authType: 'BASIC' | 'NONE'
  username?: string | null
  secret?: string | null
  description?: string | null
  enabled?: boolean
  /** 留空 = 保持不变（后端把 undefined 当"不动"，避免只改描述的一次保存悄悄撤销授权）；要关掉就显式传 false */
  usableByPipelines?: boolean
}

/** 测试连接结果。suggestedUrl 非空 = 「对端要求改用这个地址」，要提供一键填入。 */
export interface CredentialTestResult {
  ok: boolean
  message: string
  suggestedUrl?: string | null
}

/**
 * 浏览页「连接下拉」的窄投影（S3.1）。**只有四个字段** —— 不是 `/credential/list` 的复用，
 * 那个要平台管理员的码，租户进页面就会 403。
 */
export interface RegistryConnectionView {
  id: string
  name: string
  type: string
  endpoint: string
}

/**
 * 镜像仓库页左栏的一行。一个 host[:port]（内置档 id 是 builtin:dockerhub）。
 * 后端把「安装记录 ∪ 凭据行 ∪ 内置档」聚合好，前端不再做任何推导。
 */
export interface RegistryWarehouse {
  id: string
  host: string
  kind: 'HARBOR' | 'DOCKER'
  origin: 'INSTALLED' | 'CREDENTIAL' | 'BUILTIN'
  displayName: string
  clusterId?: string | null
  exposeMode?: string | null
  connectionCount: number
  projectCount: number
  health: 'OK' | 'ERROR'
  componentIssue?: string | null
  componentWarning?: string | null
  message?: string | null
}

/** 浏览结果的一节面包屑。path 是累积路径，点击即回到该层。 */
export interface RegistryCrumb {
  label: string
  path: string[]
}

/** 一个节点。details 的标签**就是表格的列头** —— 列由后端决定，前端不写死。 */
export interface RegistryNode {
  name: string
  hasChildren: boolean
  /** 非空 = 这一行可「复制镜像地址」 */
  copyText?: string | null
  details: { label: string; value: string }[]
  /** 归属标记：Harbor 根层的项目是「公开读」还是「租户」；其它层级没有 */
  badge?: string | null
}

export interface RegistryBrowseResult {
  breadcrumb: RegistryCrumb[]
  children: RegistryNode[]
}

/**
 * 一条镜像候选（S3.1 增补）。`value` = 要填进输入框的**完整串**，前端整段替换、不做拼接；
 * `connectionName` = 它来自哪条连接，**只用于展示**。
 *
 * <p>一次输入可能同时问多条连接（无 host 时），所以必须能分辨来源 ——
 * 而「是哪个连接」是唯一无法从候选串里推出来的信息。
 * 两条连接返回同一个 value 是可能的（同 endpoint 的两条连接），但下拉由 el-autocomplete
 * 自己渲染、按 index 建 key，所以不会重复 key。若将来改成自己写 `v-for` 渲染候选，
 * key 要用 `value + '|' + connectionName`。
 */
export interface RegistrySuggestItem {
  value: string
  connectionName: string
  digest?: string | null
}

export interface RegistrySuggestResponse {
  items: RegistrySuggestItem[]
}





// ===================== CI（流水线，S3.5 第 ① 片）=====================

/** 一个节点的表单字段。**由后端 schema 驱动** —— 前端不写死任何节点的字段清单。 */
export interface PipelineNodeField {
  key: string
  label: string
  type: 'TEXT' | 'TEXTAREA' | 'SELECT' | 'IMAGE' | 'BOOLEAN' | 'NUMBER'
  required: boolean
  placeholder?: string | null
  help?: string | null
  defaultValue?: string | null
  options?: { value: string; label: string }[] | null
  /** 收在属性面板的「高级」里（常态不用填、但排障时必须能填的字段，例如代理） */
  advanced?: boolean
  /** 只对 `NUMBER` 有意义：**固定**跟在输入框后面的单位（如 `Mi`）。
   *  ⚠️ 单位由后端给，用户只填数字 —— 让用户写单位最后会出现 `2G`/`2GB`/`2048` 三种写法 */
  unit?: string | null
}

/** 语言预设。**只是默认值** —— 选它只换下面几个框里的内容，不锁死任何字段。 */
export interface BuildPreset {
  key: string
  label: string
  image: string
  command: string
}

/** `/pipeline/node-types` 的一项（透传自 k8s-server 的节点注册表）。 */
export interface PipelineNodeType {
  type: string
  /** 画布与面板上的显示名（后端节点自己声明的） */
  label: string
  /** 一句话说明「这个节点是干嘛的」，节点面板上显示 */
  description: string
  fields: PipelineNodeField[]
  presets: BuildPreset[]
  /** Element Plus 图标名 */
  icon: string
  /** 配色**语义名**（success / accent / warning / info / danger）—— 到 CSS 才落成具体色值，
   *  这样浅色与暗色两套主题各自取自己的色 */
  accent: string
  /** 卡片副标题取哪几个字段的值（按顺序用 ` · ` 连） */
  summaryFields: string[]
}

export interface PipelineCanvasNode {
  /** **身份**：进 Tekton 的 task 名，也是日志与运行状态的键（前端生成，形如 `git-l8x31`） */
  id: string
  type: string
  /** **显示名**（用户起的，可中文、可空）。空 = 各处退回显示 `id`。
   *  ⚠️ 它不参与任何键：改名字不动集群对象名，也不会让旧运行的日志对不上 */
  name?: string | null
  config: Record<string, string>
  /** 画布上的**显示坐标**（纯展示，渲染器不看它）。
   *  ⚠️ 必须存下来：不存就等于「每次打开都换一张图」，用户手摆的布局白摆。
   *  老画布没有它 → 退回自动排布 */
  position?: { x: number; y: number } | null
  /** **失败也继续**：`'continue'` = 这一节点失败不阻断它的下游（Tekton 的 `task.onError`）。
   *  不写 = 照常失败（它挂了，下游全部跳过）。
   *  ⚠️ 取值与后端 `PipelineRenderer.CONTINUE` 成对 —— 改要同时改 */
  onError?: string | null
  /** **收尾执行**：true = 挪进 Tekton 的 `finally[]`。
   *  ⚠️ 收尾节点**不参与顺序**（既不能连线，也不能写 runAfter）—— 它们同时开跑 */
  finallyTask?: boolean | null
  /** 收尾节点的**执行时机**：`'always'`（不写）/ `'failed'` / `'succeeded'`。
   *  只在 `finallyTask` 为 true 时有意义。
   *  ⚠️ 与后端 `PipelineRenderer.WHEN_*` 三个常量成对 —— 改要同时改 */
  finallyWhen?: string | null
}

/** 运行控制那一小包（属性面板 → 编辑器的 patch）。
 *  ⚠️ 走 patch 而不是让面板直接改 `data`：勾上「收尾执行」要**顺手摘掉它的连线**，
 *  那个副作用只有编辑器做得了（面板不持有 edges）。 */
export interface PipelineRunControlPatch {
  onError?: string
  finallyTask?: boolean
  finallyWhen?: string
}

export interface PipelineCanvasEdge {
  from: string
  to: string
}

export interface PipelineCanvas {
  nodes: PipelineCanvasNode[]
  edges: PipelineCanvasEdge[]
}

/** 流水线**定义**（平台自己的表；集群里不留 Pipeline 对象）。 */
/**
 * 分页结果（后端 `com.coding.common.models.page.PageResult`）：所有走 PageHelper 的分页查询都回这个形状。
 * items = 当前页数据，total = 总条数。不分页的调用方也回它（items=全量、total=全量条数）。
 */
export interface PageResult<T> {
  items: T[]
  total: number
}

export interface PipelineBuildRef {
  nodeId: string
  revision: string
  kind?: string
}

/** 流水线列表的当前任务统计。三种状态互斥，单个任务可以直接跳转到运行详情。 */
export interface PipelineActivity {
  id: string
  runningCount: number
  waitingDeployCount: number
  deployingCount: number
  activeRunName?: string | null
  lastBuildRefs?: PipelineBuildRef[]
}

export interface Pipeline extends Partial<PipelineActivity> {
  clusterId?: string
  /** 集群名（列表跨集群展示用；集群已删除时为空，展示退回 clusterId） */
  clusterName?: string | null
  namespace?: string
  name: string
  description?: string | null
  /** 画布 JSON：`{nodes, edges}` —— 流水线的唯一真相源 */
  canvasJson?: string | null
  createdBy?: string | null
  createdAt?: string | null
  updatedAt?: string | null
}

export interface PipelineRemoteRefs {
  branches: string[]
  tags: string[]
}

export interface PipelineServiceTarget {
  nodeId: string
  serviceKey: string
}

export interface PipelineDeployTarget {
  appId: string
  targets: PipelineServiceTarget[]
  /** 仅本次发布填写的补充说明，Git 提交信息由服务端生成。 */
  note?: string
}

export type PipelineDynamicTagSource = 'time' | 'git-sha' | 'run-id'

/** 键为画布节点 id。缺省沿用节点配置，显式空 revision 选择仓库默认分支。 */
export interface PipelineRunParameters {
  revisionOverrides?: Record<string, string>
  mavenProfiles?: Record<string, string>
  skipTests?: Record<string, boolean>
  imageTags?: Record<string, string>
  /** 同一节点只能指定动态来源或固定值之一。 */
  imageTagSources?: Record<string, PipelineDynamicTagSource>
  /** 旧版只有单个节点与服务，读取历史时仍需兼容。 */
  autoDeploy?: PipelineDeployTarget | (PipelineServiceTarget & { appId: string; note?: string })
}

/** 一次运行。**归档后集群对象就没了，库是运行历史的唯一来源**。 */
export interface PipelineRun {
  parametersJson?: string | null
  deployStatus?: 'WAITING' | 'DEPLOYING' | 'SUCCEEDED' | 'FAILED' | 'SKIPPED' | null
  deployMessage?: string | null
  deployExecutionId?: number | null
  artifactsJson?: string | null
  tenantId?: string | null
  id: string
  pipelineId: string
  clusterId: string
  namespace: string
  /** 集群里的 PipelineRun 名，也是归档幂等键 */
  runName: string
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'TIMEOUT' | string
  reason?: string | null
  triggeredBy?: string | null
  startTime?: string | null
  completionTime?: string | null
  /** 每个节点的状态与耗时快照（`节点=状态` 逗号分隔），归档时抓下来的 */
  stepsJson?: string | null
  /**
   * 本次运行各 git 节点解析出的源码信息（JSON 数组字符串，形状见 {@link PipelineSourceRef}）。
   * 触发时解析，归档时补充实际检出的提交标题和正文。
   * 老运行没有这个字段（能力上线前的运行）。
   */
  sourceJson?: string | null
  /** 触发那一刻的画布 JSON —— 历史运行详情画**它**，不是画今天的流水线。
   *  ⚠️ 列表接口（run/list）**不带**这个字段（几十条记录不该每条都背着画布），详情走 run/get */
  canvasJson?: string | null
  /** 归档那一刻抓下来的 PipelineRun YAML（对象随后被删，这是「当年跑的是什么」的唯一存续形式）。
   *  同样只在 run/get 里带 */
  runYaml?: string | null
  /** 重试来源运行 id；null = 首跑 */
  parentRunId?: string | null
  /** 同一条重试链的第几次尝试；首跑 = 1 */
  attemptNo?: number | null
  /** 用户点的那个断点（画布节点 id） */
  retryFromNode?: string | null
  /** 本次运行屏蔽的节点（JSON 数组字符串，闭包展开后） */
  maskedNodesJson?: string | null
  /** 重试时沿用的节点（JSON 数组字符串） */
  reusedNodesJson?: string | null
  /** 本次运行（链）使用的共享工作区 PVC 名 */
  workspacePvc?: string | null
  createdAt?: string | null
}

/**
 * 一个 git 节点的源码信息 —— **触发前预览**与**运行详情**共用（后端 PipelineSourceRefDTO 的镜像）。
 *
 * ⚠️ sha 是**完整 40 位**：它同时是「钉住」的入参，短 sha 不能唯一确定提交，不能拿来 pin。
 * `error` 非空 = 这条节点没解析出来（仓库不可达 / 分支不存在），但**不影响运行**。
 */
export interface PipelineSourceRef {
  /** 画布节点 id（= Tekton task 名） */
  nodeId: string
  repo: string
  /** 用户填的分支/标签；空 = 默认分支 */
  revision?: string | null
  /** branch / tag / default / pinned */
  kind?: string | null
  sha?: string | null
  shortSha?: string | null
  subject?: string | null
  /** Git 节点在构建归档时采集的提交说明，旧记录可能没有。 */
  message?: string | null
  author?: string | null
  committedAt?: string | null
  /** 对比基线：同一节点、仓库、分支或标签最近一次成功运行的 sha，没有则为父提交 */
  baseSha?: string | null
  /** last-success / parent / none */
  baseKind?: string | null
  /** 基线来自哪次运行（last-success 时有） */
  baseRunName?: string | null
  /**
   * 变更文件清单 —— **只有 `withDiff` 的请求才有**（拉整棵快照，慢）。
   * 触发时落库的 `source_json` 里没有这个字段，历史运行要看时走 `/pipeline/run/diff` 现算。
   */
  files?: PipelineFileChange[] | null
  /** 变更文件**总数**（可能大于 `files.length`） */
  fileCount?: number
  /** 全部变更的新增行数 */
  additions?: number
  /** 全部变更的删除行数 */
  deletions?: number
  /** 文件太多，`files` 只给了前 N 个 */
  truncated?: boolean
  /** sha 拿到了、但提交标题/基线不可用时的原因 */
  warning?: string | null
  /** 这条节点没解析出来的原因 */
  error?: string | null
}

/** 一个变更文件（`git diff --name-status` 的等价物 + 增删行数）。 */
export interface PipelineFileChange {
  /** 文件路径（删除的是被删的那个路径） */
  path: string
  /** A 新增 / M 修改 / D 删除 / R 改名 / C 复制 */
  status: string
  /** 改名/复制时的原路径 */
  oldPath?: string | null
  additions: number
  deletions: number
  /** 二进制文件：数不出行数，界面显示「二进制」 */
  binary: boolean
}

/**
 * 单个文件的补丁正文（点开清单里某一行才取）。
 *
 * ⚠️ 与清单分开取：一个大文件的补丁可能几百 KB，没人点就不该下。
 * `text` 是 unified diff（`@@ … @@` 开头）；二进制文件没有正文，只有 `binary=true`。
 */
export interface PipelineFilePatch {
  path: string
  text?: string | null
  /** 行数超上限，只给了前一部分 */
  truncated: boolean
  binary: boolean
  /** 取不到补丁的原因（仓库不可达 / 连接不可用 / 自建源不许按 sha 取） */
  error?: string | null
}

/** 「这个集群能不能跑 CI」—— Tekton 与可动态供应的 StorageClass 缺一不可（spec §9）。 */export interface PipelineCapability {
  available: boolean
  warning?: string | null
  /** 不可用时**一定有**原因：不然用户只看到「功能没了」 */
  reason?: string | null
  /** 构建缓存的状态；null = 没问（没给命名空间）或没探到 —— 前端显示「—」，不当作"不可用" */
  cache?: PipelineCacheStatus | null
}

/** 构建缓存：每个命名空间一块长期卷，构建节点的依赖缓存挂在它上面（跑完不删）。 */
export interface PipelineCacheStatus {
  /** 现在挂得上吗 —— 决定下次运行会不会用上缓存 */
  ready: boolean
  /** 那块卷在不在。存在却没 ready = 建了却绑不上（存储不支持共享卷 RWX） */
  exists: boolean
  claimName: string
  capacity: string
  /** ready=false 时的一句人话 */
  reason?: string | null
  /** 集群前提那句话说清实际值，例如「Tekton coschedule = pipelineruns」 */
  prerequisite?: string | null
  /** 前提满足吗。不满足时 ready 一定为 false，但卷可能好好地在那儿 —— 两件事分开显示 */
  prerequisiteOk?: boolean
}

/** 一次运行里一个节点**现在**的落点（k8s-server 解析的 Tekton run → TaskRun → Pod）。 */
export interface PipelineStepRef {
  nodeName: string
  status: string
  podName?: string | null
  containers?: string[]
  /** Tekton 对这个节点失败的解释；没失败 / Tekton 没给就是 null */
  message?: string | null
}

/** 一次运行的重试计划 —— **按钮能不能点、点了会跑哪些，全看它**（后端算，前端不重算断点） */
export interface PipelineRetryPlan {
  retryable: boolean
  reason?: string | null
  /** 可以作为重试起点的节点（普通断点 + 没跑成的收尾节点） */
  retryableNodes: string[]
  /** 点普通断点时**会执行**的节点（所有断点的子树之并） */
  runNodeIds: string[]
  /** 沿用（上次成功、本次不跑）的节点 */
  reusedNodeIds: string[]
  /** 节点 id → 不能点的原因 */
  blocked: Record<string, string>
}

/** 一块「待重试工作区」（失败运行留下的平台工作区 PVC） */
export interface PipelineRetryWorkspace {
  name: string
  runName?: string | null
  createdAt?: string | null
  retainUntil?: string | null
  sizeBytes: number
}

export interface PipelineRetryWorkspaces {
  count: number
  totalBytes: number
  items: PipelineRetryWorkspace[]
  /** 删除请求已受理，等待 Kubernetes 释放的卷，不计入上面的数量与容量。 */
  deletingCount?: number
}

/**
 * 一次运行的日志，**给"跟着看"用的形状**。
 *
 * ⚠️ `cursor` 是**服务端**的增量游标（k8s 的时间戳前缀与边界去重都在那边处理完了）——
 * 前端只管把 `text` 接上去、把 `cursor` 原样带回来，不要自己去解析时间戳。
 * `cursor === null`（或 `live === false`）表示"这一份是全量、没法增量"：整段替换并停止轮询。
 */
export interface PipelineRunLog {
  text: string
  cursor?: string | null
  live: boolean
}

/** 可在流水线里引用的连接（**窄投影**：只有身份与地址）。 */
export interface PipelineConnection {
  id: string
  name: string
  endpoint: string
  /** 租户镜像项目名（Harbor 自动凭据才有；手工凭据为 null） */
  project?: string | null
  /** 仅平台托管仓库可能返回组件不可用原因。 */
  componentIssue?: string | null
  componentWarning?: string | null
}

// ---------- S2.2.4 通知方式 ----------

/** 通知方式（平台实体）。config 里的密码字段后端**不回传**（已摘除）。 */
export interface NotificationChannel {
  id: string
  code: string
  name: string
  /** EMAIL（本轮唯一） */
  type: string
  /** JSON 串；不含 passwordEnc */
  config?: string | null
  tenantId?: string | null
  isDefault?: boolean
  enabled?: boolean
  createdAt?: string | null
  updatedAt?: string | null
}

/** 规则编辑页的候选（窄投影：**不含** SMTP 连接配置，租户管理员也能拿到） */
export interface NotificationChannelOption {
  code: string
  name: string
  isDefault?: boolean
  tenantId?: string | null
}

export interface NotificationChannelRequest {
  code: string
  name: string
  type: string
  config: Record<string, string>
  tenantId?: string | null
  isDefault?: boolean
  enabled?: boolean
}

// ---------------- 中间件商店 ----------------

export interface MiddlewareMode {
  mode: string
  label: string
  minReplicas: number
  /** 非空 = 该形态节点数固定，表单只读（单节点/单实例） */
  fixedReplicas?: number | null
  /** 节点数在该形态下的含义（主分片数 / 数据节点数 / Broker 数 ...） */
  replicasLabel?: string | null
  help?: string | null
}

/** 商店卡片：固定清单的一项 + 本集群 Operator 状态与实例数 */
export interface MiddlewareOperatorResources {
  releaseNamespace: string
  releaseName: string
  requiredCrds: string[]
  releaseState: 'PRESENT' | 'MISSING' | 'UNKNOWN'
}

export interface MiddlewareCatalogItem {
  operatorResources?: MiddlewareOperatorResources
  code: string
  name: string
  description?: string | null
  modes: MiddlewareMode[]
  /** 平台支持的可选版本（第一项为默认）；空 = 版本固定，表单不展示 */
  versions: string[]
  /** true = chart 安装（如 Nacos），不需要 Operator */
  chartBacked: boolean
  operatorInstalled: boolean
  /** 安装或升级已完成，要求全部副本就绪。 */
  operatorReady: boolean
  /** 是否允许创建实例。兼容没有该字段的旧服务。 */
  operatorAvailable?: boolean
  chartVersion?: string | null
  /** 集群里实际安装的 chart 版本（读不到为 null） */
  installedChartVersion?: string | null
  /** 已安装且版本与平台目录不一致 */
  upgradeAvailable?: boolean
  operatorMessage?: string | null
  instanceCount: number
}

export type MiddlewareExposeMode = 'NONE' | 'GATEWAY' | 'NODEPORT'

/** 中间件对外访问：unsupportedReason 非空 = 整个实例不支持；gatewayUnavailableReason 非空 = 网关方式当前不可用 */
export interface MiddlewareExpose {
  unsupportedReason?: string | null
  gatewayUnavailableReason?: string | null
  /** 实例没开鉴权（Milvus）：开启前要二次确认 */
  unauthenticated: boolean
  endpoints: MiddlewareExposeEndpoint[]
}

export interface MiddlewareExposeEndpoint {
  key: string
  label: string
  /** 集群内 Service:端口 */
  target: string
  /** 走网关时的协议 HTTP / TCP（由端点决定） */
  protocol: string
  mode: MiddlewareExposeMode
  /** 网关端口或 nodePort；NONE 为空 */
  port?: number | null
  /** 只在 GATEWAY 时有；null = 状态未知 */
  programmed?: boolean | null
  conflicted?: boolean | null
  reason?: string | null
}

export interface MiddlewareConnection {
  instanceName: string
  namespace: string
  endpoints: { label: string; value: string }[]
  credentials: { label: string; value: string }[]
  note?: string | null
}

export interface MiddlewareInstanceDetail {
  instance: MiddlewareInstance
  spec: Record<string, any>
  connection?: MiddlewareConnection | null
  live?: MiddlewareInstanceLive | null
  liveError?: string | null
}

/** ES 的一个索引（`_cat/indices` 的一行）。平台只浏览 + 整个删除，不改结构 */
export interface EsIndexSummary {
  name: string
  health?: string | null
  status?: string | null
  primaries?: number | null
  replicas?: number | null
  docs?: number | null
  storeSize?: string | null
  createdAt?: string | null
}

/** 索引结构：三段都是后端格式化好的 JSON 文本，直接喂只读块 */
export interface EsIndexDetail {
  name: string
  mapping: string
  settings: string
  aliases: string
}

export interface MiddlewareInstanceLive {
  kind?: string | null
  name?: string | null
  apiVersion?: string | null
  createdAt?: string | null
  yaml?: string | null
  pods: { name: string; phase?: string | null; ready: boolean; readyText?: string | null; restarts: number; node?: string | null; createdAt?: string | null }[]
  pvcs: { name: string; phase?: string | null; capacity?: string | null; storageClass?: string | null; createdAt?: string | null }[]
  services: { name: string; type?: string | null; clusterIp?: string | null; ports?: string | null }[]
  workloads: { kind: string; name: string; apiVersion?: string | null; desiredReplicas?: number | null; readyReplicas?: number | null; images?: string | null; createdAt?: string | null }[]
  secrets: { name: string; type?: string | null; keys?: string | null; createdAt?: string | null }[]
  relatedCrs: { kind: string; name: string; apiVersion?: string | null; createdAt?: string | null; yaml?: string | null }[]
  /** 未能读取的附属资源类型，无法据此判断是否已部署。 */
  unreadableRelatedKinds?: string[] | null
  conditions: { type?: string | null; status?: string | null; reason?: string | null; message?: string | null; lastTransitionTime?: string | null }[]
  events: { type?: string | null; reason?: string | null; message?: string | null; object?: string | null; count?: number | null; lastTimestamp?: string | null }[]
  warnings?: string[] | null
  /** CR 里是否装了 IK 分词器（只有 ES 有；null/缺省=不适用或读不到） */
  ikInstalled?: boolean | null
}

export interface MiddlewareFormOptions {
  namespaces: string[]
  storageClasses: string[]
  storageClassIssues?: Record<string, string>
  storageClassWarnings?: Record<string, string>
  objectStorageAvailable: boolean
  objectStorageIssue?: string | null
  objectStorageWarning?: string | null
  platformImageIssue?: string | null
  platformImageWarning?: string | null
}

/** 中间件实例四张图（一次请求返回，跨该实例全部 Pod 聚合） */
export interface MiddlewareMetrics {
  cpu: MetricSeriesResponse
  memory: MetricSeriesResponse
  network: MetricSeriesResponse
  disk: MetricSeriesResponse
  /** 该中间件自己的指标（按类型声明，未声明为空） */
  business?: MiddlewareBusinessMetric[]
}

/** 一条业务指标（label 与展示形态由后端按中间件类型声明） */
export interface MiddlewareBusinessMetric {
  key: string
  label: string
  data: MetricSeriesResponse
  /** CHART=时序图；STAT=当前值卡片；STATE=状态标签 */
  kind?: 'CHART' | 'STAT' | 'STATE'
  /** 仅 STATE：value>0 为正常 */
  goodWhenNonZero?: boolean
  goodLabel?: string | null
  badLabel?: string | null
}

export interface MiddlewareInstance {
  id: string
  clusterId: string
  /** 集群名（列表跨集群展示用；集群已删除时为空，展示退回 clusterId） */
  clusterName?: string | null
  namespace: string
  code: string
  mode: string
  name: string
  displayName: string
  version?: string | null
  specJson?: string | null
  status: 'CREATING' | 'READY' | 'DEGRADED' | 'FAILED' | 'DELETING'
  message?: string | null
  tenantId?: string | null
  /** 创建它的应用 id；空 = 商店直接创建 */
  appId?: string | null
  /** 来源应用名；应用已删除时为空（appId 可能还在） */
  appName?: string | null
  createdBy?: string | null
  createdAt?: string | null
}

export interface MiddlewareOperation {
  id: number
  clusterId: string
  instanceId: string
  action: 'CREATE' | 'SCALE' | 'DELETE' | 'UPGRADE'
  status: 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'UNKNOWN'
  message?: string | null
  logTail?: string | null
  startedAt?: string | null
  finishedAt?: string | null
}

export interface MiddlewareOperatorStatus {
  code: string
  installed: boolean
  ready: boolean
  available?: boolean
  chartVersion?: string | null
  message?: string | null
}

// ---------------- 应用 ----------------

/** 拓扑节点种类：服务 / 后台进程 / 中间件依赖 / 外部连接 */
export type AppNodeKind = 'SERVICE' | 'WORKER' | 'MIDDLEWARE' | 'EXTERNAL'

/** 发布记录的对象清单项 */
export interface AppObjectRef {
  apiVersion: string
  kind: string
  namespace: string
  name: string
}

export interface ApplicationView {
  id: string
  tenantId?: string
  clusterId: string
  /** 集群名（集群已删除时为空，展示退回 clusterId） */
  clusterName?: string | null
  namespace: string
  name: string
  slug: string
  displayName?: string | null
  description?: string | null
  status: string
  /** 线上发布号；0/空 = 尚未发布 */
  liveReleaseNo?: number | null
  createdAt?: string | null
  updatedAt?: string | null
}

export interface AppCopyRequest {
  appId: string
  tenantId?: string
  releaseNo: number
  targetClusterId: string
  targetNamespace: string
  name: string
  requestId: string
}

export interface AppCopyItem {
  slotId?: string | null
  serviceKey?: string | null
  path: string
  kind: string
  logicalName?: string | null
  productType?: string | null
  required: boolean
}

export interface AppCopyStatus {
  sourceAppId?: string | null
  sourceReleaseNo?: number | null
  items: AppCopyItem[]
}

/** 发布流程的执行进度（overview.activeExecution / lastExecution） */
export interface AppExecution {
  id: number
  appId: string
  releaseNo: number
  status: string
  stage?: string | null
  message?: string | null
  startedBy?: string | null
  startedAt?: string | null
  finishedAt?: string | null
  /** 所属发布的类型：NORMAL / ROLLBACK / OFFLINE */
  releaseType?: string | null
}

/** 发布过程日志的一行；message 可能多行（健康检查逐对象 / 逐 Pod） */
export interface AppExecutionLog {
  id: number
  stage?: string | null
  /** INFO / WARN / ERROR */
  level: string
  message: string
  createdAt: string
}

/** 服务的一个配置文件（ConfigMap 卷，subPath 只读挂载） */
export interface AppConfigFile {
  path: string
  content: string
}

/** 环境变量行：LITERAL/REF 用 value（REF=含 ${依赖.字段}），SECRET 用 secretName+secretKey */
export interface AppEnvRow {
  name: string
  kind: 'LITERAL' | 'REF' | 'SECRET'
  value?: string
  secretName?: string
  secretKey?: string
}

/**
 * 服务级可观测：语言 + 日志采集（与工作负载页「可观测接入」同语义）；OTEL_SERVICE_NAME 固定为工作负载名。
 * 链路追踪是应用级设置（AppSettings.tracing）：应用开启时，选了语言的服务才被追踪。
 */
export interface AppServiceOtel {
  /** java / python；「日志框架」方式必填；应用开了追踪时也靠它决定本服务是否被追踪 */
  language?: string
  logs: boolean
  /** app = 日志框架（默认）/ file = sidecar 读日志文件 */
  logMode?: 'app' | 'file'
  /** file 模式：容器内具体日志文件的绝对路径 */
  logFile?: string
}

/**
 * 应用级服务网格：缺省（没有 mesh）= 跟随命名空间。
 * none = 不加入网格；l4 = ambient（ztunnel），显式不走 waypoint；l7 = ambient + 有端口的服务走 waypoint（必选）。
 */
export interface AppServiceMesh {
  mode?: 'none' | 'l4' | 'l7'
  /** l7 必填：同命名空间、waypoint-for 为 service / all 的 waypoint 名 */
  waypoint?: string
}

/** 服务期望配置（desired_json）。后端白名单，未知字段会被拒绝 */
export interface AppServiceDesired {
  gpuSpecId?: string
  gpuCards?: number
  gpuUpdateStrategy?: 'RollingUpdate' | 'ReleaseFirst'
  buildSource?: { runName: string; pipelineId: string; nodeName: string; commits?: string[] }
  imageRepo: string
  imageTag: string
  port?: number | null
  replicas?: number | null
  env?: AppEnvRow[]
  /** 配置文件：每个文件只读挂到 path；content 可引用 ${x.host|port|address|url}，不能引用凭据 */
  configFiles?: AppConfigFile[]
  command?: string[]
  args?: string[]
  imagePullPolicy?: string
  cpuRequest?: string
  memoryRequest?: string
  cpuLimit?: string
  memoryLimit?: string
  persistenceEnabled?: boolean
  storageSize?: string
  storageClass?: string
  mountPath?: string
  autoscalingEnabled?: boolean
  minReplicas?: number
  maxReplicas?: number
  targetCpu?: number
  /** 内存目标利用率 %；不填 = 只按 CPU */
  targetMemory?: number
  /** 节点选择：label 键值对；不填 = 没有这个键 */
  nodeSelector?: Record<string, string>
  /** 容忍（taint toleration）；与工作负载页同一个编辑器 */
  tolerations?: Toleration[]
  /** 亲和性：工作负载页的紧凑结构（required / preferred），发布时翻成 K8s 原生字段 */
  affinity?: Affinity | null
  /** 额外卷（工作负载页的 VolumeDef）；挂载点在 volumeMounts */
  volumes?: VolumeDef[]
  /** 额外挂载点：name 引用 volumes 里的卷 */
  volumeMounts?: VolumeMount[]
  /** 可观测接入（OTel）；不接入 = 没有这个键 */
  otel?: AppServiceOtel
  probeEnabled?: boolean
  probePath?: string
  /** 探针类型：缺省 = http（httpGet probePath）；tcp = tcpSocket 探服务端口 */
  probeType?: 'tcp'
  metricsEnabled?: boolean
  metricsPath?: string
  /** 对外暴露：'nodeport' / 'gateway-http' / 'gateway-https' / 'gateway-tcp'；不暴露 = 没有这个键（网关端口由平台分配，不在这里） */
  expose?: string
  /** 网关 HTTPS 可选路径前缀，默认 /。域名和证书由平台统一管理。 */
  gatewayPathPrefix?: string
  /** 固定 NodePort（30000-32767）；不填由集群分配 */
  nodePort?: number
  [k: string]: unknown
}

/** READY/PENDING/FAILED/MISSING/UNKNOWN 为线上现读；NOT_RELEASED=只在期望配置里、尚未发布 */
export type AppServiceState = 'READY' | 'PENDING' | 'FAILED' | 'MISSING' | 'UNKNOWN' | 'NOT_RELEASED'

export interface AppServiceRow {
  key: string
  kind: 'SERVICE' | 'WORKER'
  image: string
  liveImage?: string | null
  replicas?: number | null
  state: AppServiceState
  /** ADDED / CHANGED / DELETED / null */
  pending?: 'ADDED' | 'CHANGED' | 'DELETED' | null
  desired: AppServiceDesired
  /** 孤儿服务（线上有、台账无行）为 null：不能保存，只能勾选删除 */
  version: number | null
  /** 镜像仓库里比线上 tag 更晚推送的 tag；没有、非 Harbor 镜像或查询失败为空 */
  newTag?: string | null
  newTagRef?: string | null
  /** 网关方式分到的对外端口与 listener 状态；没分端口为空 */
  ingress?: AppServiceIngress | null
  /** 线上 Service 为 NodePort 时实际的 nodePort（现读，自动分配的也在）；否则为空 */
  nodePort?: number | null
  /** 线上正在入口灰度时的灰度信息；不在灰度为空 */
  canary?: AppServiceCanary | null
  /** 工作负载未就绪时下钻到 Pod 的中文归因，第一条最关键；就绪 / 未发布为空 */
  podIssues?: string[] | null
}

/** 入口灰度：权重、header 规则（没开为空）、灰度版本镜像与副本、灰度工作负载现读状态 */
export interface AppServiceCanary {
  weight: number
  headerName?: string | null
  headerValue?: string | null
  image: string
  replicas: number
  state: Exclude<AppServiceState, 'NOT_RELEASED'>
  /** 网关进来的流量是否参与灰度（无网关暴露时为 false） */
  external: boolean
}

/** 开始 / 调整灰度：开始时不传 desired = 复制线上 stable；调整时字段不传 = 不改 */
export interface AppCanaryRequest {
  appId: string
  serviceKey: string
  tenantId?: string
  desired?: AppServiceDesired
  replicas?: number
  weight?: number
  /** 仅 HTTP；开始时 HTTP 默认开 */
  headerEnabled?: boolean
  headerName?: string
  headerValue?: string
  note?: string
  /** 网关进来的流量是否参与灰度（仅 L7 网格且有网关暴露时可为 false；调整时不传 = 不改） */
  external?: boolean
}

/** 灰度面板指标：查不到为 null。HTTP：rps / errorRate（0-1）/ p50 / p99（毫秒）；TCP：cps / bytes（字节/秒） */
export interface AppCanaryMetricsGroup {
  stable: Record<string, number | null>
  canary: Record<string, number | null>
}

/** internal = 经 waypoint 的集群内调用（非 L7 网格为 null）；external = 网关进来的（无网关暴露为 null） */
export interface AppCanaryMetrics {
  window: string
  protocol: 'HTTP' | 'TCP'
  internal: AppCanaryMetricsGroup | null
  external: AppCanaryMetricsGroup | null
}

/** programmed / conflicted 为 null = 状态未知（集群读不到或 listener 尚未下发） */
export interface AppServiceIngress {
  port: number
  protocol: 'HTTP' | 'HTTPS' | 'TCP' | string
  hostname?: string | null
  pathPrefix?: string | null
  programmed?: boolean | null
  conflicted?: boolean | null
  reason?: string | null
  message?: string | null
}

export interface AppDependencyRow {
  key: string
  /** MIDDLEWARE / EXTERNAL */
  type: string
  /** CREATED / BOUND；EXTERNAL 为空 */
  ownership?: string | null
  instanceId?: string | null
  /** 中间件实例状态（READY / CREATING ...）；EXTERNAL 恒为 'EXTERNAL'；取不到为 UNKNOWN / NO_INSTANCE */
  status?: string | null
  /** 最近一次初始化：RUNNING / SUCCESS / FAILED；没跑过为空 */
  initStatus?: string | null
  /** 初始化日志尾部（Job 原始输出，最多约 4000 字符） */
  initLog?: string | null
  /** EXTERNAL 的连接信息：只有地址与 Secret 名/键，永远没有口令 */
  external?: AppExternalConn | null
  /** 中间件依赖的实例类型（mysql / redis ...）；EXTERNAL 或实例读不到为空 */
  code?: string | null
}

export interface AppExternalConn {
  protocol?: string
  host?: string
  port?: number | null
  secretName?: string | null
  usernameKey?: string | null
  passwordKey?: string | null
}

/** /application/dependency/add|update|remove|init 的入参（后端同一个 DTO；多余字段会被拒） */
export interface AppDependencyRequest {
  appId: string
  tenantId?: string
  key: string
  /** add */
  type?: 'MIDDLEWARE' | 'EXTERNAL'
  source?: 'CREATE' | 'BIND'
  code?: string
  shape?: string
  version?: string
  replicas?: number
  cpuRequest?: string
  cpuLimit?: string
  memoryRequest?: string
  memoryLimit?: string
  storageSize?: string
  storageClass?: string
  instanceId?: string
  external?: AppExternalConn
  /** remove：CREATED 依赖是否同时删除实例（缺省保留） */
  deleteInstance?: boolean
  /** init */
  initPayload?: string
  initPath?: string
  confirm?: boolean
}

/** 应用级设置：链路追踪 / 服务网格；全部缺省 = 空对象 */
export interface AppSettings {
  tracing?: boolean
  /** 1-100；不填跟随组件默认 */
  sampling?: number
  mesh?: AppServiceMesh
}

/** settings = 期望值；live = 线上快照里的值；version = 乐观锁 */
export interface AppSettingsView {
  settings: AppSettings
  live?: AppSettings | null
  version: number
}

/** 应用自己的 Kubernetes 事件（/application/events，现读）。serviceKey 由后端按对象名前缀回填。 */
export interface AppEvent {
  stage?: string
  objectUid?: string
  /** Normal / Warning */
  type?: string | null
  reason?: string | null
  message?: string | null
  /** Pod / ReplicaSet / Deployment / StatefulSet / Service ... */
  objectKind?: string | null
  objectName?: string | null
  count?: number | null
  lastTimestamp?: string | null
  firstTimestamp?: string | null
  /** 属于哪个服务（应用里的节点 key）；对不上任何服务时为 null */
  serviceKey?: string | null
}

export interface AppOverview {
  appId: string
  status: string
  liveReleaseNo?: number | null
  services: AppServiceRow[]
  dependencies: AppDependencyRow[]
  /** 含 '@app'（appFeatures.APP_SETTINGS_KEY）时表示应用设置有待发布改动 */
  pendingKeys: string[]
  activeExecution?: AppExecution | null
  lastExecution?: AppExecution | null
  settings: AppSettingsView
}

/** 发布预览（/application/release/preview）。problems 阻断发布；warnings 只提示 */
export interface AppReleasePreviewChange {
  key: string
  /** ADDED / CHANGED / DELETED */
  type: 'ADDED' | 'CHANGED' | 'DELETED'
  fields?: string[] | null
  fromImage?: string | null
  toImage?: string | null
}
export interface AppReleasePreview {
  /** 来自所选镜像构建记录，确认发布时只提交用户补充的 note。 */
  commitMessages?: { sha: string; message: string }[]
  changes: AppReleasePreviewChange[]
  pendingKeys: string[]
  selectedKeys: string[]
  /** 勾选项引用了、却尚未发布也没勾选的服务 */
  requiredKeys: string[]
  addedObjects: string[]
  removedObjects: string[]
  problems: string[]
  warnings: string[]
}

/** 一次发布。snapshot / objects 只在 release/get 里返回；快照不含口令 */
export interface AppRelease {
  releaseNo: number
  /** NORMAL / ROLLBACK / PROMOTION / OFFLINE / CANARY_* */
  type: string
  sourceReleaseNo?: number | null
  sourceAppId?: string | null
  promotionServices?: string[]
  note?: string | null
  /** RENDERED（执行中）/ DEPLOYED / FAILED */
  status: string
  createdBy?: string | null
  createdAt?: string | null
  live: boolean
  snapshot?: {
    services?: Record<string, AppServiceDesired>
    /** 应用级设置（链路追踪 / 网格）；没设置时不出现 */
    app?: AppSettings | null
    dependencies?: Array<{ key: string; type: string; ownership?: string | null; instanceId?: string | null; external?: Record<string, unknown> | null }>
  } | null
  objects?: AppObjectRef[] | null
}

export interface AppServiceView {
  key: string
  kind: string
  desired: AppServiceDesired
  pendingDelete: boolean
  version: number
  /** 网关方式分到的对外端口；没有为空 */
  ingressPort?: number | null
}

export interface ApplicationOptions {
  namespaces: string[]
  /** 本租户可选的「集群 + 命名空间」组合（不传 clusterId 时覆盖全部集群） */
  targets?: ApplicationTarget[]
}

export interface ApplicationTarget {
  clusterId: string
  clusterName: string
  namespace: string
}

/** 中间件实例里的一个账号（用户页签） */
export interface MiddlewareUser {
  username: string
  role?: string | null
  builtin: boolean
  secretName?: string | null
  secretKey?: string | null
}

/** 创建用户 / 改口令的返回：明文口令只出现这一次 */
export interface MiddlewareUserCredential {
  username: string
  password: string
  secretName?: string | null
  secretKey?: string | null
}

/**
 * 页面权限点 code 常量（与 seed `V2026_10_07_1__page_permissions.sql` 对齐）。
 *
 * <p><b>页面权限与接口权限是两件事</b>：
 * - 接口授权 = `platform_permission` 的 API 域行（resource=URL 模式、action=HTTP 方法），权威判定在后端
 *   `PermissionAuthorizationManager`。前端 `<code>perm.has('tenant:workload:list')</code>` 只能用于
 *   「这个按钮点下去会不会被拒」的判断。
 * - 页面可见性 = Page 域行（resource=前端路由 path、action=view），由**本文件**的 `pageCodes` 承载。
 *
 * <p>本文件是页面码的<b>唯一来源</b>：路由 `meta.requiresPerm`、菜单 `v-if`、以及任何页级门控都必须引用它，
 * 不得再写字面量，也不得回退去复用 API code —— 那会把「页面可见」与「接口可用」重新耦合起来
 * （收一个 API code 会连带页面消失）。规范全文见 docs/development/frontend-permission-conventions.md。
 *
 * <p>命名规则：平台页 `platform:page:*`、租户可达页 `tenant:page:*`。前缀必须与角色族一致——
 * 后端 `RoleService.assertScopeMatches` 只允许 TENANT 角色持 `tenant:` 码、PLATFORM 角色持 `platform:` 码
 * （内置 admin 豁免，可同时持两族）。
 *
 * <p><b>总览页（/overview）有意没有 page code</b>：它是路由守卫的回落目标（无权时跳这里），
 * 给它加码会形成重定向死循环。见 router/index.ts 的守卫与本文档同一处说明。
 */
export const pageCodes = {
  // ---- 平台管理 ----
  cluster: 'platform:page:cluster',
  clusterCertificate: 'platform:page:certificate.list',
  node: {
    list: 'platform:page:node',
    detail: 'platform:page:node.detail',
  },
  tenant: {
    list: 'platform:page:tenant',
    /** 自管轨「我的租户」：租户成员无代管权时可达的租户详情 */
    self: 'tenant:page:tenant.self',
  },
  namespace: {
    list: 'platform:page:namespace',
    edit: 'platform:page:namespace.edit',
    detail: 'platform:page:namespace.detail',
  },
  template: 'platform:page:template',
  user: 'platform:page:user',
  role: 'platform:page:role',
  permission: 'platform:page:permission',
  /** S0.1 审计日志页（平台管理面，仅 admin） */
  audit: 'platform:page:audit',
  /** OAuth 客户端管理页（平台管理面，仅 admin） */
  oauthClient: 'platform:page:oauth-client',
  /** S0.2 凭据管理页（平台管理面，仅 admin） */
  credential: 'platform:page:credential',
  /** Git 凭据页的租户码（与上一行同路由，任一持有即可见 —— 过渡态，见 spec §6.4） */
  credentialTenant: 'tenant:page:credential',
  /** S3.1 镜像仓库浏览页（租户可达） */
  registry: 'tenant:page:registry',
  /** 中间件商店（租户可达；管理员持 tenant 族码，同一个页面） */
  app: 'tenant:page:app',
  /** 对象存储（SeaweedFS 桶 / 凭据 / 对象浏览） */
  objectStorage: 'tenant:page:object-storage',
  /**
   * 同一个页面在**平台视图**的入口码。
   * 该页是集群级（路由无 `context`，自带集群选择器），且管理员分支能看全部租户的桶、
   * 代建桶、设每租户上限、发/吊销凭据 —— 之前只有 tenant 族码，`faceOf()` 按前缀判面，
   * 于是它只出现在租户视图，管理员得先切进某个租户才能用。
   * 路由的 `requiresPerm` 同时列两族（ANY-of）→ `faceOf()` 判 both，两个视图都出现。
   * 先例同链路追踪（`pageCodes.mesh.trace` + `traceTenant`）。
   */
  objectStoragePlatform: 'platform:page:object-storage',
  /** 应用编排（画布）：与中间件商店（tenant:page:app）是两件事 */
  application: 'tenant:page:application',

  // ---- 资源管理（租户可达；storageClass 因无命名空间维度归平台管理员）----
  workload: {
    list: 'tenant:page:workload.list',
    detail: 'tenant:page:workload.detail',
    edit: 'tenant:page:workload.edit',
  },
  pod: {
    list: 'tenant:page:pod.list',
    detail: 'tenant:page:pod.detail',
    container: 'tenant:page:pod.container',
  },
  configmap: { list: 'tenant:page:configmap.list', edit: 'tenant:page:configmap.edit' },
  secret: { list: 'tenant:page:secret.list', edit: 'tenant:page:secret.edit' },
  certificate: 'tenant:page:certificate.list',
  service: { list: 'tenant:page:service.list', edit: 'tenant:page:service.edit' },
  pvc: { list: 'tenant:page:pvc.list' },
  /** S4.3 卷快照（租户视图；门控在页面内，菜单不随集群能力隐藏） */
  volumeSnapshot: 'tenant:page:volume-snapshots',
  /** 快照类与快照内容（平台视图只读，仅 admin） */
  volumeSnapshotCluster: 'platform:page:volume-snapshot-cluster',
  /** CI：流水线（列表 / 画布编辑 / 运行历史）共用一个页面码 —— 三者是同一件事的三步，
   *  而 DB 里也只有一行 `tenant:page:pipeline`（V2026_10_15_1）。 */
  pipeline: 'tenant:page:pipeline',
  persistentVolume: { list: 'tenant:page:persistentvolume.list' },
  storageClass: { list: 'platform:page:storageclass.list' },
  serviceMonitor: { list: 'tenant:page:servicemonitor.list', edit: 'tenant:page:servicemonitor.edit' },
  prometheusRule: { list: 'tenant:page:prometheusrule.list', edit: 'tenant:page:prometheusrule.edit' },
  /** 告警列表页（租户域页面码 —— 管理员因 PLATFORM 族豁免也持它，两边都能看见） */
  alert: 'tenant:page:alert',
  /** 通知方式（**平台管理员专属**页面：platform 族页面码，租户角色不绑） */
  notifyChannel: 'platform:page:notifychannel',
  podMonitor: { list: 'tenant:page:podmonitor.list', edit: 'tenant:page:podmonitor.edit' },
  hpa: { list: 'tenant:page:hpa.list', edit: 'tenant:page:hpa.edit' },

  // ---- 集群运维 ----
  ops: {
    ippool: {
      list: 'platform:page:ops.ippool',
      detail: 'platform:page:ops.ippool.detail',
      edit: 'platform:page:ops.ippool.edit',
    },
    ipReservation: {
      list: 'platform:page:ops.ipreservation',
      edit: 'platform:page:ops.ipreservation.edit',
    },
    bgpConfiguration: {
      list: 'platform:page:ops.bgpconfiguration',
      detail: 'platform:page:ops.bgpconfiguration.detail',
      edit: 'platform:page:ops.bgpconfiguration.edit',
    },
    bgpPeer: {
      list: 'platform:page:ops.bgppeer',
      detail: 'platform:page:ops.bgppeer.detail',
      edit: 'platform:page:ops.bgppeer.edit',
    },
    globalNetworkPolicy: {
      list: 'platform:page:ops.globalnetworkpolicy',
      detail: 'platform:page:ops.globalnetworkpolicy.detail',
      edit: 'platform:page:ops.globalnetworkpolicy.edit',
    },
    hostEndpoint: {
      list: 'platform:page:ops.hostendpoint',
      detail: 'platform:page:ops.hostendpoint.detail',
      edit: 'platform:page:ops.hostendpoint.edit',
    },
    bgpFilter: {
      list: 'platform:page:ops.bgpfilter',
      detail: 'platform:page:ops.bgpfilter.detail',
      edit: 'platform:page:ops.bgpfilter.edit',
    },
  },

  // ---- 服务网格（B6）。跨两上下文：GatewayClass 平台管理面，Gateway/HTTPRoute 租户资源面 ----
  mesh: {
    /** 平台管理面：集群级 GatewayClass（无命名空间维度，同 storageClass 先例） */
    gatewayClass: {
      list: 'platform:page:mesh.gatewayclass',
      edit: 'platform:page:mesh.gatewayclass.edit',
    },
    /** 租户资源面：命名空间来自分配上下文，同 serviceMonitor */
    gateway: { list: 'tenant:page:gateway.list', edit: 'tenant:page:gateway.edit' },
    /** ListenerSet 只读页：平台 / 租户两个视角共用（两个码任一命中即可进，同链路追踪） */
    listenerSet: { list: 'tenant:page:listenerset.list', platform: 'platform:page:listenerset' },
    httpRoute: { list: 'tenant:page:httproute.list', edit: 'tenant:page:httproute.edit' },
    grpcRoute: { list: 'tenant:page:grpcroute.list', edit: 'tenant:page:grpcroute.edit' },
    tcpRoute: { list: 'tenant:page:tcproute.list', edit: 'tenant:page:tcproute.edit' },
    tlsRoute: { list: 'tenant:page:tlsroute.list', edit: 'tenant:page:tlsroute.edit' },
    udpRoute: { list: 'tenant:page:udproute.list', edit: 'tenant:page:udproute.edit' },
    /** 平台自研链路追踪（数据源 = 中心 Tempo）；平台管理员用 platform 码，租户用 tenant 码（按分配表收窄） */
    trace: 'platform:page:mesh.trace',
    traceTenant: 'tenant:page:mesh.trace',
  },

  // ---- 可观测（日志查询中心）：租户可达页，后端按租户分配收窄命名空间 ----
  observability: {
    logs: 'tenant:page:observability.logs',
  },
} as const

/**
 * 平台总览 / 各维度概览计数卡的类型（与 platform-api 的 PlatformOverviewView / ScopeSummaryView 同名同形）。
 * 平台总览中缺失的计数块显示「—」。各维度概览还会通过 null 隐藏无读取权限的卡片。
 */

/** 数量卡：总数 + 按状态拆分（键序固定，值为 0 的键也保留） */
export interface CountBreakdown {
  total: number
  byStatus: Record<string, number>
}

export interface AlertBreakdown extends CountBreakdown {
  byNamespace?: (CountBreakdown & { clusterId: string; namespace: string | null })[]
}

export interface ServiceHealth {
  up: number
  total: number
  down: string[]
}

export interface OverviewPods {
  total: number
  running: number
  pending: number
  succeeded: number
  abnormal: number
}

export interface OverviewWorkloads {
  total: number
  unhealthy: number
}

export interface OverviewNodes {
  ready: number
  notReady: number
}

export interface OverviewNamespaces {
  allocated: number
  unallocated: number
  system: number
}

/** 只算配了 hard 的 ns；CPU 单位核、内存单位字节（未配的那一维为 null） */
export interface OverviewQuota {
  cpuUsed: number | null
  cpuHard: number | null
  memUsed: number | null
  memHard: number | null
}

export interface PlatformOverview {
  services: ServiceHealth
  clusters: {
    connected: number
    unavailable: number
    unavailableNames: string[]
    unavailableIds?: string[]
    serverVersions?: Record<string, string>
    /** 已连接但未计入中间件总数和明细的集群，兼容旧接口未返回该字段。 */
    middlewareUnavailableNames?: string[]
  }
  /** 无可用集群时均为空。单项查询失败仅留空该项，中间件仅汇总状态完整的集群。 */
  alertsFiring: AlertBreakdown | null
  applications: CountBreakdown | null
  middleware: CountBreakdown | null
  workloads: OverviewWorkloads | null
  pods: OverviewPods | null
  tenants: { total: number; enabled: number; disabled: number; members: number; allocatedNamespaces: number }
  capacity: { cpuRequest: number | null; cpuAllocatable: number | null; memRequest: number | null; memAllocatable: number | null; cpuLimit: number | null; memLimit: number | null } | null
  nodes: OverviewNodes | null
  nodeIssues?: { clusterId: string; clusterName: string; notReady: number }[]
  namespaces: OverviewNamespaces | null
  quota: OverviewQuota | null
  /** 按（集群, 命名空间）拆开的 Pod、工作负载与中间件计数；没有可用集群 → null */
  byNamespace: NamespaceCounts[] | null
}

/** 一个（集群, 命名空间）的计数：总览卡片点「异常 4」时据此决定跳到哪个命名空间 */
export interface NamespaceCounts {
  clusterId: string
  clusterName?: string | null
  namespace: string
  running: number
  pending: number
  succeeded: number
  abnormal: number
  workloads?: number
  unhealthyWorkloads: number
  /** 中间件实例按总览桶计数（集群 / 租户概览的资源明细里没有这三项，按 0 处理） */
  middlewareNormal?: number
  middlewareAbnormal?: number
  middlewareProcessing?: number
}

export interface ScopeSummary {
  applications: CountBreakdown | null
  middleware: CountBreakdown | null
  pipelines: CountBreakdown | null
  alerts: AlertBreakdown | null
  /** 仅命名空间范围 */
  pods: OverviewPods | null
  workloads: OverviewWorkloads | null
  quota: OverviewQuota | null
  /** 仅集群范围 */
  nodes: OverviewNodes | null
  namespaces: OverviewNamespaces | null
  /** 仅租户范围 */
  namespaceCount: number | null
  memberCount: number | null
}

/** 单节点 Pod 统计（GET /nodes/{name}/podstat）：CPU 毫核、内存字节 */
export interface NodePodStat {
  nodeName: string
  podCount: number
  cpuRequestMillicores: number
  memRequestBytes: number
  cpuLimitMillicores: number
  memLimitBytes: number
  podRunning: number
  podPending: number
  podSucceeded: number
  podAbnormal: number
}

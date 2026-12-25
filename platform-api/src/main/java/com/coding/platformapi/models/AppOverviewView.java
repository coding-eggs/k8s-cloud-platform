package com.coding.platformapi.models;

import java.util.List;
import java.util.Map;

/**
 * 应用页首屏：服务（现读状态）、依赖、待发布与执行进度、应用设置。
 *
 * <p>pendingKeys 里的 {@code @app}（{@code AppSettings.KEY}）表示应用设置有待发布改动。
 *
 * @param appId 应用标识
 * @param status 应用状态
 * @param liveReleaseNo 线上发布版本号
 * @param services 服务概览
 * @param dependencies 依赖概览
 * @param pendingKeys 有待发布变更的键
 * @param activeExecution 当前执行记录
 * @param lastExecution 最近一次执行记录
 * @param settings 应用级设置
 */
public record AppOverviewView(String appId, String status, Integer liveReleaseNo,
                              List<ServiceRow> services,
                              List<DependencyRow> dependencies, List<String> pendingKeys,
                              AppExecutionView activeExecution, AppExecutionView lastExecution,
                              AppSettingsView settings) {

    /**
     * state：READY / PENDING / FAILED / MISSING / UNKNOWN 为线上现读状态；
     * NOT_RELEASED 表示该服务只存在于期望配置，还没有发布到线上。
     * pending：ADDED / CHANGED / DELETED / null。
     * desired / version：编辑表单的初值与乐观锁；线上有、台账无行的孤儿服务 desired 取线上快照，version 为 null。
     * newTag：镜像仓库里比线上 tag 更晚推送的 tag（见 AppImageUpdates）；没有、不适用或没查成为 null。
     * newTagRef：点击采用时提交的 tag@sha256 引用。仓库未提供有效摘要时为空。
     * ingress：网关方式分到的端口及其 listener 状态；没分端口为 null。
     * nodePort：线上 Service 为 NodePort 类型时实际的 nodePort（现读）；不是 NodePort 或读不到为 null。
     * canary：线上正在灰度时的灰度信息；不在灰度为 null。
     * podIssues：工作负载未就绪时下钻到 Pod 的中文归因（「调度失败：0/3 nodes…」这种），第一条最关键；
     * 就绪、未发布或读不到时为空列表。前端在服务行展示第一条，点了跳到「事件」页签。
     *
     * @param key 服务键
     * @param kind 服务类型
     * @param image 期望镜像
     * @param liveImage 线上镜像
     * @param replicas 副本数
     * @param state 线上实时状态
     * @param pending 待发布变更类型
     * @param desired 编辑表单使用的期望配置
     * @param version 乐观锁版本号
     * @param newTag 比线上标签推送更晚的镜像标签
     * @param newTagRef 采用新标签时提交的镜像引用
     * @param ingress 入口路由信息
     * @param nodePort 节点端口
     * @param canary 灰度版本信息
     * @param podIssues Pod 异常信息
     */
    public record ServiceRow(String key, String kind, String image, String liveImage, Integer replicas,
                             String state, String pending, Map<String, Object> desired, Integer version,
                             String newTag, String newTagRef, Ingress ingress, Integer nodePort, Canary canary,
                             List<String> podIssues) {
    }

    /**
     * 入口灰度：权重、header 规则（没开为 null）、灰度版本镜像与副本数、灰度工作负载的现读状态
     * （READY / PENDING / FAILED / MISSING / UNKNOWN）。
     *
     * @param weight 灰度流量权重
     * @param headerName 直达灰度的请求头名
     * @param headerValue 请求头匹配值
     * @param image 灰度镜像
     * @param replicas 灰度副本数
     * @param state 灰度运行状态
     * @param external 网关流量是否参与灰度
     */
    public record Canary(int weight, String headerName, String headerValue, String image, int replicas,
                         String state, boolean external) {
    }

    /**
     * 网关端口 + 命名空间 ListenerSet 里对应 listener（HTTPS 为 {@code p<端口>-https}，其余为 {@code p<端口>}）的状态。
     * programmed / conflicted 为 null = 状态未知（集群读不到、或 listener 还没下发）。
     *
     * @param port 入口端口
     * @param protocol 入口协议
     * @param programmed 路由是否已下发
     * @param conflicted 是否存在冲突
     * @param reason 路由状态原因
     * @param message 路由状态说明
     * @param hostname 匹配的主机名
     * @param pathPrefix 请求路径前缀
     */
    public record Ingress(Integer port, String protocol, Boolean programmed, Boolean conflicted,
                          String reason, String message, String hostname, String pathPrefix) {
    }

    /**
     * initStatus / initLog：最近一次初始化的状态与日志（没跑过为 null）；
     * external：EXTERNAL 依赖的连接信息（只含地址与 Secret 名/键，不含口令）；
     * code：中间件依赖的实例类型（mysql / redis ...，实例读不到时为 null），EXTERNAL 恒为 null——
     * 前端据此判断该依赖有哪些可引用字段、能否初始化。
     *
     * @param key 依赖键
     * @param type 依赖类型
     * @param ownership 依赖归属方式
     * @param instanceId 关联实例标识
     * @param status 依赖状态
     * @param initStatus 最近一次初始化状态
     * @param initLog 初始化日志
     * @param external 外部依赖的连接地址和 Secret 名称及键，不含口令
     * @param code 中间件实例类型，外部依赖或实例不可读时为空
     */
    public record DependencyRow(String key, String type, String ownership, String instanceId, String status,
                                String initStatus, String initLog, Map<String, Object> external, String code) {
    }
}

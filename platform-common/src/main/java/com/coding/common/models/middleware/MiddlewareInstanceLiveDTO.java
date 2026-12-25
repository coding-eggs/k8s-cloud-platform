package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * 实例在集群里的实时对象（详情页「资源」与「YAML」两块）。
 *
 * <p>只读快照：CR 本体 + 该实例的 Pod / PVC / Service / 工作负载 / 凭据 Secret / 事件。
 * 查询口径与状态判定一致（CR 按适配器 contexts 找、Pod 用 statusSelector、PVC 用 pvcSelector），
 * 这样详情页看到的和列表状态不会对不上。
 */
@Schema(description = "中间件实例在集群中的实时资源与状态")
@Data
public class MiddlewareInstanceLiveDTO {

    /** CR 的 kind / name / apiVersion（找不到 CR 时为 null） */
    @Schema(description = "CR 的 kind / name / apiVersion（找不到 CR 时为 null）")
    private String kind;
    @Schema(description = "实例名称")
    private String name;
    @Schema(description = "API 版本")
    private String apiVersion;
    @Schema(description = "创建时间")
    private String createdAt;

    /** CR 的 YAML（找不到为 null） */
    @Schema(description = "CR 的 YAML（找不到为 null）")
    private String yaml;

    @Schema(description = "Pod 列表")
    private List<PodView> pods;
    @Schema(description = "持久卷声明列表")
    private List<PvcView> pvcs;
    @Schema(description = "服务列表")
    private List<ServiceView> services;

    /** Operator / Helm 为该实例建的工作负载（StatefulSet / Deployment） */
    @Schema(description = "Operator / Helm 为该实例建的工作负载（StatefulSet / Deployment）")
    private List<WorkloadView> workloads;

    /** 该实例的凭据 Secret（只给名字、类型与键名，不回传值） */
    @Schema(description = "该实例的凭据 Secret（只给名字、类型与键名，不回传值）")
    private List<SecretView> secrets;

    /** 同一实例的其它 CR（如 ES 勾选的 Kibana CR） */
    @Schema(description = "同一实例的其它 CR（如 ES 勾选的 Kibana CR）")
    private List<CrView> relatedCrs;

    /** 无法确认是否存在的可选组件。编辑时不能将读取失败当作未部署。 */
    @Schema(description = "无法确认是否存在的可选组件")
    private List<String> unreadableRelatedKinds;

    /** 主 CR 的 status.conditions（DEGRADED 时看这里） */
    @Schema(description = "主 CR 的 status.conditions（DEGRADED 时看这里）")
    private List<ConditionView> conditions;

    /** 与该实例相关的最近事件（按时间倒序，最多 50 条） */
    @Schema(description = "与该实例相关的最近事件（按时间倒序，最多 50 条）")
    private List<EventView> events;

    /** 某一块读失败（多为租户 SA 的 K8s RBAC 缺该项）的说明；其余块照常返回 */
    @Schema(description = "某一块读失败（多为租户 SA 的 K8s RBAC 缺该项）的说明；其余块照常返回")
    private List<String> warnings;

    /**
     * CR 里是否装了 IK 分词器（只有 ES 有这一项）。
     * null = 不适用或 CR 没读到；前端据此优先于台账 spec_json 回显「已安装」。
     */
    @Schema(description = "CR 里是否装了 IK 分词器（只有 ES 有这一项）")
    private Boolean ikInstalled;

    /** 实例关联的 Pod 状态。 */
    @Schema(description = "中间件实例关联的 Pod 运行状态")
    @Data
    public static class PodView {
        @Schema(description = "Pod 名称")
        private String name;
        @Schema(description = "Pod 阶段")
        private String phase;
        @Schema(description = "就绪情况")
        private boolean ready;
        /** 就绪容器数/总容器数，如 "1/2" */
        @Schema(description = "就绪容器数/总容器数，如 \"1/2\"")
        private String readyText;
        @Schema(description = "重启次数")
        private int restarts;
        @Schema(description = "所在节点")
        private String node;
        @Schema(description = "创建时间")
        private String createdAt;
    }

    /** 实例关联的持久卷声明。 */
    @Schema(description = "中间件实例关联的持久卷声明")
    @Data
    public static class PvcView {
        @Schema(description = "持久卷声明名称")
        private String name;
        @Schema(description = "持久卷声明阶段")
        private String phase;
        @Schema(description = "卷容量")
        private String capacity;
        @Schema(description = "存储类名称")
        private String storageClass;
        @Schema(description = "创建时间")
        private String createdAt;
    }

    /** 实例关联的服务入口。 */
    @Schema(description = "中间件实例关联的服务入口")
    @Data
    public static class ServiceView {
        @Schema(description = "服务名称")
        private String name;
        @Schema(description = "服务类型")
        private String type;
        @Schema(description = "集群内部 IP 地址")
        private String clusterIp;
        /** 端口摘要，如 "6379/TCP,26379/TCP" */
        @Schema(description = "端口摘要，如 \"6379/TCP,26379/TCP\"")
        private String ports;
    }

    /** 实例工作负载的运行状态。 */
    @Schema(description = "中间件实例的工作负载状态")
    @Data
    public static class WorkloadView {
        /** StatefulSet / Deployment */
        @Schema(description = "资源类型（StatefulSet / Deployment）")
        private String kind;
        @Schema(description = "工作负载名称")
        private String name;
        @Schema(description = "API 版本")
        private String apiVersion;
        /** 期望副本数（读不到为 null） */
        @Schema(description = "期望副本数（读不到为 null）")
        private Integer desiredReplicas;
        /** 就绪副本数 */
        @Schema(description = "就绪副本数")
        private Integer readyReplicas;
        /** 容器镜像摘要，如 "elasticsearch: docker.elastic.co/...:9.5.0" */
        @Schema(description = "容器镜像摘要，如 \"elasticsearch: docker.elastic.co/...:9.5.0\"")
        private String images;
        @Schema(description = "创建时间")
        private String createdAt;
    }

    /** 实例关联的凭据资源视图。 */
    @Schema(description = "中间件实例关联的 Secret 信息")
    @Data
    public static class SecretView {
        @Schema(description = "Secret 名称")
        private String name;
        /** 类型，如 Opaque / kubernetes.io/basic-auth */
        @Schema(description = "类型，如 Opaque / kubernetes.io/basic-auth")
        private String type;
        /** 键名（不含值），如 "password"、"elastic" */
        @Schema(description = "键名（不含值），如 \"password\"、\"elastic\"")
        private String keys;
        @Schema(description = "创建时间")
        private String createdAt;
    }

    /** 中间件自定义资源视图。 */
    @Schema(description = "中间件实例的自定义资源信息")
    @Data
    public static class CrView {
        @Schema(description = "自定义资源类型")
        private String kind;
        @Schema(description = "自定义资源名称")
        private String name;
        @Schema(description = "API 版本")
        private String apiVersion;
        @Schema(description = "创建时间")
        private String createdAt;
        @Schema(description = "资源的 YAML 内容")
        private String yaml;
    }

    /** 实例状态中的单个条件。 */
    @Schema(description = "中间件实例的单个状态条件")
    @Data
    public static class ConditionView {
        @Schema(description = "状态条件类型")
        private String type;
        @Schema(description = "条件状态")
        private String status;
        @Schema(description = "原因说明")
        private String reason;
        @Schema(description = "状态说明")
        private String message;
        @Schema(description = "最近一次状态转换时间")
        private String lastTransitionTime;
    }

    /** 与实例关联的事件信息。 */
    @Schema(description = "与中间件实例关联的集群事件")
    @Data
    public static class EventView {
        /** Normal / Warning */
        @Schema(description = "类型（Normal / Warning）")
        private String type;
        @Schema(description = "原因说明")
        private String reason;
        @Schema(description = "事件内容")
        private String message;
        /** 涉及对象（kind/name） */
        @Schema(description = "涉及对象（kind/name）")
        private String object;
        @Schema(description = "事件发生次数")
        private Integer count;
        @Schema(description = "最近一次发生时间")
        private String lastTimestamp;
    }
}

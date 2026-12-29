package com.coding.common.models.k8s;

import com.coding.common.models.k8s.dto.BgpConfigurationDTO;
import com.coding.common.models.k8s.dto.BgpFilterDTO;
import com.coding.common.models.k8s.dto.BgpPeerDTO;
import com.coding.common.models.k8s.dto.ClusterRoleDTO;
import com.coding.common.models.k8s.dto.ConfigMapDTO;
import com.coding.common.models.k8s.dto.DeploymentDTO;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.GatewayDTO;
import com.coding.common.models.k8s.dto.ListenerSetDTO;
import com.coding.common.models.k8s.dto.GrpcRouteDTO;
import com.coding.common.models.k8s.dto.HpaDTO;
import com.coding.common.models.k8s.dto.HttpRouteDTO;
import com.coding.common.models.k8s.dto.IpoolDTO;
import com.coding.common.models.k8s.dto.IpReservationDTO;
import com.coding.common.models.k8s.dto.LimitRangeDTO;
import com.coding.common.models.k8s.dto.NamespaceDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeDTO;
import com.coding.common.models.k8s.dto.PipelineRunDTO;
import com.coding.common.models.k8s.dto.PodDTO;
import com.coding.common.models.k8s.dto.PodMonitorDTO;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.common.models.k8s.dto.ReplicaSetDTO;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.models.k8s.dto.RoleBindingDTO;
import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.common.models.k8s.dto.ServiceAccountDTO;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServiceMonitorDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotContentDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotDTO;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.common.models.k8s.dto.TcpRouteDTO;
import com.coding.common.models.k8s.dto.TlsRouteDTO;
import com.coding.common.models.k8s.dto.UdpRouteDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import lombok.AllArgsConstructor;

/** 关联 Kubernetes 资源标识与平台数据模型。资源的访问范围由对应的控制器及服务校验。 */
@AllArgsConstructor
public enum ResourceType {

    /** Deployment 的数据模型标识。平台通过 {@link #WORKLOAD} 处理其命名空间内的资源操作。 */
    DEPLOYMENT(DeploymentDTO.class),
    /** 命名空间内的副本集。通用接口只读，工作负载监控通过它关联 Deployment 与 Pod。 */
    REPLICA_SET(ReplicaSetDTO.class),

    /** 集群级 RBAC 角色，定义可通过角色绑定授予的权限规则。 */
    CLUSTER_ROLE(ClusterRoleDTO.class),
    /** 命名空间级 RBAC 绑定，在该命名空间内向指定主体授予角色权限。 */
    ROLE_BINDING(RoleBindingDTO.class),
    /** 命名空间内的服务账号，用于标识工作负载访问集群时的身份。 */
    SERVICE_ACCOUNT(ServiceAccountDTO.class),
    /** 命名空间内的配置数据，可作为工作负载的环境变量或挂载文件。 */
    CONFIGMAP(ConfigMapDTO.class),
    /** 命名空间内的凭据，通用接口按用途限制原值查看和修改。 */
    SECRET(SecretDTO.class),
    /** 命名空间内的服务，定义访问后端的端口和服务类型。 */
    SERVICE(ServiceDTO.class),

    /** 命名空间内的存储申请，工作负载通过申请名引用存储卷。 */
    PERSISTENT_VOLUME_CLAIM(PersistentVolumeClaimDTO.class),
    /** 集群级持久卷。租户查询时由平台 API 核对命名空间的有效分配及卷与 PVC 的双向绑定关系。 */
    PERSISTENT_VOLUME(PersistentVolumeDTO.class),
    /** 集群级存储类，指定动态供给存储卷所用的供应器及参数。 */
    STORAGE_CLASS(StorageClassDTO.class),
    /** 命名空间内的运行实例，容器日志和终端操作按 Pod 与容器名定位。 */
    POD(PodDTO.class),

    /** 命名空间内的 Prometheus 采集配置，通过 Service 选择抓取目标。 */
    SERVICE_MONITOR(ServiceMonitorDTO.class),
    /** 命名空间内的 Prometheus 采集配置，直接按 Pod 标签选择抓取目标。 */
    POD_MONITOR(PodMonitorDTO.class),
    /** 命名空间内的 Prometheus 规则组，包含告警规则或记录规则。 */
    PROMETHEUS_RULE(PrometheusRuleDTO.class),
    /** 命名空间内的工作负载统一入口，按 kind 区分 Deployment、StatefulSet 和 DaemonSet。 */
    WORKLOAD(WorkloadDTO.class),
    /** 命名空间内的水平伸缩策略，按集群能力选用 autoscaling v2 或 v1。 */
    HPA(HpaDTO.class),

    /** 集群级节点，使用专门的节点操作入口处理调度和维护。 */
    NODE(NodeDTO.class),
    /** 集群级的命名空间对象。平台另行记录命名空间与租户的分配关系。 */
    NAMESPACE(NamespaceDTO.class),
    /** 命名空间内的资源总量配额，管理接口要求平台身份。 */
    RESOURCE_QUOTA(ResourceQuotaDTO.class),
    /** 命名空间内单项资源的默认值和取值限制，管理接口要求平台身份。 */
    LIMIT_RANGE(LimitRangeDTO.class),

    /** 集群级 Calico 地址池，定义可供分配的网段。 */
    IP_POOL(IpoolDTO.class),
    /** 集群级 Calico 地址保留记录，以 CIDR 列表指定预留的单个地址或网段。 */
    IP_RESERVATION(IpReservationDTO.class),
    /** 集群级 Calico BGP 配置，记录自治系统号等路由参数。 */
    BGP_CONFIGURATION(BgpConfigurationDTO.class),
    /** 集群级 Calico BGP 对等连接，指定建立对等关系的节点和对端。 */
    BGP_PEER(BgpPeerDTO.class),
    /** 集群级 Calico 路由过滤规则，可供 BGP 对等连接引用。 */
    BGP_FILTER(BgpFilterDTO.class),

    /** 集群级网关类，由平台管理，租户通过单独的只读接口获取引用候选。 */
    GATEWAY_CLASS(GatewayClassDTO.class),
    /** 命名空间内的网关，引用网关类并定义监听器。 */
    GATEWAY(GatewayDTO.class),
    /** 命名空间内的附加监听器集合。通用资源接口只读，应用发布通过 {@code /application/ingress-listenerset} 维护。 */
    LISTENER_SET(ListenerSetDTO.class),
    /** 命名空间内的 HTTP 路由，按请求匹配条件转发到后端。 */
    HTTP_ROUTE(HttpRouteDTO.class),
    /** 命名空间内的 gRPC 路由，平台仅使用 Gateway API v1。 */
    GRPC_ROUTE(GrpcRouteDTO.class),

    // TCP、TLS、UDP 路由共用 KubernetesOperationsFactory.resolveL4Version，优先用 v1，其次用 v1alpha2。
    /** 命名空间内的 TCP 路由，将监听器接收的连接按权重分发到后端。 */
    TCP_ROUTE(TcpRouteDTO.class),
    /** 命名空间内的 TLS 路由，按路由级的主机名列表匹配客户端发送的 SNI。 */
    TLS_ROUTE(TlsRouteDTO.class),
    /** 命名空间内的 UDP 路由，通过父资源引用关联监听器，规则指定转发后端。 */
    UDP_ROUTE(UdpRouteDTO.class),

    /** 命名空间内的一次 Tekton 流水线运行，平台的流水线定义另行保存。 */
    PIPELINE_RUN(PipelineRunDTO.class),

    /** 命名空间内的卷快照，通过源 PVC 名称指定要创建快照的卷。 */
    VOLUME_SNAPSHOT(VolumeSnapshotDTO.class),
    /** 集群级快照类，平台只读。按 CSI 驱动与存储类匹配后提供给快照表单。 */
    VOLUME_SNAPSHOT_CLASS(VolumeSnapshotClassDTO.class),
    /** 集群级快照内容，记录与卷快照的绑定及后端快照信息，平台只读。 */
    VOLUME_SNAPSHOT_CONTENT(VolumeSnapshotContentDTO.class)
    ;

    private final Class<?> clazz;

}

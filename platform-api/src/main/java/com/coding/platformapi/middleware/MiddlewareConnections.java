package com.coding.platformapi.middleware;

import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;

import java.util.ArrayList;
import java.util.List;

/** 构造中间件的集群内地址和凭据引用。这里不读取 Secret 内容。 */
public final class MiddlewareConnections {

    public static final String CLUSTER_NOTE =
            "以上是集群内地址（<服务>.<命名空间>.svc.cluster.local）；集群外访问需自行建 Ingress/NodePort。";

    private MiddlewareConnections() {
    }

    /**
     * 使用应用依赖的凭据命名规则，确保展示和应用实际读取同一个 Secret。
     *
     * @param instance 当前实例
     * @param milvusAuth Milvus 是否使用鉴权凭据
     * @return 凭据 Secret 名称，不需要凭据时为空
     */
    public static String credential(PlatformMiddlewareInstance instance, boolean milvusAuth) {
        return AppDependencySecretRequestDTO.credentialName(instance.getCode(), instance.getName(), milvusAuth);
    }

    /**
     * 拼接应用依赖使用的集群内主机名。
     *
     * @param namespace 实例命名空间
     * @param service Service 名称
     * @return 完整的集群内主机名
     */
    public static String host(String namespace, String service) {
        return service + "." + namespace + ".svc.cluster.local";
    }

    /**
     * 拼接页面展示的集群内地址。
     *
     * @param namespace 实例命名空间
     * @param service Service 名称
     * @param port 服务端口
     * @return 主机名和端口
     */
    public static String svc(String namespace, String service, int port) {
        return host(namespace, service) + ":" + port;
    }

    /**
     * 构造连接页的一行。
     *
     * @param label 展示名称
     * @param value 地址或凭据引用说明
     * @return 展示项
     */
    public static Line line(String label, String value) {
        return new Line(label, value);
    }

    /**
     * 合并连接页的展示内容和应用依赖的结构化连接。
     *
     * @param instance 连接所属实例
     * @param endpoints 展示给用户的端点
     * @param credentials 用户名或 Secret 引用提示
     * @param note 当前产品的连接说明
     * @param info 应用依赖默认连接，历史未知产品为空
     * @return 对外接口的完整连接信息
     */
    public static MiddlewareConnectionDTO view(PlatformMiddlewareInstance instance, List<Line> endpoints,
                                               List<Line> credentials, String note, ConnInfo info) {
        MiddlewareConnectionDTO out = new MiddlewareConnectionDTO();
        out.setInstanceName(instance.getName());
        out.setNamespace(instance.getNamespace());
        // 保留原 DTO 的可变列表，调用方改动结果不会影响其他请求。
        out.setEndpoints(new ArrayList<>(endpoints));
        out.setCredentials(new ArrayList<>(credentials));
        out.setNote(note);
        out.setInfo(info);
        return out;
    }
}

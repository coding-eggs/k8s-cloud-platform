package com.coding.platformapi.k8s;

import com.coding.common.models.middleware.EsIndexDetailDTO;
import com.coding.common.models.middleware.EsIndexSummaryDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareIndexRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareOperatorInstallRequestDTO;
import com.coding.common.models.middleware.MiddlewareOperatorStatusDTO;
import com.coding.common.models.middleware.MiddlewareOperatorStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserListRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.List;

/** 平台 → k8s-server 的中间件执行链。创建/删除 CR 走慢速通道（Operator 可能要拉镜像/建 PVC）。 */
@Component
public class K8sMiddlewareClient {

    private final K8sServerGateway gateway;

    public K8sMiddlewareClient(K8sServerGateway gateway) {
        this.gateway = gateway;
    }

    public List<MiddlewareOperatorStatusDTO> operatorStatus(MiddlewareOperatorStatusRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/operators/status", null, body,
                gateway.listResponseType(MiddlewareOperatorStatusDTO.class));
    }

    public MiddlewareOperatorStatusDTO operatorInstall(MiddlewareOperatorInstallRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/operators/install", null, body,
                gateway.responseType(MiddlewareOperatorStatusDTO.class));
    }

    public Boolean create(String code, MiddlewareCreateRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances", null, body,
                gateway.responseType(Boolean.class));
    }

    public Boolean scale(String code, MiddlewareScaleRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/scale", null, body,
                gateway.responseType(Boolean.class));
    }

    /** 下发一个端点的对外暴露对象（网关路由 / NodePort Service / 全删） */
    public void exposeApply(com.coding.common.models.middleware.MiddlewareExposeRequestDTO body) {
        gateway.exchange(HttpMethod.POST, "/middleware/expose/apply", null, body,
                gateway.responseType(Boolean.class));
    }

    /** 删掉某实例的全部对外暴露对象 */
    public void exposeDeleteAll(com.coding.common.models.middleware.MiddlewareExposeRequestDTO body) {
        gateway.exchange(HttpMethod.POST, "/middleware/expose/delete-all", null, body,
                gateway.responseType(Boolean.class));
    }

    public Boolean delete(String code, MiddlewareDeleteRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/delete", null, body,
                gateway.responseType(Boolean.class));
    }

    public Boolean changePassword(String code, MiddlewarePasswordRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/password", null, body,
                gateway.responseType(Boolean.class));
    }

    // ---------- 用户管理 ----------

    public List<MiddlewareUserView> listUsers(String code, MiddlewareUserListRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/instances/users", null, body,
                gateway.listResponseType(MiddlewareUserView.class));
    }

    public MiddlewareUserCredentialDTO createUser(String code, MiddlewareUserCreateRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/users/create",
                null, body, gateway.responseType(MiddlewareUserCredentialDTO.class));
    }

    public MiddlewareUserCredentialDTO changeUserPassword(String code, MiddlewareUserPasswordRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/users/password",
                null, body, gateway.responseType(MiddlewareUserCredentialDTO.class));
    }

    public Boolean deleteUser(String code, MiddlewareUserDeleteRequestDTO body) {
        return gateway.exchangeSlow(HttpMethod.POST, "/middleware/" + code + "/instances/users/delete",
                null, body, gateway.responseType(Boolean.class));
    }

    public List<String> userRoles(String code, MiddlewareUserListRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/instances/users/roles", null, body,
                gateway.listResponseType(String.class));
    }

    public MiddlewareInstanceLiveDTO detail(String code, MiddlewareDetailRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/detail", null, body,
                gateway.responseType(MiddlewareInstanceLiveDTO.class));
    }

    public MiddlewareInstanceLiveDTO monitorDetail(String code, MiddlewareDetailRequestDTO body) {
        return gateway.monitor("/middleware/" + code + "/detail", body, gateway.responseType(MiddlewareInstanceLiveDTO.class));
    }

    public List<MiddlewareStatusResultDTO> status(String code, MiddlewareStatusRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/status", null, body,
                gateway.listResponseType(MiddlewareStatusResultDTO.class));
    }

    /** 索引列表（Elasticsearch）：索引不是 K8s 对象，只能由 k8s-server 去问 ES。 */
    public List<EsIndexSummaryDTO> indices(String code, MiddlewareIndexRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/instances/indexes", null, body,
                gateway.listResponseType(EsIndexSummaryDTO.class));
    }

    /** 单个索引的 mapping / settings / aliases。 */
    public EsIndexDetailDTO index(String code, MiddlewareIndexRequestDTO body) {
        return gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/instances/index", null, body,
                gateway.responseType(EsIndexDetailDTO.class));
    }

    /** 删除一个索引。 */
    public void deleteIndex(String code, MiddlewareIndexRequestDTO body) {
        gateway.exchange(HttpMethod.POST, "/middleware/" + code + "/instances/index/delete", null, body,
                gateway.responseType(Boolean.class));
    }
}

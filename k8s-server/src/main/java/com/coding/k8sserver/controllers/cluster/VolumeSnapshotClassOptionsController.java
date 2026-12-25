package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionsDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 集群域 - VolumeSnapshotClass 窄投影（{@code POST /volumesnapshotclasses/options}）。
 * 与 {@link StorageClassProvisionerController} 完全同形，是又一个 UPSTREAM 例外。
 *
 * <h2>为什么独立成一个类</h2>
 * {@link VolumeSnapshotClassController} 声明 PLATFORM，而本端点租户必须能到（创建快照要选快照类、
 * 恢复要校验 driver）。边界按 handler 所属类读，所以单开一个类声明 UPSTREAM。
 *
 * <h2>已知并显式接受的残留</h2>
 * 持任意已认证 token 直连 k8s-server 即可读到该集群的快照类名、driver、删除策略、是否默认。
 * 接受理由同 StorageClass 那条：{@code parameters} 不回；数据不随租户变化，没有越权看到别人对象的语义。
 *
 * <h2>CRD 缺失</h2>
 * 逐个检查 v1 资源。只有缺少 VolumeSnapshotClass 才返回 {@code crdInstalled=false}，
 * 授权、网络等探测故障原样抛出。
 */
@Tag(name = "集群域-VolumeSnapshotClass", description = "快照类窄投影（UPSTREAM 边界）")
@RestController
@RequestMapping("/volumesnapshotclasses")
public class VolumeSnapshotClassOptionsController implements AccessBoundaryAware {

    private static final String SNAPSHOT_CLASS = "volumesnapshotclasses";
    private static final List<String> SNAPSHOT_RESOURCES =
            List.of(SNAPSHOT_CLASS, "volumesnapshotcontents", "volumesnapshots");

    private final KubernetesOperationsFactory operationsFactory;
    private final ResourceAccessResolver accessResolver;
    private final KubernetesClientFactory clientFactory;

    public VolumeSnapshotClassOptionsController(KubernetesOperationsFactory operationsFactory,
                                                ResourceAccessResolver accessResolver,
                                                KubernetesClientFactory clientFactory) {
        this.operationsFactory = operationsFactory;
        this.accessResolver = accessResolver;
        this.clientFactory = clientFactory;
    }

    /** 上游收窄：platform-api 侧 {@code /volumesnapshots/capability} 挂 tenant:volumesnapshot:read */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    /**
     * 查询集群实际提供的卷快照 v1 资源类型。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/discovery")
    @Operation(summary = "查询集群实际提供的卷快照 v1 资源类型")
    public ResponseData<List<String>> discovery(@RequestBody VolumeSnapshotClassDTO body) {
        return new ResponseData<>(servedResources(body.getClusterId()));
    }

    private List<String> servedResources(String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        try {
            APIResourceList api = client.getApiResources("snapshot.storage.k8s.io/v1");
            // Fabric8 7.9 的 restCall 会把 discovery 端点的 404 转成 null。
            if (api == null) {
                return List.of();
            }
            return SNAPSHOT_RESOURCES.stream()
                    .filter(name -> api.getResources().stream().anyMatch(resource -> name.equals(resource.getName())))
                    .toList();
        } catch (KubernetesClientException e) {
            // 仅把未找到资源映射为空列表，保留与其他访问失败的区别。
            if (e.getCode() == 404) {
                return List.of();
            }
            throw e;
        }
    }

    /**
     * 快照类窄投影。
     *
     * @param body 请求体
     * @return 快照类候选（含 CRD 是否已装）
     */
    @PostMapping("/options")
    @Operation(summary = "快照类窄投影",
            description = "返回 servedResources、crdInstalled 和快照类的 name / driver / deletionPolicy / isDefault。")
    public ResponseData<VolumeSnapshotClassOptionsDTO> options(@RequestBody VolumeSnapshotClassDTO body) {
        List<String> resources = servedResources(body.getClusterId());
        VolumeSnapshotClassOptionsDTO out = new VolumeSnapshotClassOptionsDTO();
        out.setServedResources(resources);
        if (!resources.contains(SNAPSHOT_CLASS)) {
            return new ResponseData<>(out);
        }
        ClusterOperations<VolumeSnapshotClassDTO> ops =
                operationsFactory.getClusterOperation(ResourceType.VOLUME_SNAPSHOT_CLASS, body.getClusterId());
        List<VolumeSnapshotClassDTO> classes;
        try {
            classes = ops.list(null, null);
        } catch (KubernetesClientException e) {
            if (e.getCode() == 404) {
                // 探测之后可能刚好删除了快照类 CRD，其他资源仍可独立读取。
                out.setServedResources(resources.stream().filter(name -> !SNAPSHOT_CLASS.equals(name)).toList());
                return new ResponseData<>(out);
            }
            throw e;
        }
        out.setCrdInstalled(true);
        out.setClasses(classes.stream().map(c -> {
            VolumeSnapshotClassOptionDTO view = new VolumeSnapshotClassOptionDTO();
            view.setName(c.getName());
            view.setDriver(c.getDriver());
            view.setDeletionPolicy(c.getDeletionPolicy());
            view.setIsDefault(c.getIsDefault());
            return view;
        }).toList());
        return new ResponseData<>(out);
    }
}

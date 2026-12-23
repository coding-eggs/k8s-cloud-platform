package com.coding.platformapi.k8s;

import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionsDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * k8s-server 快照类窄投影 client（{@code POST /volumesnapshotclasses/options}，UPSTREAM 边界）。纯传输零业务。
 * <p>平台视图读完整快照类走 {@link K8sClient}（DTO 驱动的六端点）。
 */
@Component
@RequiredArgsConstructor
public class VolumeSnapshotClassClient {

    private final K8sServerGateway gateway;

    /** 只探测快照 API，不读取快照类或用户快照。 */
    public List<String> discovery(String clusterId) {
        return gateway.exchange(HttpMethod.POST, "/volumesnapshotclasses/discovery", null, query(clusterId),
                gateway.listResponseType(String.class));
    }

    /** 快照 API 能力和快照类窄投影。 */
    public VolumeSnapshotClassOptionsDTO options(String clusterId) {
        return gateway.exchange(HttpMethod.POST, "/volumesnapshotclasses/options", null, query(clusterId),
                gateway.responseType(VolumeSnapshotClassOptionsDTO.class));
    }

    private static VolumeSnapshotClassDTO query(String clusterId) {
        VolumeSnapshotClassDTO body = new VolumeSnapshotClassDTO();
        body.setClusterId(clusterId);
        return body;
    }
}

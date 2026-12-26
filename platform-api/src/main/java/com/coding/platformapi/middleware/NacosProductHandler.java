package com.coding.platformapi.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.models.MiddlewareScaleRequest;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** Nacos 的 Chart 在同一命名空间使用固定 Service。开启指标时必须按已有存储规格升级。 */
@Component("nacos")
public final class NacosProductHandler implements MiddlewareProductHandler {
    private final PlatformMiddlewareInstanceMapper instances;

    public NacosProductHandler(PlatformMiddlewareInstanceMapper instances) {
        this.instances = instances;
    }

    @Override
    public void validatePlacement(MiddlewareCreateRequest req) {
        // 固定名称 nacos-cs 不能由同命名空间的两个发布共同占用。
        if (!instances.selectByCluster(req.getClusterId(), req.getCode()).stream()
                .filter(row -> req.getNamespace().equals(row.getNamespace())).toList().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "同一命名空间只能有一个 Nacos 实例（chart 的 Service 名固定为 nacos-cs）");
        }
    }

    @Override
    public boolean requiresStorage(MiddlewareCreateRequest request) {
        return !isBlank(request.getStorageSize());
    }

    @Override
    public void validateMetricsChange(MiddlewareScaleRequest request) {
        if (!isBlank(request.getStorageSize())) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "开启业务指标时不能更改存储容量");
        }
    }

    @Override
    public void configureScale(MiddlewareScaleRequestDTO dto, Map<String, Object> spec) {
        // 本次显式指定的资源字段优先，未传的字段从台账补齐，存储规格始终沿用原值。
        if (dto.getReplicas() == null && spec.get("replicas") instanceof Number n) {
            dto.setReplicas(n.intValue());
        }
        if (isBlank(dto.getCpuRequest())) {
            dto.setCpuRequest(text(spec.get("cpuRequest")));
        }
        if (isBlank(dto.getCpuLimit())) {
            dto.setCpuLimit(text(spec.get("cpuLimit")));
        }
        if (isBlank(dto.getMemoryRequest())) {
            dto.setMemoryRequest(text(spec.get("memoryRequest")));
        }
        if (isBlank(dto.getMemoryLimit())) {
            dto.setMemoryLimit(text(spec.get("memoryLimit")));
        }
        dto.setStorageSize(text(spec.get("storageSize")));
        dto.setStorageClass(text(spec.get("storageClass")));
    }

    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String ns = instance.getNamespace();
        List<Line> endpoints = List.of(
                line("HTTP 控制台 / 接口", svc(ns, "nacos-cs", 8848)),
                line("gRPC（2.x 客户端）", svc(ns, "nacos-cs", 9848)));
        // 应用注入使用 HTTP 端口，gRPC 端口只用于页面展示。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, "nacos-cs"), 8848).build();
        String note = "Nacos chart 默认未开启鉴权；对外暴露前请自行配置。";
        return view(instance, endpoints, List.of(), note, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        return MiddlewareExposure.unsupported("Nacos 2.x 客户端默认连「HTTP 端口 + 1000」的 gRPC 端口，"
                + "端口池分不出这样一对端口，暂不支持对外暴露");
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}

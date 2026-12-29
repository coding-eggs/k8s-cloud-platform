package com.coding.k8score.operations.core;

import com.coding.common.security.ServicePortPolicy;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.operations.NamespacedOperations;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceList;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * corev1 Service 操作（模式同 CoreV1ConfigMapOperations）
 */
@Slf4j
@RequiredArgsConstructor
public class CoreV1ServiceOperations implements NamespacedOperations<ServiceDTO> {

    public final static String apiVersion = "v1";

    private final KubernetesClient client;

    private final CommonConverter<Service, ServiceDTO> converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 Service 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<ServiceDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<Service> items = client.services().inNamespace(ns).list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 跨全部命名空间列举（平台侧；本实例必须是 admin client，见 {@link NamespacedOperations#listAll}）。
     * <p>返回的每个 item 自带其所在 namespace —— converter 从 metadata 取，本方法<b>不做</b>统一回填。
     */
    @Override
    public List<ServiceDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<Service> items = client.services().inAnyNamespace().list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 按名称读取 Service 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public ServiceDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Service service = client.services()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return converter.revert(service);
    }

    /**
     * 创建 Service 资源。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public ServiceDTO create(ServiceDTO service) {
        String namespace = service.getNamespace();
        String name = service.getName();
        if (checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        // 执行端不分配端口，创建所需的 NodePort 和健康检查端口必须已经给出。
        ServicePortPolicy.validate(service, null, false);
        // 以集群创建后返回的对象回填实际分配的网络信息。
        return converter.revert(client.services().inNamespace(namespace)
                .resource(converter.convert(service)).create());
    }

    /**
     * 更新 Service 资源。
     *
     * @return 更新操作的返回结果
     */
    @Override
    public ServiceDTO update(ServiceDTO service) {
        NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> services =
                client.services().inNamespace(service.getNamespace());
        Service live = services.withName(service.getName()).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        // 只有线上同一端口和协议已经使用的 NodePort 才能按旧端口校验。
        ServicePortPolicy.validate(service, converter.revert(live), false);
        // 将本次完整端口配置与可沿用的集群 IP、地址族等线上信息合在一起。
        Service next = prepareUpdate(live, converter.convert(service));
        // 使用读取时的资源版本一次更新，避免覆盖校验期间发生的并发变更。
        return converter.revert(services.resource(next)
                .lockResourceVersion(live.getMetadata().getResourceVersion()).update());
    }

    /** 一次提交类型、外部 IP 和完整端口列表，避免预先删除旧端口后再因校验失败中断。 */
    static Service prepareUpdate(Service live, Service desired) {
        ServiceSpec spec = desired.getSpec();
        ServiceSpec old = live.getSpec();
        if (!"ExternalName".equals(spec.getType()) && !"ExternalName".equals(old.getType())) {
            if (!StringUtils.hasText(spec.getClusterIP())) {
                spec.setClusterIP(old.getClusterIP());
            }
            if (spec.getClusterIPs() == null || spec.getClusterIPs().isEmpty()) {
                spec.setClusterIPs(old.getClusterIPs());
            }
            if (spec.getIpFamilies() == null || spec.getIpFamilies().isEmpty()) {
                spec.setIpFamilies(old.getIpFamilies());
            }
            if (spec.getIpFamilyPolicy() == null) {
                spec.setIpFamilyPolicy(old.getIpFamilyPolicy());
            }
        }
        if ("LoadBalancer".equals(spec.getType()) && "LoadBalancer".equals(old.getType())) {
            spec.setLoadBalancerIP(old.getLoadBalancerIP());
        }
        Map<String, String> labels = desired.getMetadata().getLabels();
        desired.setMetadata(live.getMetadata());
        desired.getMetadata().setManagedFields(null);
        desired.getMetadata().setLabels(labels);
        return desired;
    }

    /**
     * 检查 Service 资源是否存在。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源存在时为 true
     */
    public boolean checkExist(String namespace, String name) {
        Service existing = client.services().inNamespace(namespace).withName(name).get();
        return existing != null;
    }

    /**
     * 删除指定的 Service 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.services().inNamespace(namespace)
                .withName(name)
                .delete();
    }

    /**
     * 导出 YAML 格式的 Service 资源，序列化前移除 managedFields。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Service service = client.services()
                .inNamespace(namespace)
                .withName(name)
                .get();
        if (service != null && service.getMetadata() != null) {
            service.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(service);
    }

}

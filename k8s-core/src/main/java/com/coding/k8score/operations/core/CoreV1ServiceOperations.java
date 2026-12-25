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

    @Override
    public String apiVersion() {
        return apiVersion;
    }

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

    @Override
    public ServiceDTO create(ServiceDTO service) {
        String namespace = service.getNamespace();
        String name = service.getName();
        if (checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        ServicePortPolicy.validate(service, null, false);
        return converter.revert(client.services().inNamespace(namespace)
                .resource(converter.convert(service)).create());
    }

    @Override
    public ServiceDTO update(ServiceDTO service) {
        NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> services =
                client.services().inNamespace(service.getNamespace());
        Service live = services.withName(service.getName()).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        ServicePortPolicy.validate(service, converter.revert(live), false);
        Service next = prepareUpdate(live, converter.convert(service));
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

    public boolean checkExist(String namespace, String name) {
        Service existing = client.services().inNamespace(namespace).withName(name).get();
        return existing != null;
    }

    @Override
    public void delete(String namespace, String name) {
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.services().inNamespace(namespace)
                .withName(name)
                .delete();
    }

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

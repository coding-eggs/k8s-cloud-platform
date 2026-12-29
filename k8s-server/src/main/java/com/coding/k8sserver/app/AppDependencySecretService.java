package com.coding.k8sserver.app;

import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 跨命名空间依赖的凭据副本：把实例的凭据 Secret 复制到应用命名空间。
 *
 * <p>为什么需要复制：K8s 的 {@code secretKeyRef} 不能跨命名空间，而实例可能建在租户的另一个
 * 命名空间里。复制由 platform-api 在发布 / 初始化前触发（它知道依赖名，决定副本名）。
 *
 * 仅允许读取本应用已关联的同租户实例凭据。写入和清理使用应用租户身份。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppDependencySecretService {

    static final String MANAGED_BY_LABEL = "platform.coding/managed-by";
    static final String MANAGED_BY_VALUE = "app-dependency-secret";
    static final String APP_ID_LABEL = "platform.coding/app-id";
    static final String SOURCE_ANNOTATION = "platform.coding/dependency-source";

    private final KubernetesClientFactory clients;
    private final PlatformAppDependencyMapper dependencies;
    private final PlatformMiddlewareInstanceMapper instances;
    private final PlatformTenantMapper tenants;
    private final JsonMapper json;
    private final BusinessCredentials credentials;

    /** 在同步前核实来源实例与凭据引用。 */
    private Map<String, Set<String>> verifySources(AppDependencySecretRequestDTO req, List<AppDependencySecretRequestDTO.Copy> copies) {
        Map<String, Set<String>> approved = new LinkedHashMap<>();
        if (copies.isEmpty()) {
            return approved;
        }
        List<PlatformAppDependency> registered = dependencies.selectByApp(req.getAppId());
        String tenant = req.getContext().tenantId();
        for (AppDependencySecretRequestDTO.Copy copy : copies) {
            if (!copy.isRequired()) {
                continue;
            }
            PlatformAppDependency dep = registered.stream().filter(d -> "MIDDLEWARE".equals(d.getType())
                    && d.getDepKey().equals(copy.getDependencyKey()) && !isBlank(d.getInstanceId()))
                    .findFirst().orElseThrow(AppDependencySecretService::invalidSource);
            PlatformMiddlewareInstance instance = instances.selectByPrimaryKey(dep.getInstanceId());
            // 复制凭据前核对源实例的存续状态、租户和集群，避免跨范围引用。
            if (instance == null || instance.getDeletedAt() != null || !tenant.equals(instance.getTenantId())
                    || !req.getClusterId().equals(instance.getClusterId()) || isBlank(instance.getNamespace())
                    || !instance.getNamespace().equals(copy.getSourceNamespace())
                    || req.getNamespace().equals(copy.getSourceNamespace())
                    || !tenants.hasNamespaceAccess(tenant, req.getClusterId(), instance.getNamespace())) {
                throw invalidSource();
            }
            boolean auth = "milvus".equals(instance.getCode()) && !isBlank(instance.getSpecJson())
                    && json.readTree(instance.getSpecJson()).path("authEnabled").asBoolean(false);
            String expected = AppDependencySecretRequestDTO.credentialName(instance.getCode(), instance.getName(), auth);
            if (expected == null || !expected.equals(copy.getSourceName())
                    || !AppDependencySecretRequestDTO.mirrorSecretName(req.getAppId(), dep.getDepKey(), expected)
                            .equals(copy.getTargetName())) {
                throw invalidSource();
            }
            approved.put(copy.getTargetName(), AppDependencySecretRequestDTO.credentialKeys(instance.getCode(), auth));
        }
        return approved;
    }

    private static CloudPlatformException invalidSource() {
        return new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "依赖实例或凭据来源与应用登记不符");
    }

    /** 同步应用引用的依赖凭据到目标命名空间。 */
    public void sync(AppDependencySecretRequestDTO req) {
        if (isBlank(req.getClusterId()) || isBlank(req.getNamespace()) || isBlank(req.getAppId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "依赖 Secret 同步参数不完整");
        }
        List<AppDependencySecretRequestDTO.Copy> copies = req.getCopies() == null
                ? List.of() : req.getCopies();
        // 按应用登记的中间件依赖核实必需的复制项，按目标名称记录允许复制的键。
        Map<String, Set<String>> approved = verifySources(req, copies);
        // 后续校验源 Secret 时使用当前集群和应用的凭据范围。
        BusinessCredentials.Scope scope = credentials.scope(req.getClusterId(), req.getContext());
        // 目标副本的读写和清理都使用应用租户的身份。
        KubernetesClient client = clients.getTenantClient(req.getClusterId(), req.getContext().tenantId());
        Set<String> wanted = new LinkedHashSet<>();
        for (AppDependencySecretRequestDTO.Copy copy : copies) {
            if (isBlank(copy.getSourceNamespace()) || isBlank(copy.getSourceName())
                    || isBlank(copy.getTargetName())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "依赖 Secret 同步参数不完整");
            }
            // 暂不复制的依赖仍计入保留集合，清理时不能误删正在使用的副本。
            wanted.add(copy.getTargetName());
            if (!copy.isRequired()) {
                continue;
            }
            // 旧副本可能仍由运行中的 Pod 使用。禁止新引用和同步，不在无关发布中顺带删除。
            log.info("同步应用依赖凭据 app={} cluster={} tenant={} from={} to={}", req.getAppId(),
                    req.getClusterId(), req.getContext().tenantId(), copy.getSourceNamespace(), req.getNamespace());
            // 用管理端客户端跨空间读取来源，核实来源后只将允许的键写到租户空间。
            copyOne(clients.getAdminClient(req.getClusterId()), client, req.getNamespace(), req.getAppId(), copy, scope, approved.get(copy.getTargetName()));
        }
        if (!req.isSkipPrune()) {
            // 仅清理本应用管理且不在本次保留集合中的副本。
            prune(client, req.getNamespace(), req.getAppId(), wanted);
        }
    }

    /** 复制单个引用对应的凭据资源。 */
    private void copyOne(KubernetesClient reader, KubernetesClient client, String namespace, String appId,
                         AppDependencySecretRequestDTO.Copy copy, BusinessCredentials.Scope scope, Set<String> keys) {
        String source = copy.getSourceNamespace() + "/" + copy.getSourceName();
        Secret from = reader.secrets().inNamespace(copy.getSourceNamespace())
                .withName(copy.getSourceName()).get();
        if (from == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "依赖的凭据 Secret 不存在：" + source);
        }
        // 复制前再次核对实际读到的 Secret 是否匹配已授权的来源和目标。
        scope.requireSource(from, copy.getSourceNamespace(), copy.getSourceName(), copy.getTargetName());
        // 只取该依赖允许同步的键，避免将源 Secret 的其他条目带入应用空间。
        Map<String, String> data = BusinessCredentials.mirrorData(from, keys, source);
        Secret existing = client.secrets().inNamespace(namespace).withName(copy.getTargetName()).get();
        if (existing != null && !ours(existing, appId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "应用命名空间里已有同名的 Secret " + copy.getTargetName() + "，不是平台复制的，不能覆盖");
        }
        Secret target = new SecretBuilder()
                .withNewMetadata()
                .withName(copy.getTargetName())
                .withNamespace(namespace)
                .addToLabels(MANAGED_BY_LABEL, MANAGED_BY_VALUE)
                .addToLabels(APP_ID_LABEL, appId)
                .addToAnnotations(SOURCE_ANNOTATION, source)
                .endMetadata()
                .withType(from.getType())
                .withData(data)
                .build();
        client.secrets().inNamespace(namespace).resource(target)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }

    /** 本应用复制出来、但这次不在清单里的副本删掉：移除依赖 / 换绑实例后不留孤儿。 */
    private void prune(KubernetesClient client, String namespace, String appId, Set<String> keep) {
        List<Secret> existing = client.secrets().inNamespace(namespace)
                .withLabels(Map.of(MANAGED_BY_LABEL, MANAGED_BY_VALUE, APP_ID_LABEL, appId))
                .list().getItems();
        for (Secret secret : existing) {
            String name = secret.getMetadata() == null ? null : secret.getMetadata().getName();
            if (name == null || keep.contains(name)) {
                continue;
            }
            client.secrets().inNamespace(namespace).withName(name).delete();
        }
    }

    private static boolean ours(Secret secret, String appId) {
        Map<String, String> labels = secret.getMetadata() == null ? null : secret.getMetadata().getLabels();
        return labels != null && MANAGED_BY_VALUE.equals(labels.get(MANAGED_BY_LABEL))
                && appId.equals(labels.get(APP_ID_LABEL));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}

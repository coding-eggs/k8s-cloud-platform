package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListMeta;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 固定发布的归属和版本检查。只保存组件的静态标识，每次检查都从调用方传入的集群读取资源。
 *
 * @param code 安装时写入 Helm 发布记录的平台组件编码
 * @param displayName 检查失败时展示的组件名称
 * @param target 当前组件允许管理的固定发布
 */
record ComponentReleaseGuard(String code, String displayName, ComponentUninstallTarget target) {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> REMOVABLE_STATES = Set.of("deployed", "superseded", "failed");

    /** 不能按平台标签过滤，否则混入同名发布的外部修订会被漏掉。 */
    List<Secret> history(KubernetesClient client) {
        return complete(client.secrets().inNamespace(target.namespace())
                .withLabel("owner", "helm").withLabel("name", target.releaseName()).list());
    }

    /** 对命名空间内和集群级资源均核对 Helm 管理者和完整发布标识。对象本身的名称、作用域由组件核对。 */
    boolean owns(ObjectMeta meta) {
        return meta != null && meta.getLabels() != null && meta.getAnnotations() != null
                && "Helm".equals(meta.getLabels().get("app.kubernetes.io/managed-by"))
                && target.releaseName().equals(meta.getAnnotations().get("meta.helm.sh/release-name"))
                && target.namespace().equals(meta.getAnnotations().get("meta.helm.sh/release-namespace"));
    }

    /** 核对 Helm 存储格式和平台标签，返回 Secret 名称中的修订号，不读取发布内容。 */
    long revision(Secret secret, String cluster, boolean uninstall) {
        ObjectMeta meta = secret == null ? null : secret.getMetadata();
        String prefix = "sh.helm.release.v1." + target.releaseName() + ".v";
        if (meta == null || !target.namespace().equals(meta.getNamespace()) || meta.getName() == null
                || !"helm.sh/release.v1".equals(secret.getType()) || !meta.getName().startsWith(prefix)) {
            throw blocked("release 记录格式不符，不能接管");
        }
        Map<String, String> labels = meta.getLabels();
        String revision = meta.getName().substring(prefix.length());
        if (labels == null || !revision.matches("[1-9][0-9]*")
                || !revision.equals(labels.getOrDefault("version", revision))
                || !"helm".equals(labels.get("owner")) || !target.releaseName().equals(labels.get("name"))
                || !"true".equals(labels.get("platform.coding/managed"))
                || !code.equals(labels.get("platform.coding/component"))
                || !cluster.equals(labels.get("platform.coding/cluster"))) {
            throw blocked("release 不属于当前平台集群，不能接管");
        }
        // 保留失败安装的清理入口，进行中的发布和未知状态不允许发起卸载。
        if (uninstall && !REMOVABLE_STATES.contains(labels.getOrDefault("status", ""))) {
            throw blocked("发布仍在变更或状态未知，请先核对 Helm 发布");
        }
        return Long.parseLong(revision);
    }

    /** 分页未读完时无法排除业务占用，也不能确认所有发布修订的归属。 */
    <T extends HasMetadata> List<T> complete(KubernetesResourceList<T> page) {
        ListMeta meta = page == null ? null : page.getMetadata();
        boolean partial = meta != null && (meta.getContinue() != null && !meta.getContinue().isBlank()
                || meta.getRemainingItemCount() != null && meta.getRemainingItemCount() != 0
                || meta.getShardInfo() != null);
        if (page == null || page.getItems() == null || partial) {
            throw blocked("资源列表不完整，请重新探测");
        }
        return page.getItems();
    }

    /** 同名重建和原地更新都使已确认的版本失效，正在删除的对象不能参与确认。 */
    String versionOf(ObjectMeta metadata) {
        if (metadata == null || metadata.getName() == null || metadata.getName().isBlank()
                || metadata.getUid() == null || metadata.getUid().isBlank() || metadata.getDeletionTimestamp() != null
                || metadata.getResourceVersion() == null || metadata.getResourceVersion().isBlank()) {
            throw blocked("资源身份或版本不完整，请重新预检");
        }
        return JSON.writeValueAsString(List.of(metadata.getName(), metadata.getUid(), metadata.getResourceVersion()));
    }

    private CloudPlatformException blocked(String reason) {
        return new CloudPlatformException(EnumResponseType.ERROR, displayName + " " + reason);
    }
}

package com.coding.platformapi.registry;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.services.K8sProvisioningService;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ComponentFeatureGuard;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 「Harbor 装在哪些集群、访问地址是什么」的**唯一真相源**。
 *
 * <p>抽出来是因为它有两个消费方，而其中一个会把另一个拖进循环依赖：
 * {@code CredentialService} 要拒掉「地址指向平台 Harbor」的手工新建（spec §6.4.2 规则 2），
 * 而 {@code HarborRegistryService} 依赖 {@code CredentialService}。
 * 放在本类里，两边都只往下指。
 *
 * <p>安装快照提供地址和归属，清理或显示台账时仍需该地址。实际使用受管仓库时还要核对当前组件状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HarborInstallLocator {

    /** 组件 code（与 {@code ClusterComponentCatalog} 一致） */
    static final String COMPONENT = "harbor";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PlatformComponentOperationMapper operations;
    private final K8sProvisioningService provisioning;
    private final ClusterComponentService components;

    /**
     * 访问方式：地址（可能带端口）+ 是否 HTTPS
     *
     * @param host Harbor 主机地址
     * @param https 是否使用 HTTPS
     */
    public record Access(String host, boolean https) {
        /** 带 scheme 的基址，例如 {@code https://harbor.ackcp.cloud} */
        public String baseUrl() {
            return (https ? "https://" : "http://") + host;
        }
    }

    /**
     * 某个集群上装着的 Harbor
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param access Harbor 访问信息
     * @param exposeMode 对外暴露方式
     */
    public record InstalledHarbor(String clusterId, String clusterName, Access access,
                                  String exposeMode) {
    }

    /** 列出已识别的 Harbor 安装信息。 */
    public List<InstalledHarbor> all() {
        List<InstalledHarbor> out = new ArrayList<>();
        for (K8sCluster c : provisioning.enabledClusters()) {
            // 管理入口只展示当前安装，历史地址仅供清理使用。
            PlatformComponentOperation op = InstallHistory.installation(
                    operations.selectLatestSuccess(c.getClusterId(), COMPONENT));
            if (op == null) {
                continue;
            }
            Map<?, ?> harbor = harborBlock(op.getValuesSnapshot());
            Access access = accessOf(harbor);
            if (access == null) {
                continue;
            }
            out.add(new InstalledHarbor(c.getClusterId(), c.getClusterName(), access,
                    harbor.get("exposeMode") instanceof String s ? s : null));
        }
        return out;
    }

    /** 查询当前安装地址。同步、浏览和拉取还需检查提供服务的集群。 */
    public Access currentAccess(String clusterId) {
        // 先取原始最新记录再排除成功卸载，避免重新选中更早的 Harbor。
        PlatformComponentOperation op = InstallHistory.installation(operations.selectLatestSuccess(clusterId, COMPONENT));
        return op == null ? null : accessOf(harborBlock(op.getValuesSnapshot()));
    }

    /** 历史记录只用于定位和清理。同步、浏览和拉取必须检查提供服务的集群。 */
    public Access access(String clusterId) {
        PlatformComponentOperation op = operations.selectLatestSuccess(clusterId, COMPONENT);
        // 只从最近成功记录的 Harbor 配置块解析入口，不用失败尝试覆盖已有地址。
        return op == null ? null : accessOf(harborBlock(op.getValuesSnapshot()));
    }

    /**
     * 一次探测同时给出不可用原因或降级提醒。手工配置的外部地址不依赖集群内的 Harbor。
     *
     * @param issue 阻断使用的问题
     * @param warning 非阻断警告
     */
    public record Gate(String issue, String warning) {
        public static final Gate CLEAR = new Gate(null, null);
        public static final Gate MISSING = new Gate("找不到平台 Harbor 安装记录，请检查管理集群的组件状态", null);

        /**
         * 阻断原因优先于降级提醒。存在阻断原因或提醒仅含空白时，清空提醒，避免同时展示两类状态。
         *
         * @param issue 阻止使用 Harbor 的原因，为 {@code null} 表示未发现阻断项
         * @param warning 仍可使用 Harbor 时的降级提醒
         */
        public Gate {
            if (issue != null || (warning != null && warning.isBlank())) {
                warning = null;
            }
        }
    }

    /**
     * 结合本地仓库组件状态判断 Harbor 的可用条件。
     *
     * @param clusterId 目标集群标识
     */
    public Gate gate(String clusterId) {
        try {
            ComponentFlagDTO flag = components.localRegistryFlag(clusterId);
            return new Gate(ComponentFeatureGuard.unavailableReason(flag), flag == null ? null : flag.warning());
        } catch (RuntimeException e) {
            log.warn("无法读取集群 {} 的 Harbor 组件状态", clusterId, FailureDiagnostics.diagnostic(e));
            return new Gate("暂时无法获取 Harbor 状态，请重新探测", null);
        }
    }

    /**
     * 仅返回阻止使用平台 Harbor 的原因。探测失败按不可用处理，单独的降级提醒不阻止使用。
     *
     * @param clusterId 待探测的集群标识
     * @return 阻断原因，无阻断项时为 {@code null}
     */
    public String unavailableReason(String clusterId) {
        return gate(clusterId).issue();
    }

    /** 受管凭据即使失去安装记录也不能作为外部连接继续使用。 */
    public Gate endpointGate(String endpoint, boolean managed) {
        String host = canonicalHost(endpoint);
        for (InstalledHarbor installation : all()) {
            if (host.equalsIgnoreCase(canonicalHost(installation.access().host()))) {
                return gate(installation.clusterId());
            }
        }
        return managed ? Gate.MISSING : Gate.CLEAR;
    }

    /** 检查 Harbor 端点配置。 */
    public String endpointIssue(String endpoint, boolean managed) {
        return endpointGate(endpoint, managed).issue();
    }

    /** 校验并取得 Harbor 访问地址。 */
    public void requireEndpoint(String endpoint) {
        String issue = endpointIssue(endpoint, true);
        if (issue != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, issue);
        }
    }

    /**
     * 这个地址是不是**平台自己装的那台** Harbor。
     *
     * <p>比较前两边都归一成 {@code host[:port]}（去 scheme、去路径、忽略大小写）——
     * 用户输入的形态不受控，直接比字符串必然漏。
     */
    public boolean isPlatformHost(String endpoint) {
        String h = canonicalHost(endpoint);
        if (h.isEmpty()) {
            return false;
        }
        return all().stream().anyMatch(i -> h.equalsIgnoreCase(canonicalHost(i.access().host())));
    }

    /**
     * 比较用的 host 归一：在 {@link #hostOf} 之上再去掉**默认端口**。
     * <p>route 暴露时安装记录里写的是 {@code harbor.ackcp.cloud}（不带端口），
     * 而用户手填 {@code https://harbor.ackcp.cloud:443} 是同一台机器 —— 不归一就会长出一条
     * spec §3.3 明说要拒的"假的平台连接"。
     */
    public static String canonicalHost(String endpoint) {
        String h = hostOf(endpoint);
        if (h.endsWith(":443")) {
            return h.substring(0, h.length() - 4);
        }
        if (h.endsWith(":80")) {
            return h.substring(0, h.length() - 3);
        }
        return h;
    }

    /** endpoint → {@code host[:port]}；容错到「喂什么都返回一个字符串」 */
    public static String hostOf(String endpoint) {
        String e = endpoint == null ? "" : endpoint.trim();
        int scheme = e.indexOf("://");
        if (scheme >= 0) {
            e = e.substring(scheme + 3);
        }
        int slash = e.indexOf('/');
        return (slash >= 0 ? e.substring(0, slash) : e).trim();
    }

    private static Map<?, ?> harborBlock(String snapshot) {
        if (snapshot == null) {
            return null;
        }
        try {
            Map<?, ?> root = JSON.readValue(snapshot, Map.class);
            if (!(root.get("__platform") instanceof Map<?, ?> platform)
                    || !(platform.get("harbor") instanceof Map<?, ?> harbor)) {
                return null;
            }
            return harbor;
        } catch (Exception e) {
            log.warn("Harbor 安装快照无法解析", FailureDiagnostics.diagnostic(e));
            return null;
        }
    }

    private static Access accessOf(Map<?, ?> harbor) {
        if (harbor == null) {
            return null;
        }
        // externalHost = 拼好端口的 authority（nodePort / loadBalancer 必须带端口）
        Object host = harbor.get("externalHost");
        if (!(host instanceof String s) || s.isBlank()) {
            host = harbor.get("host");
        }
        if (!(host instanceof String authority) || authority.isBlank()) {
            return null;
        }
        return new Access(authority, Boolean.TRUE.equals(harbor.get("https")));
    }
}

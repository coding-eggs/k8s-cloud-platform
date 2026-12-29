package com.coding.platformapi.images;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.image.ImageReference;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.HarborRegistryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 镜像来源（平台 Harbor / 官方）的解析与改写入口。
 *
 * <p>地址解析顺序：**集群列**（{@code k8s_cluster.image_registry_host}）→ **本集群 Harbor 组件的安装记录**
 * （上一次成功安装的 externalHost）→ **管理集群（MANAGEMENT）上 Harbor 的安装记录**
 * → **平台默认**（{@code platform.image-registry.host}）。
 * 都空、或 {@code platform.image-registry.enabled=false} 时视为「官方」，改写是恒等函数。
 *
 * <p>为什么地址不是单独配一份：镜像仓库就是 Harbor，装在哪、用的什么域名，安装记录里已经有了；
 * 再让管理员配一遍必然漂移（历史上 {@code object_storage_url} 就吃过这个亏）。
 * 第四步单独存在，是因为**业务集群装不了 Harbor**：不自动回退到管理集群那一个的话，
 * 每个业务集群都要手工填地址，忘了就静默走官方源。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImageRegistryService {

    private static final String MISSING_SOURCE = "未配置可用的平台镜像仓库，请先安装 Harbor 或配置镜像源";
    private final ClusterService clusterService;
    private final HarborRegistryService harborRegistry;

    @Value("${platform.image-registry.host:}")
    String defaultHost = "";

    /** 额外路径前缀；**留空 = 一上游一项目**（镜像的项目名就是上游主机，如 quay.io） */
    @Value("${platform.image-registry.project:}")
    String defaultProject = "";

    @Value("${platform.image-registry.enabled:true}")
    boolean enabled = true;

    /** 该集群的镜像仓库（host 不带 scheme）；未配置 → {@link ImageRegistry#OFFICIAL} */
    public ImageRegistry resolve(String clusterId) {
        ImageRegistry target = configured(clusterId);
        return target.enabled() && harborRegistry.imageSourceIssue(target.host()) != null
                ? ImageRegistry.OFFICIAL : target;
    }

    /** 显式选择平台仓库前检查实际镜像来源；业务集群可以使用管理集群或外部镜像源。 */
    public String platformIssue(String clusterId) {
        Source source = source(clusterId);
        return source == null ? MISSING_SOURCE : harborRegistry.imageSourceIssue(source.host());
    }

    /**
     * 管理端仅展示来源类型，不将内部仓库地址、项目或集群标识带入功能旗标。
     *
     * @param label 镜像来源显示名称
     * @param gate Harbor 可用性检查结果
     */
    public record PlatformSource(String label, HarborInstallLocator.Gate gate) {}

    /**
     * 读取平台镜像源配置。
     *
     * @param clusterId 目标集群标识
     */
    public PlatformSource platformSource(String clusterId) {
        // 仓库探测失败时，组件清单和官方源选项仍应可用。
        Source source = null;
        try {
            source = source(clusterId);
            return source == null
                    ? new PlatformSource(null, new HarborInstallLocator.Gate(MISSING_SOURCE, null))
                    : new PlatformSource(source.label(), harborRegistry.imageSourceGate(source.host()));
        } catch (RuntimeException e) {
            log.warn("无法确认集群 {} 的平台镜像源，异常类型={}", clusterId, e.getClass().getSimpleName());
            return new PlatformSource(source == null ? null : source.label(),
                    new HarborInstallLocator.Gate("暂时无法获取平台镜像源状态，请重新探测", null));
        }
    }

    /**
     * 检查平台镜像源的可用条件。
     *
     * @param clusterId 目标集群标识
     */
    public HarborInstallLocator.Gate platformGate(String clusterId) {
        return platformSource(clusterId).gate();
    }

    /**
     * 要求当前平台镜像源可供使用。
     *
     * @param clusterId 目标集群标识
     */
    public void requirePlatform(String clusterId) {
        String reason = platformIssue(clusterId);
        if (reason != null) {
            throw new CloudPlatformException(
                    EnumResponseType.OPERATION_NOT_SUPPORTED, "无法使用平台仓库：" + reason);
        }
    }

    private ImageRegistry configured(String clusterId) {
        Source source = source(clusterId);
        if (source == null) {
            return ImageRegistry.OFFICIAL;
        }
        // 使用集群指定的镜像项目，未指定时回退到平台默认项目。
        String project = firstNonBlank(clusterService.imageRegistryProject(clusterId), defaultProject);
        return new ImageRegistry(source.host(), project == null ? "" : project);
    }

    /**
     * 镜像源的主机地址和展示名称。
     *
     * @param host 镜像源主机地址
     * @param label 来源显示名称
     */
    private record Source(String host, String label) {
        static Source of(String raw, String label) {
            String host = stripScheme(raw);
            return host.isBlank() ? null : new Source(host, label);
        }
    }

    /** 改写、提交校验、组件页和业务集群的仓库旗标使用同一套来源优先级。 */
    private Source source(String clusterId) {
        if (!enabled) {
            return null;
        }
        // 依次查找集群指定仓库、本集群 Harbor、管理集群 Harbor 和平台默认仓库，首个非空地址优先。
        String host = clusterService.imageRegistryHost(clusterId);
        if (host != null && !host.isBlank()) {
            return Source.of(host, "集群指定的镜像仓库");
        }
        host = harborRegistry.harborHost(clusterId);
        if (host != null && !host.isBlank()) {
            return Source.of(host, "本集群 Harbor");
        }
        host = managementHarborHost(clusterId);
        if (host != null && !host.isBlank()) {
            return Source.of(host, "管理集群 Harbor");
        }
        return Source.of(defaultHost, "平台默认镜像仓库");
    }

    /**
     * 平台自身所在集群（{@code MANAGEMENT}）上装的那个 Harbor。
     *
     * <p>业务集群**装不了 Harbor** —— 只有管理集群有。不回退到这里的话，每上一个业务集群都得
     * 手工把地址填一遍，不填就静默退回官方源（2026-10-29 calico 一直从 quay.io 拉就是这个原因）。
     */
    private String managementHarborHost(String clusterId) {
        String management = clusterService.managementClusterId();
        if (management == null || management.isBlank() || management.equals(clusterId)) {
            return null;
        }
        return harborRegistry.harborHost(management);
    }

    /**
     * 按来源改写镜像地址：只有 {@code PLATFORM} 且仓库可用时才改，其余一律原样返回。
     *
     * <p>这就是「切回官方 = 行为回到今天」的开关。
     */
    public String rewrite(String clusterId, String image, ImageSource source) {
        if (image == null || image.isBlank() || source != ImageSource.PLATFORM) {
            return image;
        }
        ImageRegistry registry = resolve(clusterId);
        if (!registry.enabled()) {
            return image;
        }
        return ImageReference.parse(image).mirror(registry.host(), registry.project());
    }

    static String stripScheme(String host) {
        String s = host == null ? "" : host.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        return s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}

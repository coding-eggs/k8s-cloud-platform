package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.DeepMerge;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.SeaweedInstallRequest;
import com.coding.platformapi.services.StorageClassService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;

/** 校验 SeaweedFS 卷与副本需求，准备管理台和 S3 网关所需的身份。 */
@Component("seaweedfs")
@RequiredArgsConstructor
public final class SeaweedInstallHandler implements ComponentInstallHandler {

    /** SeaweedFS admin 管理台的口令 Secret：口令由 k8s-server 生成，platform-api 只传名字 */
    private static final String SEAWEED_ADMIN_SECRET = "platform-seaweedfs-admin";
    /** 容量格式：10Gi / 200Mi / 1Ti（不接受裸数字，避免 30 被当成 30 字节） */
    private static final Pattern SEAWEED_SIZE =
            Pattern.compile("^[1-9]\\d*(Mi|Gi|Ti)$");

    private final StorageClassService storageClasses;
    private final K8sComponentClient client;

    @Override
    public Prepared prepareInputs(InstallForm form) {
        InstallHistory history = form.history();
        if (!form.recipe().seaweedStorage()) {
            return Prepared.NONE;
        }
        Object saved = history.platformInputs().get("seaweed");
        // 从历史快照补齐未填的存储参数，再检查最终配置。
        SeaweedInstallRequest seaweed = resolveSeaweed(form.request().getSeaweed(), saved);
        // 存储类必须指定，卷容量要带单位，副本数按子组件分别限制。
        requireSeaweed(seaweed);
        // 校验合并后的 S3 地址，阻止将凭据、查询参数或片段带入安装配置。
        InstallSupport.requireSafeAddress("SeaweedFS S3", seaweed.getS3Endpoint());
        // 失败尝试可用于表单回填，但不能据此认为卷已经创建。
        SeaweedInstallRequest old = history.lastSuccess() == null ? null : resolveSeaweed(null, saved);
        if (old == null || !seaweed.getStorageClass().equals(old.getStorageClass())
                || seaweed.getMasterReplicas() > old.getMasterReplicas()
                || seaweed.getVolumeReplicas() > old.getVolumeReplicas()
                || !seaweed.getMasterSize().equals(old.getMasterSize())
                || !seaweed.getVolumeSize().equals(old.getVolumeSize())
                || !seaweed.getFilerSize().equals(old.getFilerSize())) {
            // 新装或存储需求变化时，检查所选存储类能否动态创建卷。
            storageClasses.requireProvisioning(form.request().getClusterId(),
                    Set.of(seaweed.getStorageClass()), "配置 SeaweedFS 存储");
        }
        return new SeaweedInstall(form.request().getClusterId(), seaweed);
    }

    /** 当前集群的配置与凭据准备保持一致，不在处理器单例中保存用户输入。 */
    @RequiredArgsConstructor
    private final class SeaweedInstall implements Prepared {
        private final String clusterId;
        private final SeaweedInstallRequest seaweed;

        @Override
        public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
            // 根据各子组件的存储结构填入容量、存储类和副本数。
            return applySeaweedValues(merged, seaweed);
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("storageClass", seaweed.getStorageClass());
            s.put("masterSize", seaweed.getMasterSize());
            s.put("volumeSize", seaweed.getVolumeSize());
            s.put("filerSize", seaweed.getFilerSize());
            s.put("masterReplicas", seaweed.getMasterReplicas());
            s.put("volumeReplicas", seaweed.getVolumeReplicas());
            s.put("s3Replicas", seaweed.getS3Replicas());
            s.put("adminEnabled", seaweed.getAdminEnabled());
            s.put("s3Endpoint", seaweed.getS3Endpoint());
            platform.put("seaweed", s);
        }

        @Override
        public void beforeInstall(List<ReleaseSpec> releases) {
            if (Boolean.TRUE.equals(seaweed.getAdminEnabled())) {
                // 仅开启管理台时，在主发布所在的命名空间准备口令。
                client.applySeaweedAdminSecret(clusterId, releaseNamespace(releases), SEAWEED_ADMIN_SECRET);
            }
            // 即使关闭管理台，S3 网关仍需平台管理身份。
            client.ensureSeaweedS3Config(clusterId);
        }
    }

    /** 用历史快照和默认值补齐表单，存储类没有默认值，由 {@link #requireSeaweed} 校验。 */
    @SuppressWarnings("unchecked")
    private SeaweedInstallRequest resolveSeaweed(SeaweedInstallRequest requested, Object previous) {
        Map<String, Object> prev = previous instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        SeaweedInstallRequest out = new SeaweedInstallRequest();
        out.setStorageClass(firstNonBlank(requested == null ? null : requested.getStorageClass(),
                asString(prev.get("storageClass"))));
        out.setMasterSize(firstNonBlank(requested == null ? null : requested.getMasterSize(),
                asString(prev.get("masterSize")), "1Gi"));
        out.setVolumeSize(firstNonBlank(requested == null ? null : requested.getVolumeSize(),
                asString(prev.get("volumeSize")), "30Gi"));
        out.setFilerSize(firstNonBlank(requested == null ? null : requested.getFilerSize(),
                asString(prev.get("filerSize")), "10Gi"));
        // 副本数只取正整数，本次值无效时依次回退到快照值和默认值 1。
        out.setMasterReplicas(firstPositive(requested == null ? null : requested.getMasterReplicas(),
                positiveOrNull(prev.get("masterReplicas")), 1));
        // 数据卷副本数优先使用本次正整数，其次取快照中的有效值，默认一个副本。
        out.setVolumeReplicas(firstPositive(requested == null ? null : requested.getVolumeReplicas(),
                positiveOrNull(prev.get("volumeReplicas")), 1));
        // S3 网关独立解析副本数，不沿用数据卷的副本配置。
        out.setS3Replicas(firstPositive(requested == null ? null : requested.getS3Replicas(),
                positiveOrNull(prev.get("s3Replicas")), 1));
        // 管理界面保留显式关闭的选择，历史值也未指定时默认关闭。
        out.setAdminEnabled(firstBoolean(requested == null ? null : requested.getAdminEnabled(),
                prev.get("adminEnabled") instanceof Boolean b ? b : null, false));
        // 请求和快照都没有 S3 地址时，使用配方推导出的集群内地址。
        out.setS3Endpoint(firstNonBlank(requested == null ? null : requested.getS3Endpoint(),
                asString(prev.get("s3Endpoint")),
                // 表单默认值 = 集群内地址；**不能**拿平台的拨号配置当默认值（开发环境那条 port-forward
                // 一旦被写进快照，就变成「别的集群来连这个 S3」的声明值了）
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint()));
        return out;
    }

    /**
     * 对象存储的必填/取值边界。
     *
     * <p>⭐ StorageClass 必须非空：chart 的模板无条件渲染 {@code storageClassName: {{ .Values.*.storageClass }}}，
     * 空串在 K8s 里是「不用动态供给」，装完是一组永远 Pending 的 PVC —— 而 helm 会显示成功。
     * 这与 editableValues 里「空串跳过」的语义不同（那边是标量路径，可以真的省略这个键）。
     */
    private void requireSeaweed(SeaweedInstallRequest s) {
        if (s == null || isBlank(s.getStorageClass())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请选择对象存储的 StorageClass（PVC 需要动态供给，留空会装出一组永远 Pending 的卷）");
        }
        // 三类数据卷的容量都必须带 Mi、Gi 或 Ti 单位，避免裸数字被当作字节数。
        requireSeaweedSize("master（raft 日志/快照）", s.getMasterSize());
        requireSeaweedSize("volume（数据盘）", s.getVolumeSize());
        requireSeaweedSize("filer（元数据）", s.getFilerSize());
        // master 接受 1 到 3 个副本，volume 和 S3 网关分别使用各自的上限。
        requireSeaweedReplicas("master", s.getMasterReplicas(), 1, 3);
        requireSeaweedReplicas("volume", s.getVolumeReplicas(), 1, 20);
        requireSeaweedReplicas("s3 网关", s.getS3Replicas(), 1, 10);
    }

    private void requireSeaweedSize(String label, String size) {
        if (isBlank(size) || !SEAWEED_SIZE.matcher(size).matches()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "对象存储的 " + label + " 容量格式不对（应形如 10Gi / 200Mi）：" + size);
        }
    }

    private void requireSeaweedReplicas(String label, Integer replicas, int min, int max) {
        if (replicas == null || replicas < min || replicas > max) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "对象存储的 " + label + " 副本数必须在 " + min + "~" + max + " 之间");
        }
    }

    /**
     * 把表单参数拼成 chart 的嵌套 values。
     *
     * <p>本方法在 {@link InstallValues#merge} 之后执行，所以覆盖的是「契约值合并完」的结果；
     * SeaweedFS 的 recipe 有意不在契约里写这几块（否则契约会压掉用户的选择）。
     */
    private static List<ReleaseSpec> applySeaweedValues(List<ReleaseSpec> releases, SeaweedInstallRequest s) {
        Map<String, Object> values = new LinkedHashMap<>();
        // master 和 filer 的卷配置写入 data，volume 按数据目录写入 dataDirs。
        values.put("master", Map.of("replicas", s.getMasterReplicas(),
                "data", pvcValues(s.getMasterSize(), s.getStorageClass())));
        values.put("volume", Map.of("replicas", s.getVolumeReplicas(),
                "dataDirs", List.of(Map.of(
                        "name", "data",
                        "type", "persistentVolumeClaim",
                        "size", s.getVolumeSize(),
                        "storageClass", s.getStorageClass(),
                        // 0 = 按磁盘自动算每个盘能放多少个卷（chart 文档的推荐做法）
                        "maxVolumes", 0))));
        values.put("filer", Map.of("data", pvcValues(s.getFilerSize(), s.getStorageClass())));
        values.put("s3", Map.of("replicas", s.getS3Replicas()));

        // admin 管理台：默认不装；打开时**必须**引用平台生成的凭证 Secret ——
        // chart 从 4.46 起，admin 绑定非 loopback 地址（0.0.0.0）而没有口令时会直接退出
        Map<String, Object> admin = new LinkedHashMap<>();
        admin.put("enabled", Boolean.TRUE.equals(s.getAdminEnabled()));
        if (Boolean.TRUE.equals(s.getAdminEnabled())) {
            admin.put("secret", Map.of(
                    "existingSecret", SEAWEED_ADMIN_SECRET,
                    "userKey", "username",
                    "pwKey", "password"));
        }
        values.put("admin", admin);

        List<ReleaseSpec> out = new ArrayList<>(releases.size());
        // 用本次存储表单覆盖各 release 对应的卷和副本设置，保留其他配置。
        for (ReleaseSpec r : releases) {
            out.add(r.withContractValues(DeepMerge.merge(r.contractValues(), values)));
        }
        return out;
    }

    private static Map<String, Object> pvcValues(String size, String storageClass) {
        return Map.of("type", "persistentVolumeClaim", "size", size, "storageClass", storageClass);
    }

    private static Integer positiveOrNull(Object value) {
        if (value instanceof Number n) {
            return n.intValue() > 0 ? n.intValue() : null;
        }
        return null;
    }

    private static Integer firstPositive(Integer requested, Integer previous, Integer fallback) {
        if (requested != null && requested > 0) {
            return requested;
        }
        return previous != null && previous > 0 ? previous : fallback;
    }

    private static Boolean firstBoolean(Boolean requested, Boolean previous, boolean fallback) {
        if (requested != null) {
            return requested;
        }
        return previous != null ? previous : fallback;
    }

    /** 组件本体（主 release）所在的命名空间；没有主标记时退回第一个 */
    private static String releaseNamespace(List<ReleaseSpec> releases) {
        return releases.stream().filter(ReleaseSpec::primary).findFirst()
                .orElse(releases.get(0)).namespace();
    }
}

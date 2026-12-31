package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8score.util.KubernetesRejection;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch 适配器（ECK，`elasticsearch.k8s.elastic.co/v1`）。
 *
 * <p>用一个 nodeSet（name=default）承载全部节点：`count` 控制节点数，
 * `volumeClaimTemplates` 控制每节点的数据盘。`node.store.allow_mmap: false` 是为了不要求宿主机调
 * `vm.max_mmap_count`（官方 sample 同款取舍，代价是性能略降）。
 *
 * <p><b>凭据</b>：ECK 默认开启安全，生成 `elastic` 用户密码到 {@code <name>-es-elastic-user} Secret，
 * 平台不写口令 Secret。版本必须落在 ECK 3.5 支持的范围内，否则 ECK 会拒绝而不是降级。
 */
@Slf4j
@Component
public class ElasticsearchMiddlewareAdapter implements MiddlewareAdapter {

    private static final String GROUP = "elasticsearch.k8s.elastic.co";
    private static final String VERSION = "v1";
    private static final String DEFAULT_ES_VERSION = "9.5.0";

    /** ES 官方镜像前缀（initContainer 装插件用，必须与实例同版本） */
    private static final String KIBANA_IMAGE_PREFIX = "docker.elastic.co/kibana/kibana:";
    private static final String ES_IMAGE_PREFIX = "docker.elastic.co/elasticsearch/elasticsearch:";
    /**
     * IK zip 的分发根：平台对象存储的「弹性插件桶」（匿名可读），URL = 前缀 + {@code <ES 版本>.zip}。
     *
     * <p>为什么不直连上游：{@code get.infini.cloud} 是第三方站点，内网/断网环境根本下不到；
     * 仓库里每升一次 ES 版本就往桶里放一份对应版本的 IK（见 elasticsearch README §2.3），
     * 分发点跟着平台走。
     */
    static final String DEFAULT_IK_DOWNLOAD_PREFIX =
            "http://seaweedfs-s3.platform-storage:8333/t-25c6a969-elastic-plugins/analysis-ik/";

    /** 覆盖分发根（别的部署桶名/地址不同）：{@code platform.middleware.es.ik-download-prefix}，留空用默认 */
    @Value("${platform.middleware.es.ik-download-prefix:}")
    String ikDownloadPrefixOverride = "";
    static final String PLUGINS_VOLUME = "elasticsearch-plugins";
    /** initContainer 也要写资源：命名空间有 limits 配额时，没资源的容器会被直接拒 */
    static final Map<String, Object> INIT_CONTAINER_RESOURCES = Map.of(
            "requests", Map.of("cpu", "100m", "memory", "128Mi"),
            "limits", Map.of("cpu", "500m", "memory", "512Mi"));

    /**
     * 幂等地把 IK 的 initContainer + 共享 plugins 卷挂到 podSpec（创建和后续编辑共用）。
     *
     * <p>IK 不随官方镜像发布：initContainer 把 zip 下载解到 emptyDir，ES 容器挂同一个卷。
     * ⚠️ 不能用 {@code bin/elasticsearch-plugin install}：它会对 config 目录 chown，而 ECK 默认
     * runAsNonRoot + drop ALL，实测报 Operation not permitted。
     *
     * @return true = 本次新加了；false = 已经装过（编辑时重复提交不会重复加）
     */
    @SuppressWarnings("unchecked")
    private boolean ensureIk(Map<String, Object> podSpec, Map<String, Object> esContainer,
                             String version, String initImage) {
        List<Object> inits = podSpec.get("initContainers") instanceof List<?> list
                ? new ArrayList<>((List<Object>) list) : new ArrayList<>();
        boolean installed = inits.stream().anyMatch(o ->
                o instanceof Map<?, ?> m && "install-ik".equals(m.get("name")));
        if (installed) {
            return false;
        }
        Map<String, Object> pluginsMount = Map.of("name", PLUGINS_VOLUME,
                "mountPath", "/usr/share/elasticsearch/plugins");
        Map<String, Object> init = new LinkedHashMap<>();
        init.put("name", "install-ik");
        init.put("image", initImage);
        init.put("command", List.of("sh", "-c",
                "set -e; cd /usr/share/elasticsearch/plugins; "
                        + "curl -fsSL --retry 3 -o ik.zip " + ikDownloadPrefix() + version + ".zip; "
                        + "mkdir -p analysis-ik; unzip -q -o ik.zip -d analysis-ik; rm -f ik.zip"));
        init.put("resources", INIT_CONTAINER_RESOURCES);
        init.put("volumeMounts", new ArrayList<>(List.of(pluginsMount)));
        inits.add(init);
        podSpec.put("initContainers", inits);

        List<Object> volumes = podSpec.get("volumes") instanceof List<?> list
                ? new ArrayList<>((List<Object>) list) : new ArrayList<>();
        volumes.add(Map.of("name", PLUGINS_VOLUME, "emptyDir", Map.of()));
        podSpec.put("volumes", volumes);

        List<Object> mounts = esContainer.get("volumeMounts") instanceof List<?> list
                ? new ArrayList<>((List<Object>) list) : new ArrayList<>();
        mounts.add(pluginsMount);
        esContainer.put("volumeMounts", mounts);
        return true;
    }

    /** 实际使用的分发根（带结尾斜杠）；配置为空时用 {@link #DEFAULT_IK_DOWNLOAD_PREFIX} */
    String ikDownloadPrefix() {
        String prefix = ikDownloadPrefixOverride == null ? "" : ikDownloadPrefixOverride.trim();
        if (prefix.isEmpty()) {
            prefix = DEFAULT_IK_DOWNLOAD_PREFIX;
        }
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }

    /**
     * CR 里是否装了 IK：看 nodeSets[].podTemplate.spec.initContainers 有没有 install-ik。
     *
     * <p>详情页回显「已安装」以此为准 —— 台账 spec_json 只有编辑补装成功时才回写，
     * 创建时就勾了 IK 的实例（以及补丁前建的实例）库里没有标记。
     */
    @Override
    public Boolean ikInstalled(GenericKubernetesResource live) {
        if (live == null) {
            return null;   // CR 没读到：交给台账兜底，别谎报「未安装」
        }
        Object spec = live.getAdditionalProperties().get("spec");
        Object nodeSets = spec instanceof Map<?, ?> m ? m.get("nodeSets") : null;
        if (!(nodeSets instanceof List<?> list)) {
            return false;
        }
        for (Object ns : list) {
            if (!(ns instanceof Map<?, ?> nodeSet)
                    || !(nodeSet.get("podTemplate") instanceof Map<?, ?> podTemplate)
                    || !(podTemplate.get("spec") instanceof Map<?, ?> podSpec)
                    || !(podSpec.get("initContainers") instanceof List<?> inits)) {
                continue;
            }
            if (inits.stream().anyMatch(o -> o instanceof Map<?, ?> c && "install-ik".equals(c.get("name")))) {
                return true;
            }
        }
        return false;
    }

    /** 关掉自签证书 = 该层用明文 HTTP */
    private static Map<String, Object> httpWithoutTls() {
        return Map.of("tls", Map.of("selfSignedCertificate", Map.of("disabled", true)));
    }

    private static boolean tlsEnabled(MiddlewareCreateRequestDTO req) {
        return !Boolean.FALSE.equals(req.getTls());
    }

    /** Kibana 侧车没有用户可调的资源入口，给一组固定值（够跑起来、也能过 limits 配额） */
    static final Map<String, Object> KIBANA_RESOURCES = Map.of(
            "requests", Map.of("cpu", "200m", "memory", "512Mi"),
            "limits", Map.of("cpu", "1", "memory", "1Gi"));

    /**
     * 业务指标的 exporter 边车。ES 9 已经没有 {@code /_prometheus/metrics}（真集群实测 404），
     * 只能靠外挂导出器；凭据 Secret 由 ECK 在 Pod 创建之前就生成好（实测早 1 秒）。
     */
    static final String EXPORTER_IMAGE = "quay.io/prometheuscommunity/elasticsearch-exporter:v1.7.0";
    static final int EXPORTER_PORT = 9114;
    static final Map<String, Object> EXPORTER_RESOURCES = Map.of(
            "requests", Map.of("cpu", "50m", "memory", "64Mi"),
            "limits", Map.of("cpu", "100m", "memory", "128Mi"));

    /** 把 exporter 容器挂进同一个 Pod（与 ES 容器共享网络，走 localhost 访问）。 */
    @SuppressWarnings("unchecked")
    static void addExporterSidecar(Map<String, Object> podSpec, String name, boolean tls,
                                   String image) {
        // 地址/TLS 必须走命令行参数：实测该镜像不认 ES_URI/ES_SKIP_TLS_VERIFY 这两个 env
        //（日志里仍是 http://localhost:9200，且证书校验因 CN 不含 localhost 而失败）。
        // 用户名/密码走 env 是有效的。
        List<String> args = new ArrayList<>();
        args.add("--es.uri=" + (tls ? "https://localhost:9200" : "http://localhost:9200"));
        if (tls) {
            args.add("--es.ssl-skip-verify");   // ECK 自签证书的 CN 不含 localhost
        }
        List<Object> env = new ArrayList<>();
        env.add(Map.of("name", "ES_USERNAME", "value", "elastic"));
        env.add(Map.of("name", "ES_PASSWORD", "valueFrom", Map.of("secretKeyRef",
                Map.of("name", name + "-es-elastic-user", "key", "elastic"))));
        Map<String, Object> exporter = new LinkedHashMap<>();
        exporter.put("name", "elasticsearch-exporter");
        exporter.put("image", image);
        exporter.put("args", args);
        exporter.put("env", env);
        exporter.put("ports", List.of(Map.of(
                "name", "metrics", "containerPort", EXPORTER_PORT, "protocol", "TCP")));
        exporter.put("resources", EXPORTER_RESOURCES);
        // ECK 在 Pod 级设了 runAsNonRoot：镜像里的用户是 nobody（非数字），kubelet 无法验证会拒绝启动
        exporter.put("securityContext", Map.of("runAsUser", 65534, "allowPrivilegeEscalation", false));
        List<Object> containers = podSpec.get("containers") instanceof List<?> list
                ? new ArrayList<>((List<Object>) list) : new ArrayList<>();
        containers.add(exporter);
        podSpec.put("containers", containers);
    }

    static final CustomResourceDefinitionContext CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup(GROUP).withVersion(VERSION).withKind("Elasticsearch")
            .withPlural("elasticsearches").withScope("Namespaced").build();

    /**
     * Kibana 与 ES 同名（跨 CRD 不冲突）：删除/状态都按实例名逐个 context 找，
     * 用 {@code <name>-kb} 这类派生名反而要额外记一份映射。
     */
    static final CustomResourceDefinitionContext KIBANA = new CustomResourceDefinitionContext.Builder()
            .withGroup("kibana.k8s.elastic.co").withVersion(VERSION).withKind("Kibana")
            .withPlural("kibanas").withScope("Namespaced").build();

    /**
     * Kibana CR 的资源体（创建与编辑补建共用）：版本/TLS 由调用方按 ES 决定。
     *
     * <p>必须带资源：命名空间有 limits.* 配额时，没写 requests/limits 的容器会被 quota 直接拒掉
     *（真集群验证：Kibana Pod 一直 Pending，事件是 must specify limits.cpu for: kibana）。
     */
    static Map<String, Object> kibanaSpec(String esName, String version, boolean tls, String image) {
        Map<String, Object> kibana = new LinkedHashMap<>();
        kibana.put("version", version);
        if (!(KIBANA_IMAGE_PREFIX + version).equals(image)) {
            kibana.put("image", image);
        }
        kibana.put("count", 1);
        kibana.put("elasticsearchRef", Map.of("name", esName));
        if (!tls) {
            kibana.put("http", httpWithoutTls());   // Kibana 跟着 ES 一起走 http/https
        }
        Map<String, Object> kibanaContainer = new LinkedHashMap<>();
        kibanaContainer.put("name", "kibana");
        kibanaContainer.put("resources", KIBANA_RESOURCES);
        kibana.put("podTemplate", Map.of("spec", Map.of("containers",
                new ArrayList<>(List.of(kibanaContainer)))));
        return kibana;
    }

    /** 线上 ES CR 的版本；CR 里没写就用平台默认（与创建时同一条兜底）。 */
    static String esVersion(GenericKubernetesResource es) {
        Object v = specOf(es).get("version");
        return v == null || String.valueOf(v).isBlank() ? DEFAULT_ES_VERSION : String.valueOf(v);
    }

    /**
     * 编辑时开/关 Kibana（{@code null} = 不处理）。
     *
     * <p>补建用**线上 ES CR** 的 version 与 TLS，不看台账：台账版本可能落后于集群实际
     *（ECK 升级或手工改过 CR），补出来的 Kibana 版本跟 ES 对不上就起不来。
     * 已存在时不动 —— 避免白白滚动重启一次。
     */
    @Override
    public boolean applyAccessory(KubernetesClient client, MiddlewareScaleRequestDTO req) {
        if (req.getKibana() == null) {
            return false;
        }
        String ns = req.getNamespace();
        String name = req.getName();
        GenericKubernetesResource kibana = client.genericKubernetesResources(KIBANA)
                .inNamespace(ns).withName(name).get();
        if (!req.getKibana()) {
            if (kibana == null) {
                return false;   // 本来就没有：幂等
            }
            // 只删 Kibana CR（及其 Pod）；ES、数据卷、凭据都不受影响
            client.genericKubernetesResources(KIBANA).inNamespace(ns).withName(name).delete();
            return true;
        }
        if (kibana != null) {
            return false;
        }
        GenericKubernetesResource es = client.genericKubernetesResources(CRD)
                .inNamespace(ns).withName(name).get();
        if (es == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        // 预查时没有同名 Kibana，按现有 ES 确定版本。后续使用统一字段管理器执行 SSA。
        String version = esVersion(es);
        // 根据线上 ES 的 TLS 设置和版本生成 Kibana 配置，镜像地址按本次请求的镜像源解析。
        client.genericKubernetesResources(KIBANA).inNamespace(ns)
                .resource(resource(name, ns, req.getInstanceId(), "kibana.k8s.elastic.co/" + VERSION,
                        "Kibana", kibanaSpec(name, version, tlsEnabled(specOf(es)),
                                Images.resolve(KIBANA_IMAGE_PREFIX + version, req))))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return true;
    }

    /** 返回关联的中间件类型编码。 */
    @Override
    public String code() {
        return "elasticsearch";
    }

    /** 声明实例是否使用平台提供的口令。 */
    @Override
    public boolean usesPlatformPassword() {
        return false;
    }

    /** 将实例创建参数转换为待提交的资源定义。 */
    @Override
    public List<CrSpec> buildCreate(MiddlewareCreateRequestDTO req) {
        int count = Math.max(1, req.getReplicas() == null ? 1 : req.getReplicas());
        String version = req.getVersion() == null || req.getVersion().isBlank()
                ? DEFAULT_ES_VERSION : req.getVersion();

        Map<String, Object> claimSpec = new LinkedHashMap<>();
        claimSpec.put("accessModes", List.of("ReadWriteOnce"));
        claimSpec.put("resources", Map.of("requests", Map.of("storage",
                req.getStorageSize() == null || req.getStorageSize().isBlank() ? "10Gi" : req.getStorageSize())));
        if (req.getStorageClass() != null && !req.getStorageClass().isBlank()) {
            claimSpec.put("storageClassName", req.getStorageClass());
        }

        // 可变结构：applyScale 会在原对象上改 count / resources
        Map<String, Object> container = new LinkedHashMap<>();
        container.put("name", "elasticsearch");
        container.put("resources", resourcesOf(req));
        Map<String, Object> podSpec = new LinkedHashMap<>();
        podSpec.put("containers", new ArrayList<>(List.of(container)));
        if (Boolean.TRUE.equals(req.getIk())) {
            // 用与 ES 同版本的镜像准备 IK 安装容器，主容器通过共享目录加载插件。
            ensureIk(podSpec, container, version, Images.resolve(ES_IMAGE_PREFIX + version, req));
        }
        if (Boolean.TRUE.equals(req.getMetricsEnabled())) {
            // 根据实例的 TLS 配置选择采集协议，Exporter 镜像也走本次指定的镜像源。
            addExporterSidecar(podSpec, req.getName(), tlsEnabled(req),
                Images.resolve(EXPORTER_IMAGE, req));
        }
        Map<String, Object> podTemplate = new LinkedHashMap<>();
        podTemplate.put("spec", podSpec);

        Map<String, Object> claim = new LinkedHashMap<>();
        claim.put("metadata", Map.of("name", "elasticsearch-data"));
        claim.put("spec", claimSpec);

        Map<String, Object> nodeSet = new LinkedHashMap<>();
        nodeSet.put("name", "default");
        nodeSet.put("count", count);
        nodeSet.put("config", Map.of("node.store.allow_mmap", false));
        nodeSet.put("podTemplate", podTemplate);
        nodeSet.put("volumeClaimTemplates", new ArrayList<>(List.of(claim)));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("version", version);
        // ECK 默认用 docker.elastic.co 的官方镜像；指定 spec.image 才能整簇走平台 Harbor
        String esImage = Images.resolve(ES_IMAGE_PREFIX + version, req);
        if (!esImage.equals(ES_IMAGE_PREFIX + version)) {
            spec.put("image", esImage);
        }
        spec.put("nodeSets", new ArrayList<>(List.of(nodeSet)));
        if (!tlsEnabled(req)) {
            // 关掉自签证书 = HTTP 明文（ECS HTTP 层的 TLS 由 selfSignedCertificate 控制）
            spec.put("http", httpWithoutTls());
        }
        List<CrSpec> out = new ArrayList<>();
        out.add(new CrSpec(CRD, resource(req, GROUP + "/" + VERSION, "Elasticsearch", spec)));

        if (Boolean.TRUE.equals(req.getKibana())) {
            // 附加的 Kibana 与主实例使用同一版本和 TLS 设置，资源排在 ES 之后。
            out.add(new CrSpec(KIBANA, resource(req, "kibana.k8s.elastic.co/" + VERSION, "Kibana",
                    kibanaSpec(req.getName(), version, tlsEnabled(req),
                            Images.resolve(KIBANA_IMAGE_PREFIX + version, req)))));
        }
        return out;
    }

    /**
     * 编辑时补开业务指标：给 nodeSet[0] 的 Pod 模板补 exporter 边车（幂等，Pod 会滚动重启）。
     * <p>地址与 TLS 必须走 args；securityContext 给数字 uid（ECK 的 runAsNonRoot 要求）。
     */
    @Override
    @SuppressWarnings("unchecked")
    public boolean ensureMetrics(GenericKubernetesResource live, CustomResourceDefinitionContext context,
                                 MiddlewareScaleRequestDTO req) {
        if (!"Elasticsearch".equals(context.getKind())) {
            return false;
        }
        Map<String, Object> spec = specOf(live);
        Object nodeSetsObj = spec.get("nodeSets");
        if (!(nodeSetsObj instanceof List<?> nodeSets) || nodeSets.isEmpty()
                || !(nodeSets.get(0) instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> nodeSet = (Map<String, Object>) nodeSets.get(0);
        Map<String, Object> podTemplate = nodeSet.get("podTemplate") instanceof Map<?, ?> pt
                ? (Map<String, Object>) pt : new LinkedHashMap<>();
        Map<String, Object> podSpec = podTemplate.get("spec") instanceof Map<?, ?> ps
                ? (Map<String, Object>) ps : new LinkedHashMap<>();
        List<Object> containers = podSpec.get("containers") instanceof List<?> list
                ? new ArrayList<>((List<Object>) list) : new ArrayList<>();
        boolean present = containers.stream().anyMatch(c -> c instanceof Map<?, ?> m
                && "elasticsearch-exporter".equals(m.get("name")));
        if (present) {
            return false;
        }
        podSpec.put("containers", containers);
        // 补装采集容器时以现有 ES 的名称和 TLS 状态为准，镜像源取自本次请求。
        addExporterSidecar(podSpec, live.getMetadata().getName(), tlsEnabled(spec),
                Images.resolve(EXPORTER_IMAGE, req));
        podTemplate.put("spec", podSpec);
        nodeSet.put("podTemplate", podTemplate);
        return true;
    }

    /** 线上 CR 当前是否开着 HTTP TLS（关掉时 exporter 走 http://）。{@code null} = 读不到 spec，按默认（开）。 */
    static boolean tlsEnabled(Map<String, Object> spec) {
        Object http = spec == null ? null : spec.get("http");
        if (http instanceof Map<?, ?> h && h.get("tls") instanceof Map<?, ?> t
                && t.get("selfSignedCertificate") instanceof Map<?, ?> s
                && Boolean.TRUE.equals(s.get("disabled"))) {
            return false;
        }
        return true;
    }

    /** 声明实例操作使用的自定义资源上下文。 */
    @Override
    public List<CustomResourceDefinitionContext> contexts() {
        return List.of(CRD);
    }

    /** 声明关联资源使用的操作上下文。 */
    @Override
    public List<CustomResourceDefinitionContext> accessoryContexts() {
        return List.of(KIBANA);
    }

    /** 将目标规模写入实例资源配置。 */
    @Override
    @SuppressWarnings("unchecked")
    public void applyScale(GenericKubernetesResource live, CustomResourceDefinitionContext context,
                           MiddlewareScaleRequestDTO req) {
        if ("Kibana".equals(context.getKind())) {
            return;   // Kibana 固定单副本，不随 ES 的节点数变化
        }
        Map<String, Object> spec = specOf(live);
        Object nodeSetsObj = spec.get("nodeSets");
        if (!(nodeSetsObj instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof Map<?, ?>)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "实例规格不可识别");
        }
        Map<String, Object> nodeSet = (Map<String, Object>) list.get(0);
        if (req.getReplicas() != null) {
            nodeSet.put("count", Math.max(1, req.getReplicas()));
        }
        // 节点数已按请求更新。模板不完整时保留这个改动，不创建缺失的容器或资源字段。
        if (!(nodeSet.get("podTemplate") instanceof Map<?, ?> podTemplate)
                || !(podTemplate.get("spec") instanceof Map<?, ?> podSpec)
                || !(podSpec.get("containers") instanceof List<?> containers) || containers.isEmpty()) {
            return;
        }
        Map<String, Object> esContainer = (Map<String, Object>) containers.get(0);
        // 只带 ik 的请求不能把资源字段抹掉
        if (req.getCpuRequest() != null || req.getCpuLimit() != null
                || req.getMemoryRequest() != null || req.getMemoryLimit() != null) {
            esContainer.put("resources", resourcesOf(req));
        }
        if (Boolean.TRUE.equals(req.getIk())) {
            Object version = spec.get("version");
            String v = version == null ? DEFAULT_ES_VERSION : String.valueOf(version);
            // 从存量 CR 选择版本，按本次镜像来源准备对应版本的 IK 安装容器。
            ensureIk((Map<String, Object>) podSpec, esContainer, v,
                    Images.resolve(ES_IMAGE_PREFIX + v, req));
        }
    }

    /** Kibana 是可选附属：ES 全绿但 Kibana 起不来时，实例状态要降级而不是报「运行中」。 */
    @Override
    public String accessoryProblem(KubernetesClient client, String namespace, String name) {
        try {
            return kibanaProblem(client.genericKubernetesResources(KIBANA)
                    .inNamespace(namespace).withName(name).get());
        } catch (RuntimeException e) {
            return null;   // 读不到就当没有 Kibana，不影响主实例判定
        }
    }

    /** 纯函数：从 Kibana CR 的 status 里读出问题（null = 没问题 / 没部署）。 */
    static String kibanaProblem(GenericKubernetesResource kibana) {
        if (kibana == null) {
            return null;
        }
        Object status = kibana.getAdditionalProperties().get("status");
        if (!(status instanceof Map<?, ?> st) || st.get("health") == null) {
            return "Kibana 尚未就绪";
        }
        if ("green".equals(st.get("health"))) {
            return null;
        }
        // 同一 Kibana 可能报告多个失败条件，按原始顺序取首条非空消息。
        List<?> conditions = st.get("conditions") instanceof List<?> list ? list : List.of();
        for (Object c : conditions) {
            if (!(c instanceof Map<?, ?> cm) || !"False".equals(cm.get("status"))) {
                continue;
            }
            Object msg = cm.get("message");
            if (msg != null && !String.valueOf(msg).isBlank()) {
                return "Kibana 异常：" + msg;
            }
        }
        return "Kibana 健康状况 " + st.get("health");
    }

    /**
     * ECK 报 {@code health=red} 时补上**归因**：red 只说明「有主分片没分配」，是哪几个、为什么，
     * 只有 ES 自己知道（{@code _cat/shards}）。
     *
     * <p>不补的话用户看到的是一句「Operator 报告健康状况为 red」—— 那天真集群上的实例一直降级，
     * 原因其实是三个 Kibana 系统索引的副本全没了，业务索引一个都没坏，而这句话一个字都没提。
     * 这类实例往往业务完全可用，消息必须让人能判断「要不要管」。
     *
     * <p>先看 CR 上的 health 再决定要不要打网络：green/yellow 不进这里，绝大多数刷新零开销。
     */
    @Override
    public String dataProblem(KubernetesClient client, String namespace, String name,
                              GenericKubernetesResource live) {
        Object status = live.getAdditionalProperties().get("status");
        if (!(status instanceof Map<?, ?> st) || !"red".equals(st.get("health"))) {
            return null;
        }
        String detail;
        try {
            detail = ElasticsearchRest.redSummary(client, namespace, name, live);
        } catch (RuntimeException e) {
            // ES 连不上/超时：仍然是 red，只是说不出细节 —— 别把整条状态判成「读失败」
            log.warn("Elasticsearch 分片明细读取失败", FailureDiagnostics.diagnostic(e));
            return "Operator 报告健康状况为 red，暂时无法读取分片明细" + shardFailureHint(e);
        }
        return detail == null ? "Operator 报告健康状况为 red"
                : "Operator 报告健康状况为 red：" + detail;
    }

    /** 区分集群拒绝和 ES 拒绝，只展示受控的状态信息，避免回传凭据路径及响应体。 */
    private static String shardFailureHint(RuntimeException failure) {
        if (failure instanceof KubernetesClientException rejection) {
            return "，" + KubernetesRejection.from(rejection).message();
        }
        if (failure instanceof CloudPlatformException business && business.getMsg() != null
                && business.getMsg().matches("Elasticsearch 拒绝了请求（HTTP [1-5][0-9]{2}）")) {
            return "，" + business.getMsg();
        }
        return "";
    }

    /**
     * 生成查询实例状态使用的资源选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String statusSelector(String name, String kind) {
        return "elasticsearch.k8s.elastic.co/cluster-name=" + name;
    }

    /** 业务指标：exporter 边车在 9114；selector 只选 ES Pod（Kibana 的 label 不同）。 */
    @Override
    public MetricsSpec metricsSpec(String name, String kind, String instanceId) {
        return new MetricsSpec(EXPORTER_PORT, "/metrics", "http", statusSelector(name, kind));
    }

    /** 计算实例期望的 Pod 数量。 */
    @Override
    public Integer desiredPods(GenericKubernetesResource live, String kind) {
        Object nodeSets = specOf(live).get("nodeSets");
        if (!(nodeSets instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        int sum = 0;
        for (Object ns : list) {
            if (ns instanceof Map<?, ?> m && m.get("count") instanceof Number n) {
                sum += n.intValue();
            }
        }
        return sum > 0 ? sum : null;
    }

    /**
     * 生成识别实例持久卷声明的选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String pvcSelector(String name, String instanceId) {
        return "elasticsearch.k8s.elastic.co/cluster-name=" + name;
    }

    // ==================== 内部 ====================

    private static Map<String, Object> resourcesOf(MiddlewareCreateRequestDTO req) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
        resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
        return resources;
    }

    private static Map<String, Object> resourcesOf(MiddlewareScaleRequestDTO req) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
        resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
        return resources;
    }

    private GenericKubernetesResource resource(MiddlewareCreateRequestDTO req, String apiVersion, String kind,
                                               Map<String, Object> spec) {
        return resource(req.getName(), req.getNamespace(), req.getInstanceId(), apiVersion, kind, spec);
    }

    /** 资源体（创建与编辑补建共用）：名字/命名空间 + 平台受管标签。 */
    private static GenericKubernetesResource resource(String name, String namespace, String instanceId,
                                                     String apiVersion, String kind,
                                                     Map<String, Object> spec) {
        GenericKubernetesResource res = new GenericKubernetesResource();
        res.setApiVersion(apiVersion);
        res.setKind(kind);
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        meta.setLabels(Map.of(
                "platform.coding/managed-by", "middleware",
                "platform.coding/middleware-instance", instanceId == null ? "-" : instanceId));
        res.setMetadata(meta);
        res.setAdditionalProperty("spec", spec);
        return res;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> specOf(GenericKubernetesResource res) {
        Object spec = res.getAdditionalProperties().get("spec");
        return spec instanceof Map ? (Map<String, Object>) spec : new LinkedHashMap<>();
    }

    private static Map<String, Object> nonNullMap(String k1, String v1, String k2, String v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (v1 != null && !v1.isBlank()) {
            m.put(k1, v1);
        }
        if (v2 != null && !v2.isBlank()) {
            m.put(k2, v2);
        }
        return m;
    }
}

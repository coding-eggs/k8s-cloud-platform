package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PipelineDTO;
import com.coding.common.models.k8s.dto.PipelineDTO.BuildRef;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.mapper.system.PlatformPipelineMapper;
import com.coding.data.mapper.system.PlatformPipelineMapper.Activity;
import com.coding.data.mapper.system.PlatformPipelineMapper.LatestBuild;
import com.coding.data.models.system.PlatformPipeline;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.common.security.AuthContext;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 流水线**定义**（表 {@code platform_pipeline}）。**画布 JSON 是唯一真相源**（spec §3.2）——
 * 集群里不留 {@code Pipeline} 对象，每次运行即时渲染并内联进 {@code PipelineRun}。
 *
 * <h2>⚠️ 本类不做渲染</h2>
 * 「画布 → PipelineSpec/YAML」与节点元数据都在 **k8s-server**（spec §7 的改定块）：
 * platform-api 明确不依赖 k8s-core/fabric8（见 {@code platform-api/pom.xml}）。
 * 所以：
 * <ul>
 *   <li>{@link #nodeTypes()} 与 {@link #preview(String)} 是**透传**；</li>
 *   <li>{@link #create}/{@link #update} 里的**画布校验就是调一次 render** ——
 *       「保存时就拒掉带环的画布」不需要在这里重写一遍环检测。</li>
 * </ul>
 *
 * <h2>归属与边界</h2>
 * 流水线是**命名空间级**资源（跟 Deployment/Service 一样），租户边界走既有的分配表
 * （{@code platform_tenant_namespace}），与 spec §5.2 一致。**平台管理员（无租户帽）不过滤** ——
 * 与 {@code PersistentVolumeService} 同一条判断。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineService {

    /** DNS_LABEL 的子集 —— 名字会进 PipelineRun 名（K8s 对象名），必须合法。 */
    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");

    private final PlatformPipelineMapper mapper;
    private final NamespaceAccessGuard access;
    private final K8sPipelineClient k8s;
    private final AuthContext auth;
    /** 预览/保存校验要拿连接的 endpoint（**不解密**，见 previewConnections） */
    private final CredentialService credentials;
    private final PipelineCapabilityService capability;
    /** 租户级列表：按分配表的「集群 + 命名空间」对收窄（本表没有 tenant_id） */
    private final PlatformTenantNamespaceMapper allocations;
    /** 列表要带集群名（集群数量很小，一次查全表） */
    private final ClusterService clusters;

    /**
     * 这个集群**能不能跑 CI**，外加**构建缓存**的状态（spec §9）。
     *
     * <p>前端拿它做**页面级门控** —— 不可用时在页面顶部给一句原因、把「运行」按下去，
     * 而不是让用户点了才收一个 500。所以它是「能不能用 + 为什么不能」，不是一个布尔。
     *
     * <p>⚠️ <b>两半的归属规则不一样</b>：「能不能跑 CI」回答的是集群能力（装了没有），
     * 不含任何资源数据，所以**有意不校验命名空间归属** —— 加上校验反而会把门控弄坏
     * （那要求调用方手里已经有一个能用的命名空间上下文）。而**缓存那一半是命名空间级的资源状态**，
     * 所以它只在给了 namespace 时才回，边界由 k8s-server 的分配表校验兜住
     * （{@code assertNamespacedAccess}）；问不了就不回那一段（前端显示「—」），绝不影响门控。
     */
    public PipelineCapabilityService.Capability capability(String clusterId, String tenantId, String namespace) {
        return capability.available(clusterId, tenantId, namespace);
    }

    /**
     * 清掉这个命名空间的**构建缓存**（删那块长期卷，下次运行自动重建一块空的）。
     *
     * <p>⚠️ 它删的是卷而不是里面的文件 —— 见 k8s-server 侧 {@code clearCache} 的取舍。
     * 权限沿用 {@code tenant:pipeline:manage}：能改流水线的人才该能清缓存。
     */
    public void clearCache(String clusterId, String tenantId, String namespace) {
        access.assertAccessible(clusterId, namespace);
        k8s.clearCache(clusterId, tenantId, namespace);
    }

    /**
     * 核对流水线名称约束。
     *
     * @param name 目标名称
     */
    public void validateName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "流水线名只能是小写字母/数字/连字符，且以字母或数字开头结尾：" + name);
        }
    }

    /** 内置节点元数据。**透传 k8s-server** —— 真相源是那边的 {@code PipelineNodeRegistry}。 */
    public JsonNode nodeTypes() {
        return k8s.nodeTypes();
    }

    /**
     * 画布 → YAML。**透传 k8s-server**；它同时是画布校验的入口。
     *
     * <p>⚠️ 要把连接一起交上去：带镜像节点的画布**离开连接就渲染不出来**（目标镜像地址 =
     * 连接 endpoint + 仓库路径 + tag）。交的是 endpoint-only 的 ref，不含凭据内容。
     */
    public String preview(String canvasJson) {
        // 先核验画布引用的连接并只提取端点，使执行面能在不接收凭据内容的情况下预览清单。
        return k8s.render(canvasJson, previewConnections(canvasJson));
    }

    /**
     * 流水线列表。三种口径：
     * <ol>
     *   <li>给了 clusterId + namespace → 命名空间级（原行为，编辑器/运行页仍可能这么调）；</li>
     *   <li>没给位置、有租户 → **租户级**：按分配表里该租户的全部「集群 + 命名空间」对查，
     *       列表页跨集群展示用；只按 ns 名查会跨集群串数据，所以按对查；</li>
     *   <li>没给位置、没有租户（平台侧未戴帽）→ 全量。</li>
     * </ol>
     */
    public List<PipelineDTO> list(PipelineDTO query) {
        String clusterId = query.getClusterId();
        String namespace = query.getNamespace();
        String tenantId = auth.effectiveTenantId(query.getTenantId());

        boolean namespaced = !isBlank(clusterId) && !isBlank(namespace);
        List<PlatformTenantNamespace> pairs = null; // 仅平台全量使用 null
        if (namespaced) {
            access.assertAccessible(clusterId, namespace);
            PlatformTenantNamespace location = new PlatformTenantNamespace();
            location.setClusterId(clusterId);
            location.setNamespace(namespace);
            pairs = List.of(location);
        } else if (!isBlank(tenantId)) {
            pairs = allocations.listActiveByTenant(tenantId).stream()
                    .filter(a -> a.getClusterId() != null && a.getNamespace() != null)
                    .filter(a -> isBlank(clusterId) || clusterId.equals(a.getClusterId()))
                    .toList();
            if (pairs.isEmpty()) {
                return List.of();
            }
        }

        List<Activity> active = mapper.listActivity(pairs);
        if (Boolean.TRUE.equals(query.getActivityOnly())) {
            return withLastBuildRefs(active.stream().map(a -> {
                PipelineDTO d = new ActivityRow();
                d.setId(a.id());
                setActivity(d, a);
                return d;
            }).toList());
        }

        List<PlatformPipeline> rows = namespaced ? mapper.listByNamespace(clusterId, namespace)
                : pairs == null ? mapper.listAll() : mapper.listByPairs(pairs);
        Map<String, Activity> byId = new HashMap<>();
        active.forEach(a -> byId.put(a.id(), a));
        Map<String, String> names = clusterNames();
        return withLastBuildRefs(rows.stream().map(p -> {
            PipelineDTO d = toDto(p);
            setActivity(d, byId.get(p.getId()));
            // 集群已删除 → null，前端退回 clusterId，不伪造
            d.setClusterName(names.get(p.getClusterId()));
            return d;
        }).toList());
    }

    /** 只查询本次可见的流水线。轮询时范围已缩小到有活动的行。 */
    private List<PipelineDTO> withLastBuildRefs(List<PipelineDTO> rows) {
        if (rows.isEmpty()) {
            return rows;
        }
        Map<String, PipelineDTO> byId = new HashMap<>();
        rows.forEach(row -> byId.put(row.getId(), row));
        for (LatestBuild build : mapper.listLatestBuilds(List.copyOf(byId.keySet()))) {
            PipelineDTO row = byId.get(build.id());
            if (row != null) {
                row.setLastBuildRefs(lastBuildRefs(build));
            }
        }
        return rows;
    }

    /** 旧运行可能没有源码快照，回退到当次运行画布，避免把后来编辑的默认分支当成构建分支。 */
    private static List<BuildRef> lastBuildRefs(LatestBuild build) {
        Set<String> masked = PipelineRunService.parseIds(build.maskedNodesJson());
        Map<String, BuildRef> refs = new LinkedHashMap<>();
        for (JsonNode source : snapshotArray(build.sourceJson(), false)) {
            String id = source.path("nodeId").asString("");
            if (id.isBlank() || masked.contains(id) || !source.path("revision").isString()) {
                continue;
            }
            String revision = source.path("revision").asString("").trim();
            String kind = revision.isEmpty() ? "default" : source.path("kind").asString("");
            refs.put(id, new BuildRef(id, revision, kind));
        }
        // 优先使用构建时记录的源码版本，仅从画布补齐未记录的 Git 节点。两处都跳过被屏蔽的节点。
        for (JsonNode node : snapshotArray(build.canvasJson(), true)) {
            String id = node.path("id").asString("");
            if (!"git".equals(node.path("type").asString("")) || id.isBlank() || masked.contains(id)) {
                continue;
            }
            String revision = node.path("config").path("revision").asString("").trim();
            refs.putIfAbsent(id, new BuildRef(id, revision, revision.isEmpty() ? "default" : ""));
        }
        return List.copyOf(refs.values());
    }

    private static Iterable<JsonNode> snapshotArray(String json, boolean canvas) {
        if (isBlank(json)) {
            return List.of();
        }
        try {
            JsonNode root = PipelineCanvasMask.root(json);
            JsonNode nodes = canvas ? root.path("nodes") : root;
            if (nodes.isArray()) {
                return nodes;
            }
        } catch (CloudPlatformException ignored) {
            // 损坏的历史快照不应阻塞其他流水线展示。
        }
        return List.of();
    }

    /** 轮询响应省略继承的资源空字段，普通列表和详情继续沿用原序列化约定。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private static final class ActivityRow extends PipelineDTO {}

    private static void setActivity(PipelineDTO row, Activity activity) {
        row.setRunningCount(activity == null ? 0L : activity.runningCount());
        row.setWaitingDeployCount(activity == null ? 0L : activity.waitingDeployCount());
        row.setDeployingCount(activity == null ? 0L : activity.deployingCount());
        row.setActiveRunName(activity == null ? null : activity.activeRunName());
    }

    /** clusterId → 集群名（一次查全表；集群数量很小） */
    private Map<String, String> clusterNames() {
        Map<String, String> out = new HashMap<>();
        for (ClusterService.ClusterOption c : clusters.options()) {
            out.put(c.clusterId(), c.clusterName());
        }
        return out;
    }

    /** 流水线详情（含画布 JSON）。 */
    public PipelineDTO get(String id) {
        // 按 ID 取得已保存的流水线，权限判断使用记录中的实际归属。
        PlatformPipeline p = require(id);
        // 在返回画布前核对原集群和命名空间的访问权。
        access.assertAccessible(p.getClusterId(), p.getNamespace());
        return toDto(p);
    }

    /** 新建流水线。 */
    public PipelineDTO create(PipelineDTO req) {
        // 新建时以请求指定的集群和命名空间为归属，写入前先校验访问权。
        access.assertAccessible(req.getClusterId(), req.getNamespace());
        // 先校验流水线名称，后续在同一命名空间内检查重名。
        validateName(req.getName());
        // 使用执行面的渲染结果校验画布，连接或节点不可用时不落库。
        assertCanvasUsable(req.getCanvasJson());
        if (mapper.selectByKey(req.getClusterId(), req.getNamespace(), req.getName()) != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST,
                    "该命名空间下已存在同名流水线：" + req.getName());
        }

        PlatformPipeline p = new PlatformPipeline();
        p.setId(ULIDGenerator.generateULID());
        p.setClusterId(req.getClusterId());
        p.setNamespace(req.getNamespace());
        p.setName(req.getName());
        p.setDescription(req.getDescription());
        p.setCanvasJson(req.getCanvasJson());
        // 从当前登录身份取得创建人，不接受表单指定的账号。
        p.setCreatedBy(currentUsername());
        // 名称、画布和归属检查通过后保存流水线定义，此处不创建运行。
        mapper.insert(p);
        return toDto(p);
    }

    /**
     * 改名 / 改描述 / 改画布。
     *
     * <p>⚠️ **归属不可改**：clusterId 与 namespace 取**库里存的那一份**，不取请求里的 ——
     * 流水线的归属跟着它一生的所有运行，允许"搬走"等于允许把历史运行挂到别人的命名空间下。
     */
    public PipelineDTO update(PipelineDTO req) {
        // 先读取原记录，更新只替换名称、描述和画布。
        PlatformPipeline p = require(req.getId());
        // 按原集群和命名空间校验访问权，避免通过更新请求改变历史运行的归属。
        access.assertAccessible(p.getClusterId(), p.getNamespace());
        // 新名称与创建时使用相同的格式限制，改名时再核对是否重名。
        validateName(req.getName());
        // 保存前重新渲染本次画布，修改描述时也需通过连接和节点校验。
        assertCanvasUsable(req.getCanvasJson());
        if (!p.getName().equals(req.getName())
                && mapper.selectByKey(p.getClusterId(), p.getNamespace(), req.getName()) != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST,
                    "该命名空间下已存在同名流水线：" + req.getName());
        }

        p.setName(req.getName());
        p.setDescription(req.getDescription());
        p.setCanvasJson(req.getCanvasJson());
        mapper.update(p);
        return toDto(p);
    }

    /** 删除流水线。 */
    public void delete(String id) {
        // 按 ID 找回流水线所属的实际集群和命名空间。
        PlatformPipeline p = require(id);
        // 使用库中记录的范围核验删除权限，不能只凭流水线 ID 删除。
        access.assertAccessible(p.getClusterId(), p.getNamespace());
        mapper.deleteById(id);
    }

    // ---- 内部 ----

    /**
     * 画布能不能用 —— **由 k8s-server 的渲染说了算**（带环 / 未知节点类型都在那里抛）。
     *
     * <p>保存这一步就拦下来，用户不必等到点了运行才发现画布连不起来。
     */
    private void assertCanvasUsable(String canvasJson) {
        // 与预览同一条路径：**带上 endpoint-only 的连接**，否则带镜像节点的画布根本存不下来
        k8s.render(canvasJson, previewConnections(canvasJson));
    }

    /**
     * 画布引用的连接，**只校授权 + 取 endpoint，不解密** —— 预览与保存校验用。
     *
     * <p>两个副作用都是想要的：①镜像节点渲染得出来；②**未授权的连接在保存时就被拒**，
     * 不用等用户点了运行才发现（运行那条路仍然会自己再校一次，那是另一道闸门）。
     */
    private List<PipelineConnectionRef> previewConnections(
            String canvasJson) {
        List<PipelineConnectionRef> out = new ArrayList<>();
        for (PipelineCanvasRefs.Ref ref : PipelineCanvasRefs.scan(canvasJson)) {
            // 按节点期望的连接类型和当前租户逐项核验，只提取渲染所需的端点信息。
            out.add(credentials.endpointOnlyRef(ref.id(), ref.expectedType(), auth.hatTenantId()));
        }
        return out;
    }

    private PlatformPipeline require(String id) {
        PlatformPipeline p = id == null ? null : mapper.selectById(id);
        if (p == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "流水线不存在：" + id);
        }
        return p;
    }

    private String currentUsername() {
        TokenUserInfo u = auth.current();
        return u == null ? null : u.getUsername();
    }

    private PipelineDTO toDto(PlatformPipeline p) {
        PipelineDTO d = new PipelineDTO();
        d.setId(p.getId());
        d.setClusterId(p.getClusterId());
        d.setNamespace(p.getNamespace());
        d.setName(p.getName());
        d.setDescription(p.getDescription());
        d.setCanvasJson(p.getCanvasJson());
        d.setCreatedBy(p.getCreatedBy());
        d.setCreatedAt(p.getCreatedAt());
        d.setUpdatedAt(p.getUpdatedAt());
        return d;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

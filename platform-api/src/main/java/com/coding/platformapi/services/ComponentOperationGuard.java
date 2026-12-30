package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.models.ComponentStatusDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 配方依赖两端共用的登记检查。行锁仅保护操作表比较和插入，探测与异步下发均在事务外。 */
@Service
@RequiredArgsConstructor
public class ComponentOperationGuard {
    private final PlatformComponentOperationMapper mapper;
    private final K8sClusterMapper clusters;
    private final ComponentRecipeCatalog recipes;
    private final ClusterService clusterService;
    private final ClusterComponentService components;

    /**
     * 只跟踪本组件和相关依赖，不因集群里其他组件的操作而中止任务。
     *
     * @param clusterId 目标集群
     * @param profile 选择配方时的集群画像
     * @param code 本次操作的组件
     * @param uninstall 卸载检查使用者，安装检查前置组件
     * @param related 需要同时核对的依赖端编码
     * @param versions 预检时各组件的最新操作 ID，尚无操作的不在映射中
     */
    record Watch(String clusterId, String profile, String code, boolean uninstall, List<String> related,
                 Map<String, Long> versions) {}

    /** 先记录操作版本再访问集群，后续短事务可识别探测期间已结束的变更。 */
    Watch observe(String clusterId, String code, ComponentRecipe recipe, boolean uninstall) {
        List<String> related = relatedCodes(code, recipe, uninstall);
        if (!uninstall && related.isEmpty() && !recipe.supportedActions().contains(ComponentAction.UNINSTALL)) {
            // 未开放卸载且没有可卸载前置的普通安装沿用单条插入。
            return null;
        }
        Map<String, Long> versions = new TreeMap<>();
        for (PlatformComponentOperation op : mapper.selectLatestPerComponent(clusterId)) {
            String other = op.getComponentCode();
            if (!code.equals(other) && !related.contains(other)) {
                continue;
            }
            // 复用只记账。依赖端结果未知时无法证明没有并发写入。
            requireIdle(op, code, uninstall);
            versions.put(other, op.getId());
        }
        Watch watch = new Watch(clusterId, recipe.profile(), code, uninstall, related,
                Collections.unmodifiableMap(versions));
        // 安装的正向依赖和卸载的反向依赖均以现场状态为准。
        checkLive(watch);
        return watch;
    }

    /** 按当前画像找出使用本组件的配方，或安装时可被并发卸载的前置。 */
    private List<String> relatedCodes(String code, ComponentRecipe recipe, boolean uninstall) {
        if (!uninstall) {
            return removablePrerequisites(recipe);
        }
        List<String> related = new ArrayList<>();
        for (String candidate : recipes.codes()) {
            ComponentRecipe consumer = recipes.recipeOf(candidate, recipe.profile());
            if (consumer != null && consumer.requires() != null && consumer.requires().contains(code)) {
                related.add(candidate);
            }
        }
        return related.stream().sorted().toList();
    }

    /** 只让可卸载的前置组件参与互斥登记，其他配方沿用原安装校验。 */
    private List<String> removablePrerequisites(ComponentRecipe recipe) {
        List<String> related = new ArrayList<>();
        for (String dependency : recipe.requires() == null ? List.<String>of() : recipe.requires()) {
            ComponentRecipe required = recipes.recipeOf(dependency, recipe.profile());
            if (required != null && required.supportedActions().contains(ComponentAction.UNINSTALL)) {
                related.add(dependency);
            }
        }
        return List.copyOf(related);
    }

    /** 在途和复用判断基于原始操作，不能使用排除了 REUSE 的安装快照。 */
    private static void requireIdle(PlatformComponentOperation op, String code, boolean uninstall) {
        String other = op.getComponentCode();
        if ("RUNNING".equals(op.getStatus()) || "PENDING".equals(op.getStatus())
                || !code.equals(other) && "UNKNOWN".equals(op.getStatus())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件 " + other + " 正在变更或结果未知，请先核对状态");
        }
        if (uninstall && code.equals(other) && "REUSE".equals(op.getAction())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "复用的外部组件不能卸载");
        }
    }

    /**
     * 锁定集群行后比较版本并写入 PENDING。事务提交返回后调用方才可投递任务。
     *
     * @param operation 待登记的组件操作
     * @param watch 事务外完成的检查及关联操作版本
     * @return 插入的行数
     * @throws CloudPlatformException 集群、画像或相关操作已变化
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public int insert(PlatformComponentOperation operation, Watch watch) {
        // 使用现有生命周期行锁，不持锁执行集群探测、准备安装参数或向执行面发送请求。
        if (!watch.clusterId().equals(clusters.lockLifecycle(watch.clusterId()))) {
            throw changed();
        }
        // 依赖两端争用同一集群行，后登记者必须看到先登记者的操作 ID。
        checkVersions(watch, null);
        return mapper.insert(operation);
    }

    /** 取到操作执行权后重新检查，避免管理员中止、画像切换或新出现的依赖被忽略。 */
    void recheck(Watch watch, Long id) {
        if (watch == null || !watch.uninstall() && watch.related().isEmpty()) {
            return;
        }
        checkVersions(watch, id);
        if (watch.related().isEmpty()) {
            return;
        }
        // 跨集群服务的探测可能耗时，返回后须确认本次任务仍有效且依赖端没有新操作。
        checkLive(watch);
        checkVersions(watch, id);
    }

    private void checkVersions(Watch watch, Long runningId) {
        if (!watch.profile().equals(clusterService.requireProfile(watch.clusterId()))) {
            throw changed();
        }
        Map<String, Long> actual = new TreeMap<>();
        Map<String, Long> expected = new TreeMap<>(watch.versions());
        if (runningId != null) {
            expected.put(watch.code(), runningId);
        }
        for (PlatformComponentOperation op : mapper.selectLatestPerComponent(watch.clusterId())) {
            String other = op.getComponentCode();
            if (runningId != null && watch.code().equals(other) && !"RUNNING".equals(op.getStatus())) {
                throw changed();
            }
            if (watch.code().equals(other) || watch.related().contains(other)) {
                actual.put(other, op.getId());
            }
        }
        if (!expected.equals(actual)) {
            throw changed();
        }
    }

    /** 仅明确的未安装可放行反向依赖，探测失败、缺项及不健康组件都不能视作不存在。 */
    private void checkLive(Watch watch) {
        if (watch.related().isEmpty()) {
            return;
        }
        Map<String, ComponentStatusDTO> states = components.probeDependencies(watch.clusterId()).stream()
                .collect(Collectors.toMap(ComponentStatusDTO::getCode, row -> row));
        for (String other : watch.related()) {
            ComponentStatusDTO row = states.get(other);
            if (watch.uninstall() && (row == null || !ClusterComponentService.NOT_INSTALLED.equals(row.getState()))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "依赖当前组件的 " + other + " 仍存在或状态未知");
            }
            if (!watch.uninstall() && ClusterComponentService.reasonOf(row, other, other) != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "前置组件 " + other + " 未就绪，请重新探测");
            }
        }
    }

    private static CloudPlatformException changed() {
        return new CloudPlatformException(EnumResponseType.ERROR, "集群或组件操作已变化，请重新预检");
    }
}

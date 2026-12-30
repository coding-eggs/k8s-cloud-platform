package com.coding.platformapi.components;

import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.platformapi.components.recipe.CalicoRecipes;
import com.coding.platformapi.components.recipe.CertManagerRecipes;
import com.coding.platformapi.components.recipe.CsiNfsRecipes;
import com.coding.platformapi.components.recipe.GpuOperatorRecipes;
import com.coding.platformapi.components.recipe.HarborRecipes;
import com.coding.platformapi.components.recipe.IstioRecipes;
import com.coding.platformapi.components.recipe.LonghornRecipes;
import com.coding.platformapi.components.recipe.MetricsServerRecipes;
import com.coding.platformapi.components.recipe.OtelOperatorRecipes;
import com.coding.platformapi.components.recipe.PrometheusRecipes;
import com.coding.platformapi.components.recipe.RecipeDefinition;
import com.coding.platformapi.components.recipe.RecipeDefinition.Field;
import com.coding.platformapi.components.recipe.SeaweedRecipes;
import com.coding.platformapi.components.recipe.TektonRecipes;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 按组件编码和集群画像查询安装配方。探测判据由 {@link ClusterComponentCatalog} 维护。
 *
 * <p>每个组件在 recipe 包中声明发布顺序、允许的操作、依赖和表单。可编辑默认值使用配置路径，
 * 安装时转换为嵌套参数，最后合并平台固定值。占位符由 {@link ValueTemplate} 在安装前解析。
 */
@Component
public class ComponentRecipeCatalog {

    /** 目录只负责按编码注册。某个画像是否可用、能否卸载都以对应组件的声明为准。 */
    private static final Map<String, RecipeDefinition> RECIPES = Map.ofEntries(
            Map.entry("longhorn", LonghornRecipes.definition()),
            Map.entry(MetricsServerPlan.NAME, MetricsServerRecipes.definition()),
            Map.entry("prometheus-operator", PrometheusRecipes.definition()),
            Map.entry("istio", IstioRecipes.definition()),
            Map.entry("tekton", TektonRecipes.definition()),
            Map.entry("calico", CalicoRecipes.definition()),
            Map.entry("cert-manager", CertManagerRecipes.definition()),
            Map.entry("gpu-operator", GpuOperatorRecipes.definition()),
            Map.entry("csi-driver-nfs", CsiNfsRecipes.definition()),
            Map.entry("seaweedfs", SeaweedRecipes.definition()),
            Map.entry("harbor", HarborRecipes.definition()),
            Map.entry("otel-operator", OtelOperatorRecipes.definition()));

    // 表单仍按字段路径查展示信息。重复声明同一路径时直接报错，避免覆盖其他组件的标签或选项。
    private static final Map<String, Field> FIELDS = RECIPES.values().stream()
            .flatMap(definition -> definition.fields().stream())
            .collect(Collectors.toUnmodifiableMap(Field::key, Function.identity()));

    // 安装处理器、健康探测和表单共用的值都取自相应组件的声明。
    static final String TEKTON_OPERATOR_FULLNAME = TektonRecipes.TEKTON_OPERATOR_FULLNAME;
    public static final List<String> TEKTON_PROFILES = TektonRecipes.TEKTON_PROFILES;
    public static final String DEFAULT_TEKTON_PROFILE = TektonRecipes.DEFAULT_TEKTON_PROFILE;
    public static final String CSI_NFS_STORAGE_CLASS = CsiNfsRecipes.CSI_NFS_STORAGE_CLASS;
    public static final String CSI_NFS_SERVER_KEY = CsiNfsRecipes.CSI_NFS_SERVER_KEY;
    public static final String CSI_NFS_SHARE_KEY = CsiNfsRecipes.CSI_NFS_SHARE_KEY;
    public static final String CSI_NFS_RECLAIM_KEY = CsiNfsRecipes.CSI_NFS_RECLAIM_KEY;

    /** 未指定组件、画像或该画像没有配方时返回 null，调用方据此禁用安装入口。 */
    public ComponentRecipe recipeOf(String code, String profile) {
        if (code == null || profile == null) {
            return null;
        }
        RecipeDefinition definition = RECIPES.get(code);
        return definition == null ? null : definition.profiles().get(profile);
    }

    /** 判断目录是否支持指定组件。 */
    public boolean supports(String code) {
        return RECIPES.containsKey(code);
    }

    /** 判断指定集群画像是否有该组件的配方，不回退到其他画像。 */
    public boolean supportsProfile(String code, String profile) {
        return recipeOf(code, profile) != null;
    }

    /** 返回已登记的组件编码，用于核对安装处理器和探测目录。 */
    public Set<String> codes() {
        return RECIPES.keySet();
    }

    /** 监控存储字段按所属卷分组，未登记的普通字段沿用“其他配置”。 */
    public static String groupOf(String key) {
        MonitoringStorage volume = MonitoringStorage.forField(key);
        if (volume != null) {
            return volume.name();
        }
        Field field = FIELDS.get(key);
        return field == null ? "其他配置" : field.group();
    }

    /** 监控卷的标签随卷名生成，未登记的普通字段直接展示配置路径。 */
    public static String labelOf(String key) {
        MonitoringStorage volume = MonitoringStorage.forField(key);
        if (volume != null) {
            return volume.label(key);
        }
        Field field = FIELDS.get(key);
        return field == null ? key : field.label();
    }

    /** 下拉选项按声明顺序返回，空列表表示由调用方根据配置路径和默认值选择控件。 */
    public static List<String> optionsOf(String key) {
        Field field = FIELDS.get(key);
        return field == null ? List.of() : field.options();
    }

    /** 根据 SeaweedFS 主发布推导集群内 S3 地址，供安装表单和未配置外部地址的集群使用。 */
    public static String seaweedS3InClusterEndpoint() {
        return SeaweedRecipes.seaweedS3InClusterEndpoint();
    }
}

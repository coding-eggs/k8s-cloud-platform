package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 一个组件的全部画像配方和表单说明。发布参数和默认值仍由各阶段的 ReleaseSpec 决定。
 *
 * @param profiles 按集群画像查找的配方，缺少某个画像时不在该集群开放
 * @param fields 各配置路径的展示信息，同一发布的多个阶段共用
 */
public record RecipeDefinition(Map<String, ComponentRecipe> profiles, List<Field> fields) {
    static final String BUSINESS = "BUSINESS";
    static final String MANAGEMENT = "MANAGEMENT";

    /** 两种画像配置相同时使用同一份声明，分别生成带有正确画像的配方。 */
    static RecipeDefinition bothProfiles(Function<String, ComponentRecipe> factory, Field... fields) {
        // 每个画像单独构造，调用方不必复用可变的构造器。
        ComponentRecipe business = factory.apply(BUSINESS);
        ComponentRecipe management = factory.apply(MANAGEMENT);
        return of(List.of(business, management), fields);
    }

    /** 按配方自身的画像建索引，拒绝重复画像，不给缺失的画像补默认配方。 */
    static RecipeDefinition of(List<ComponentRecipe> recipes, Field... fields) {
        Map<String, ComponentRecipe> profiles = recipes.stream()
                .collect(Collectors.toUnmodifiableMap(ComponentRecipe::profile, Function.identity()));
        return new RecipeDefinition(profiles, List.of(fields));
    }

    /**
     * 可编辑字段的展示信息，声明一次即可同时确定标签、分组和选项。
     *
     * @param key 发布规格中的配置路径
     * @param label 表单展示名称
     * @param group 表单分组标题
     * @param options 下拉选项，空列表时由调用方结合路径与默认值选择控件
     */
    public record Field(String key, String label, String group, List<String> options) {
    }

    /** 选项的声明顺序即下拉展示顺序。 */
    static Field field(String key, String label, String group, String... options) {
        return new Field(key, label, group, List.of(options));
    }

    /** 多个 Chart 使用相同的 CPU 和内存结构，各组件自行决定这些值是固定参数还是可编辑默认值。 */
    static Map<String, Object> resources(String cpuRequest, String memoryRequest, String cpuLimit, String memoryLimit) {
        return Map.of("requests", Map.of("cpu", cpuRequest, "memory", memoryRequest),
                "limits", Map.of("cpu", cpuLimit, "memory", memoryLimit));
    }
}

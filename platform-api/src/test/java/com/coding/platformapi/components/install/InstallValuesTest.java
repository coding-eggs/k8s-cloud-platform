package com.coding.platformapi.components.install;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.ReleaseSpec;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 以实际配方检查通用合并和模板渲染，防止替换参数时丢失主发布、应用版本或清单执行方式。 */
class InstallValuesTest {

    private final ComponentRecipeCatalog catalog = new ComponentRecipeCatalog();

    /** 仅提供平台负责展开的变量，Tempo 的运行时凭据占位符必须保留到容器启动。 */
    @ParameterizedTest
    @ValueSource(strings = {"MANAGEMENT", "BUSINESS"})
    void mergingAndRenderingOnlyReplaceValues(String profile) {
        Map<String, String> variables = Map.of(
                "cluster.name", "test-cluster",
                "calico.podCidr", "10.244.0.0/16",
                "calico.encapsulation", "VXLAN",
                "tekton.profile", "all",
                "tempo.minio.bucket", "tempo",
                "tempo.minio.endpoint", "storage.example:9000",
                "thanos.receive.url", "https://receive.example");
        InstallValues values = new InstallValues(Map.of(), Map.of());
        for (String code : catalog.codes()) {
            ComponentRecipe recipe = catalog.recipeOf(code, profile);
            if (recipe == null) {
                // 仅校验当前画像支持的配方，例如业务集群没有 Harbor 安装配方。
                continue;
            }
            // 按发布位置逐一比较，不能按发布名分组，否则两遍 Operator 会被合并。
            List<ReleaseSpec> merged = values.merge(recipe.releases());
            assertThat(merged).as("%s 合并", code).zipSatisfy(recipe.releases(), InstallValuesTest::sameRelease);
            // 解析模板时也必须保留每个发布的执行方式和占位符策略。
            List<ReleaseSpec> rendered = InstallValues.resolve(merged, variables);
            assertThat(rendered).as("%s 渲染", code).zipSatisfy(recipe.releases(), InstallValuesTest::sameRelease);
            // 平台变量要在本次解析，引用运行时凭据的占位符仍由 Tempo 自己展开。
            rendered.stream().filter(r -> "tempo".equals(r.chartCode())).forEach(InstallValuesTest::checkTempoS3);
        }
    }

    private static void checkTempoS3(ReleaseSpec release) {
        Map<String, Object> values = release.contractValues();
        assertThat(InstallSupport.readPath(values, "tempo.storage.trace.s3.bucket"))
                .isEqualTo("tempo");
        assertThat(InstallSupport.readPath(values, "tempo.storage.trace.s3.endpoint"))
                .isEqualTo("storage.example:9000");
        assertThat(InstallSupport.readPath(values, "tempo.storage.trace.s3.access_key"))
                .isEqualTo("${MINIO_ACCESS_KEY}");
        assertThat(InstallSupport.readPath(values, "tempo.storage.trace.s3.secret_key"))
                .isEqualTo("${MINIO_SECRET_KEY}");
    }

    private static void sameRelease(ReleaseSpec actual, ReleaseSpec original) {
        assertThat(actual).usingRecursiveComparison().ignoringFields("contractValues").isEqualTo(original);
    }
}

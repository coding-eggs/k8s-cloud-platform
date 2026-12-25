package com.coding.platformapi.components;

import com.coding.common.constants.ProbeCrds;
import com.coding.common.constants.ProbeNamespaces;
import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.platformapi.models.ComponentStatusDTO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * 组件目录的完整性约束。目录是这批的<b>唯一出处</b>，所以它的约束也都在这里钉住：
 * 判据不能缺、功能映射不能缺、<b>候选命名空间必须落在 adapter 的探测清单内</b>。
 */
class ClusterComponentCatalogTest {

    private final ClusterComponentCatalog catalog = new ClusterComponentCatalog();

    @Test
    void theCatalogIsExactlyTheAgreedOnes() {
        // tigera-operator / tekton-operator / istio-ambient 都不单独出现：它们随各自组件的
        // 同一个安装单元部署（operator + CR、istiod + cni + ztunnel）。
        // gateway-api 于 2026-10-19 并入 istio（同一个安装单元，避免漏装）。
        assertThat(catalog.all()).extracting(ComponentDef::code).containsExactly(
                "metrics-server", "prometheus-operator", "istio",
                "tekton", "calico", "cert-manager", "otel-operator", "seaweedfs", "harbor",
                "csi-driver-nfs", "longhorn", "gpu-operator");
    }

    @Test
    void seaweedRequiresTheChartMasterEvenWhenOtherRolesShareItsImage() {
        List<ComponentProbe> probes = catalog.byCode("seaweedfs").probes();
        assertThat(probes).containsExactly(new ComponentProbe("platform-storage", "statefulset", null, "seaweedfs-master"));
        ComponentRecipeCatalog recipes = new ComponentRecipeCatalog();
        for (String profile : List.of("BUSINESS", "MANAGEMENT")) {
            ReleaseSpec release = recipes.recipeOf("seaweedfs", profile).releases().getFirst();
            assertThat(probes.getFirst().namespace()).isEqualTo(release.namespace());
            assertThat(probes.getFirst().name()).isEqualTo(release.contractValues().get("fullnameOverride") + "-master");
        }
    }

    @Test
    void everyComponentHasAtLeastOneJudge() {
        // 两个判据都没有的组件永远答不出"装没装"，是不完整的定义
        for (ComponentDef d : catalog.all()) {
            assertThat(d.apiGroup() != null || !d.probes().isEmpty())
                    .as("组件 %s 没有任何判据", d.code()).isTrue();
        }
    }

    @Test
    void allInstalledComponentsFitOneAdminProbeWithoutExpandingTenantAccess() {
        LinkedHashSet<String> coverage = new LinkedHashSet<String>();
        int count = 0;
        for (ComponentDef def : catalog.all()) {
            ComponentStatusDTO row = new ComponentStatusDTO();
            row.setCode(def.code());
            row.setInstalledChartVersion("1.0");
            row.setThanosInstall(true);
            row.setTempoInstall(true);
            row.setWorkloadKind("deployment");
            row.setNamespace(def.probes().isEmpty() ? "gpu-operator" : def.probes().getFirst().namespace());
            row.setWorkloadName(def.code().equals("prometheus-operator") ? "platform-kps-kube-promethe-operator" : "controller");
            List<ComponentWorkloads.Probe> probes = ComponentWorkloads.forComponent(row);
            assertThat(probes).isNotEmpty();
            count += probes.size();
            for (ComponentWorkloads.Probe part : probes) {
                ComponentHealth.Target t = part.target();
                if ("daemonset".equals(t.kind())) {
                    coverage.add(t.code());
                }
                if ("gpu-operator".equals(t.namespace())) {
                    assertThat(t.code()).isEqualTo("gpu-operator");
                }
                else {
                    assertThat(ProbeNamespaces.DEFAULT).contains(t.namespace());
                }
            }
            if ("prometheus-operator".equals(def.code())) {
                assertThat(probes).filteredOn(ComponentWorkloads.Probe::required).extracting(p -> p.target().name())
                        .contains("platform-thanos-receive", "platform-kps-prometheus-node-exporter");
            }
        }
        assertThat(count).isLessThanOrEqualTo(64);
        assertThat(coverage).containsExactlyInAnyOrder("prometheus-operator", "istio", "calico",
                "csi-driver-nfs", "gpu-operator", "longhorn");
        assertThat(ProbeNamespaces.DEFAULT).doesNotContain("gpu-operator");
    }

    private List<ComponentWorkloads.Probe> tektonProbes(ReleaseSpec release) {
        ComponentProbe primary = catalog.byCode("tekton").probes().getFirst();
        ComponentStatusDTO row = new ComponentStatusDTO();
        row.setCode("tekton");
        row.setInstalledChartVersion(release.chartVersion());
        row.setWorkloadKind(primary.kind());
        row.setNamespace(primary.namespace());
        row.setWorkloadName(primary.name());
        return ComponentWorkloads.forComponent(row);
    }

    @Test
    void managedTektonRequiresBothPipelineAndOperatorDeployments() {
        ReleaseSpec release = new ComponentRecipeCatalog().recipeOf("tekton", "BUSINESS").releases().getFirst();
        List<ComponentWorkloads.Probe> targets = tektonProbes(release);
        assertThat(targets).hasSize(4).allMatch(ComponentWorkloads.Probe::required);
        assertThat(targets).extracting(p -> p.target().namespace(), p -> p.target().kind(), p -> p.target().name())
                .containsExactlyInAnyOrder(
                        tuple("tekton-pipelines", "deployment", "tekton-pipelines-controller"),
                        tuple("tekton-pipelines", "deployment", "tekton-pipelines-webhook"),
                        tuple("tekton-operator", "deployment", "tekton-operator"),
                        tuple("tekton-operator", "deployment", "tekton-operator-webhook"));
    }

    @Test
    void tektonOperatorProbesMatchRenderedChart() throws Exception {
        // 两个 Pipeline Deployment 由 Operator 创建，只有 Operator 的两个 Deployment 来自 Helm。
        ReleaseSpec release = new ComponentRecipeCatalog().recipeOf("tekton", "BUSINESS").releases().getFirst();
        Path chart = Path.of("../k8s-server/src/main/resources/charts/components",
                release.chartCode(), release.chartVersion(), "chart");
        Process helm;
        try {
            helm = new ProcessBuilder("helm", "template", release.releaseName(), chart.toString(),
                    "--namespace", release.namespace(), "--show-only", "templates/deployment.yaml",
                    "--set-string", "fullnameOverride=" + release.contractValues().get("fullnameOverride"))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (IOException missingHelm) {
            Assumptions.abort("未安装 Helm，跳过实际 Chart 渲染");
            return;
        }
        String manifest = new String(helm.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(helm.waitFor()).as("渲染 Tekton Operator Chart").isZero();
        ArrayList<String> names = new ArrayList<String>();
        for (Object doc : new Yaml().loadAll(manifest)) {
            if (doc instanceof Map<?, ?> obj && "Deployment".equals(obj.get("kind"))
                    && obj.get("metadata") instanceof Map<?, ?> meta) {
                names.add((String) meta.get("name"));
            }
        }
        assertThat(tektonProbes(release)).filteredOn(p -> release.namespace().equals(p.target().namespace()))
                .extracting(p -> p.target().name()).containsExactlyInAnyOrderElementsOf(names);
    }

    @Test
    void everyComponentSaysWhichPlatformFeaturesItSupports() {
        for (ComponentDef d : catalog.all()) {
            assertThat(d.features()).as("组件 %s 没说支撑什么功能", d.code()).isNotEmpty();
        }
    }

    @Test
    void everyProbeNamespaceIsAllowedByTheAdapter() {
        // ⭐ 目录与 k8s-server 清单必须一致。不一致的症状是"页面上写着未安装" ——
        //    因为越界的探测被 400 拒了，而上游把被拒渲染成没装。靠这条测试盯住，不靠人记得改两处。
        for (ComponentDef d : catalog.all()) {
            for (ComponentProbe p : d.probes()) {
                if ("crd".equals(p.kind())) {
                    // CRD 是集群级资源：走 CRD 清单，且不该带命名空间
                    assertThat(ProbeCrds.DEFAULT)
                            .as("组件 %s 的 CRD %s 不在 adapter 的探测清单里", d.code(), p.name())
                            .contains(p.name());
                    assertThat(p.namespace()).as("CRD 判据不该带命名空间").isNull();
                } else {
                    assertThat(ProbeNamespaces.DEFAULT)
                            .as("组件 %s 的候选命名空间 %s 不在 adapter 的探测清单里", d.code(), p.namespace())
                            .contains(p.namespace());
                }
            }
        }
    }

    @Test
    void everyProbeHasAnImageRepoOrAName() {
        // 两个都没有的候选会把整个命名空间的全部工作负载都当成"命中"
        for (ComponentDef d : catalog.all()) {
            for (ComponentProbe p : d.probes()) {
                assertThat((p.imageRepo() != null && !p.imageRepo().isBlank())
                        || (p.name() != null && !p.name().isBlank()))
                        .as("组件 %s 的候选既没有 imageRepo 也没有 name", d.code()).isTrue();
            }
        }
    }

    @Test
    void calicoIsRecognisedInBothKubeSystemAndCalicoSystem() {
        // 两种真实布局：官方 operator（DaemonSet 在 calico-system）与老的 calico.yaml /
        // 早期 tigera-operator（DaemonSet 在 kube-system）。只认前者的话，已经装了 Calico 的集群
        // 会显示「未安装」→ 用户点安装 → 撞 CRD/对象的 ownership 冲突（2026-10-22）。
        ComponentDef calico = catalog.all().stream()
                .filter(d -> d.code().equals("calico")).findFirst().orElseThrow();
        assertThat(calico.probes())
                .extracting(ComponentProbe::namespace, ComponentProbe::kind, ComponentProbe::name)
                .contains(tuple("calico-system", "daemonset", "calico-node"),
                        tuple("kube-system", "daemonset", "calico-node"));
    }

    @Test
    void featureToComponentReverseLookupIsDerivedNotHandWritten() {
        // 依赖关系只写一遍（在组件上写"我支撑哪些功能"），反查是算出来的
        assertThat(catalog.componentsOf("ci")).extracting(ComponentDef::code).contains("tekton");
        // Gateway API 已并入 istio：service-mesh / routes / ambient 都由它一个组件回答
        assertThat(catalog.componentsOf("service-mesh")).extracting(ComponentDef::code)
                .containsExactly("istio");
        assertThat(catalog.componentsOf("routes")).extracting(ComponentDef::code)
                .containsExactly("istio");
        assertThat(catalog.componentsOf("hpa-resource-metrics")).extracting(ComponentDef::code)
                .containsExactly("metrics-server");
    }

    @Test
    void anUnknownFeatureCodeHasNoComponents() {
        assertThat(catalog.componentsOf("no-such-feature")).isEmpty();
    }

    @Test
    void extensionGroupsDoNotChangeTheInstalledComponentProbe() {
        ComponentDef tekton = catalog.byCode("tekton");
        assertThat(tekton.extensionGroups())
                .contains("tekton.dev", "operator.tekton.dev", "pipelinesascode.tekton.dev");
        assertThat(tekton.apiGroup()).isEqualTo("tekton.dev");
        assertThat(catalog.byCode("harbor").extensionGroups()).isEmpty();
    }
}

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ClusterRoleDTO;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.models.RbacTemplateVO;
import com.coding.platformapi.models.TemplateCreateRequest;
import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 模板重下发：把 DB 里全部模板逐个推到所有启用集群。
 *
 * <p>为什么需要它：平台只在"保存模板"时 sync。迁移改了模板 rules（本批给租户 SA 补 controllerrevisions 读权限）
 * 不会自动落到各集群已有的 tn-tpl-* ClusterRole 上 —— 没有重下发，租户回滚 StatefulSet/DaemonSet 会 403。
 */
class RbacTemplateServiceSyncAllTest {

    private final PlatformRbacTemplateMapper templateMapper = mock(PlatformRbacTemplateMapper.class);
    private final PlatformTenantNamespaceMapper allocationMapper = mock(PlatformTenantNamespaceMapper.class);
    private final K8sProvisioningService provisioning = mock(K8sProvisioningService.class);
    private final RbacTemplateService svc = new RbacTemplateService(templateMapper, allocationMapper, provisioning,
            JsonMapper.builder().build());

    private PlatformRbacTemplate template(String id, String name) {
        PlatformRbacTemplate t = new PlatformRbacTemplate();
        t.setId(id);
        t.setName(name);
        return t;
    }

    @Test
    void sync_all_pushes_every_template() {
        PlatformRbacTemplate a = template("t-a", "tenant-namespace-admin");
        PlatformRbacTemplate b = template("t-b", "only-read");
        when(templateMapper.listAll()).thenReturn(List.of(a, b));

        svc.syncAll();

        verify(provisioning).syncTemplateToAllEnabledClusters(a);
        verify(provisioning).syncTemplateToAllEnabledClusters(b);
    }

    /** 没有任何模板时不该报错（空库 / 全删场景照样能点这个按钮） */
    @Test
    void sync_all_with_no_templates_is_a_noop() {
        when(templateMapper.listAll()).thenReturn(List.of());

        svc.syncAll();

        verify(provisioning, times(0)).syncTemplateToAllEnabledClusters(ArgumentMatchers.any());
    }

    @Test
    void savedTemplateReportsOnlyClustersThatNeedAnotherSync() {
        TemplateCreateRequest req = new TemplateCreateRequest();
        req.setName("reader");
        PolicyRuleDTO rule = new PolicyRuleDTO();
        rule.setApiGroups(List.of(""));
        rule.setResources(List.of("pods"));
        rule.setVerbs(List.of("get"));
        req.setRules(List.of(rule));
        when(provisioning.syncTemplateToAllEnabledClusters(any())).thenReturn(List.of("offline"));

        RbacTemplateVO result = svc.create(req);
        verify(templateMapper).insert(any());
        assertThat(result.getSyncFailedClusters()).containsExactly("offline");
    }

    @Test
    void failedClusterIsReportedAndDoesNotBlockOtherClustersOrTemplates() {
        K8sCluster offline = cluster("offline", 1);
        K8sCluster healthy = cluster("healthy", 1);
        K8sCluster disabled = cluster("disabled", 0);
        K8sClusterMapper clusters = mock(K8sClusterMapper.class);
        when(clusters.listAll()).thenReturn(List.of(offline, healthy, disabled));
        K8sClient client = mock(K8sClient.class);
        when(client.get(any(ClusterRoleDTO.class))).thenAnswer(call -> {
            ClusterRoleDTO dto = call.getArgument(0, ClusterRoleDTO.class);
            if ("offline".equals(dto.getClusterId())) {
                throw new IllegalStateException("internal error details");
            }
            return null;
        });
        JsonMapper json = JsonMapper.builder().build();
        RbacTemplateService service = new RbacTemplateService(templateMapper, allocationMapper,
                new K8sProvisioningService(client, clusters, json), json);
        PlatformRbacTemplate a = template("t-a", "tenant-namespace-admin");
        PlatformRbacTemplate b = template("t-b", "only-read");
        for (PlatformRbacTemplate t : List.of(a, b)) {
            t.setRules("""
                    {"rules":[{"apiGroups":[""],"resources":["pods"],"verbs":["get"]}]}
                    """);
        }
        when(templateMapper.listAll()).thenReturn(List.of(a, b));

        assertThatThrownBy(service::syncAll).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("offline").hasMessageContaining("tenant-namespace-admin")
                .hasMessageContaining("only-read").hasMessageNotContaining("internal error details");
        verify(client, times(4)).get(any(ClusterRoleDTO.class));
        verify(client, times(2)).create(any(ClusterRoleDTO.class));
    }

    private K8sCluster cluster(String id, int enabled) {
        K8sCluster c = new K8sCluster();
        c.setClusterId(id);
        c.setClusterName(id);
        c.setEnabled(enabled);
        return c;
    }
}

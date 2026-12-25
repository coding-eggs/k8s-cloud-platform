package com.coding.k8sserver.app;

import com.coding.common.models.app.AppEventsRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetListBuilder;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetListBuilder;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证依据当前对象 UID 筛选应用事件。 */
class AppEventsServiceTest {
    @Test void readsCurrentObjectUidsAndFiltersWarningsBeforeApplyingLimit() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        when(factory.getTenantClient("c", "t")).thenReturn(api.client);
        String apps = "/apis/apps/v1/namespaces/ns/";
        String core = "/api/v1/namespaces/ns/";
        api.get(apps+"deployments",new DeploymentListBuilder().build());
        api.get(apps+"statefulsets",new StatefulSetListBuilder().build());
        api.get(core+"pods",new PodListBuilder().build());
        api.get(core+"services",new ServiceListBuilder().build());
        ReplicaSet rs = new ReplicaSetBuilder().withNewMetadata().withUid("current")
                .addToLabels("platform.coding/app-node","service").endMetadata().build();
        api.get(apps+"replicasets",new ReplicaSetListBuilder().withItems(rs).build());
        Event event = new EventBuilder().withType("Warning").withReason("FailedCreate")
                .withNewInvolvedObject().withName("same").withKind("ReplicaSet").withNamespace("ns").withUid("current").endInvolvedObject()
                .withLastTimestamp("2026-11-17T09:00:00Z").build();
        Event old = new EventBuilder(event).editInvolvedObject().withUid("previous").endInvolvedObject()
                .withLastTimestamp("2026-11-17T11:00:00Z").build();
        Event normal = new EventBuilder(event).withType("Normal").withLastTimestamp("2026-11-17T10:00:00Z").build();
        api.get(core+"events",new EventListBuilder().withItems(normal,old,event).build());
        AppEventsRequestDTO req = new AppEventsRequestDTO();
        req.setContext(new AppExecutionContext("a", "t", "c", "ns", "id", "uid"));
        req.setClusterId("c"); req.setNamespace("ns"); req.setAppId("a"); req.setLimit(1); req.setWarningsOnly(true);
        assertThat(new AppEventsService(factory).events(req)).singleElement().satisfies(e -> {
            assertThat(e.getStage()).isEqualTo("CREATE");
            assertThat(e.getObjectUid()).isEqualTo("current");
            assertThat(e.getServiceKey()).isEqualTo("service");
        });
        }
    }

    @Test void stampFallsBackToCreationTimestamp() {
        Event event =
                new EventBuilder().withNewMetadata().withCreationTimestamp("2026-11-17T09:00:00Z").endMetadata().build();
        assertThat(AppEventsService.stampOf(event)).isEqualTo("2026-11-17T09:00:00Z");
    }
}

package com.coding.k8sserver.services;

import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobListBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;

import com.coding.common.models.k8s.dto.ObjectDiagnostics;
import com.coding.common.models.k8s.dto.ObjectDiagnostics.Query;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.*;
import com.coding.k8sserver.KubernetesApiFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/** 验证集群对象诊断信息的读取。 */
class ObjectDiagnosticsServiceTest {
    private KubernetesApiFixture api;
    private final String apps = "/apis/apps/v1/namespaces/ns/";
    private final String core = "/api/v1/namespaces/ns/";
    @BeforeEach void start() throws Exception { api = new KubernetesApiFixture(); }
    @AfterEach void stop() { api.close(); }
    private final ObjectDiagnosticsService service = new ObjectDiagnosticsService();
    private final Query deployment = new Query("tenant","cluster","ns","deployment","train","current");

    @Test void followsControllingUidsAndSeparatesFailedCreateFromSchedulingAndStartup() {
        Deployment root =
                new DeploymentBuilder().withNewMetadata().withName("train").withUid("current").endMetadata().build();
        api.get(apps + "deployments/train",root);
        ReplicaSet rs = new ReplicaSetBuilder().withNewMetadata().withName("rs").withUid("rs")
                .addNewOwnerReference().withUid("current").withController(true).endOwnerReference().endMetadata().build();
        api.get(apps + "replicasets",new ReplicaSetListBuilder().withItems(rs).build());
        Pod pod = new PodBuilder().withNewMetadata().withName("pod").withUid("pod")
                .addNewOwnerReference().withUid("rs").withController(true).endOwnerReference().endMetadata().build();
        api.get(core + "pods",new PodListBuilder().withItems(pod).build());
        EventList events = new EventListBuilder().withItems(
                event("rs","ReplicaSet","FailedCreate","exceeded quota"),event("pod","Pod","FailedScheduling","Insufficient deviceclass.resource.kubernetes.io/rtx-4090-24gb"),
                event("pod","Pod","BackOff","image pull"),event("previous-rs","ReplicaSet","FailedCreate","old generation"),
                event("unrelated","Pod","FailedScheduling","other workload")).build();
        api.get(core + "events",events);
        ObjectDiagnostics result = service.read(api.client,deployment);
        assertThat(result.events()).extracting("stage").containsExactlyInAnyOrder("CREATE","SCHEDULING","RUNTIME");
        assertThat(result.events()).extracting("message").containsExactlyInAnyOrder("exceeded quota","Insufficient deviceclass.resource.kubernetes.io/rtx-4090-24gb","image pull");
        assertThat(result.notices()).isEmpty();
    }

    @Test void cronJobSurfacesFailedCreateFromItsOwnJobEvenWithoutAPod() {
        String batch = "/apis/batch/v1/namespaces/ns/";
        api.get(batch+"cronjobs/nightly", new CronJobBuilder()
                .withNewMetadata().withUid("timer").endMetadata().build());
        Job job = new JobBuilder().withNewMetadata().withUid("job")
                .addNewOwnerReference().withUid("timer").withController(true).endOwnerReference().endMetadata().build();
        api.get(batch+"jobs",new JobListBuilder().withItems(job).build());
        api.get(core+"pods",new PodListBuilder().build());
        api.get(core+"events",new EventListBuilder().withItems(event("job","Job","FailedCreate","GPU quota denied"),
                event("old-job","Job","FailedCreate","expired quota")).build());
        ObjectDiagnostics result =
                service.read(api.client,new Query("tenant","cluster","ns","cronjob","nightly","timer"));
        assertThat(result.events()).singleElement().satisfies(e -> {
            assertThat(e.getStage()).isEqualTo("CREATE");
            assertThat(e.getMessage()).isEqualTo("GPU quota denied");
        });
    }

    @Test void sameNameReplacementNeverUsesNewObjectsEvents() {
        api.get(core + "pods/train",new PodBuilder().withNewMetadata().withUid("new").endMetadata().build());
        ObjectDiagnostics result=service.read(api.client,new Query("tenant","cluster","ns","pod","train","old"));
        assertThat(result.events()).isEmpty();
        assertThat(result.notices()).singleElement().asString().contains("重新加载");
    }

    @Test void forbiddenEventsAreDistinctFromNoEvents() {
        api.get(core + "pods/train",new PodBuilder().withNewMetadata().withUid("pod").endMetadata().build());
        api.forbid(core + "events");
        ObjectDiagnostics result=service.read(api.client,new Query("tenant","cluster","ns","pod","train","pod"));
        assertThat(result.notices()).singleElement().asString().contains("权限");
    }

    private Event event(String uid,String kind,String reason,String message) {
        return new EventBuilder().withType("Warning").withReason(reason).withMessage(message)
                .withLastTimestamp("2026-12-11T01:00:00Z").withNewInvolvedObject()
                .withUid(uid).withKind(kind).withNamespace("ns").withName(uid).endInvolvedObject().build();
    }
}

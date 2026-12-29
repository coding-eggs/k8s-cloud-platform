package com.coding.platformapi.registry;

import com.coding.common.exception.CloudPlatformException;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 验证管理端更新时已有配置的保留。 */
class HarborAdminClientTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final HarborAdminClient client = new HarborAdminClient(builder.build());

    private static final String BASE = "http://harbor.example.com";
    private static final String PROJECT = "t-acme";
    private static final String GC = BASE + "/api/v2.0/system/gc/schedule";
    private static final String PLAN = """
            {"id":4,"schedule":{"type":"Custom","cron":"0 7 4,16 * * *","next_scheduled_time":"ignored"},
             "job_parameters":"{\\"delete_tag\\":false,\\"delete_untagged\\":true,\\"workers\\":0}"}
            """;

    private void readPlan(String response) {
        server.expect(requestTo(GC)).andExpect(method(GET))
                .andRespond(withSuccess(response, APPLICATION_JSON));
    }

    @Test
    void refreshPreservesExistingScheduleAndOmitsDefaultWorkersAndRuntimeParameters() {
        readPlan(PLAN);
        server.expect(requestTo(GC)).andExpect(method(PUT))
                .andExpect(content().json("""
                        {"schedule":{"type":"Custom","cron":"0 7 4,16 * * *"},
                         "parameters":{"delete_tag":false,"delete_untagged":true,"dry_run":false}}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess());
        readPlan(PLAN.replace("\"id\":4", "\"id\":6"));
        assertThat(client.refreshGcSchedule(BASE, "admin", "pw")).isTrue();
        server.verify();
    }

    @Test
    void refreshPreservesExplicitOptionsWithoutReplayingRedisCredentials() {
        String plan = """
                {"schedule":{"type":"Weekly","cron":"0 0 1 * * 0"},
                 "job_parameters":{"workers":3,"delete_tag":true,"delete_untagged":false,
                                   "dry_run":true,"redis_url_reg":"stale","time_window":12}}
                """;
        readPlan(plan);
        server.expect(requestTo(GC)).andExpect(method(PUT))
                .andExpect(content().json("""
                        {"schedule":{"type":"Weekly","cron":"0 0 1 * * 0"},
                         "parameters":{"workers":3,"delete_tag":true,"delete_untagged":false,"dry_run":true}}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess());
        readPlan(plan);
        assertThat(client.refreshGcSchedule(BASE, "admin", "pw")).isTrue();
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"schedule\":{\"type\":\"None\"}}",
            "{\"schedule\":{\"type\":\"Manual\"}}"})
    void noScheduleNeverCreatesDeletesOrStartsGc(String response) {
        readPlan(response);
        assertThat(client.refreshGcSchedule(BASE, "admin", "pw")).isFalse();
        server.verify();
    }

    @Test
    void incompletePolicyMustNotBeReplacedWithDefaults() {
        readPlan(PLAN.replace("delete_untagged", "unknown"));
        assertThatThrownBy(() -> client.refreshGcSchedule(BASE, "admin", "pw"))
                .isInstanceOf(IllegalArgumentException.class);
        server.verify();
    }

    @Test
    void onlyRecoverFailedPutIfTheOldScheduleHasDisappeared() {
        readPlan(PLAN);
        server.expect(requestTo(GC)).andExpect(method(PUT))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        readPlan("");
        server.expect(requestTo(GC)).andExpect(method(PUT)).andRespond(withSuccess());
        readPlan(PLAN);
        assertThat(client.refreshGcSchedule(BASE, "admin", "pw")).isTrue();
        server.verify();
    }

    @Test
    void changedPolicyOnReadBackIsReportedWithoutOverwritingIt() {
        readPlan(PLAN);
        server.expect(requestTo(GC)).andExpect(method(PUT)).andRespond(withSuccess());
        readPlan(PLAN.replace("4,16", "5,17"));
        assertThatThrownBy(() -> client.refreshGcSchedule(BASE, "admin", "pw"))
                .hasMessageContaining("回读");
        server.verify();
    }

    @Test
    void existingProjectIsReused() {
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"project_id\":7,\"name\":\"t-acme\"}", APPLICATION_JSON));

        assertThat(client.ensureProject(BASE, "admin", "pw", PROJECT)).isEqualTo(7L);
    }

    @Test
    void missingProjectIsCreatedThenReadBackForItsId() {
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withStatus(NOT_FOUND));
        server.expect(requestTo(BASE + "/api/v2.0/projects"))
                .andExpect(method(POST))
                .andExpect(content().json("{\"project_name\":\"t-acme\",\"public\":false}"))
                .andRespond(withStatus(HttpStatus.CREATED));
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"project_id\":9,\"name\":\"t-acme\"}", APPLICATION_JSON));

        assertThat(client.ensureProject(BASE, "admin", "pw", PROJECT)).isEqualTo(9L);
    }

    @Test
    void createRobotReturnsTheOneTimeSecret() {
        server.expect(requestTo(BASE + "/api/v2.0/robots"))
                .andExpect(method(POST))
                .andExpect(content().json("""
                        {"name":"ci","level":"project","duration":-1,
                         "permissions":[{"kind":"project","namespace":"t-acme",
                           "access":[{"resource":"repository","action":"push"},
                                     {"resource":"repository","action":"pull"},
                                     {"resource":"repository","action":"list"},
                                     {"resource":"artifact","action":"list"}]}]}"""))
                .andRespond(withSuccess("{\"id\":42,\"name\":\"robot$t-acme+ci\",\"secret\":\"s3cr3t\"}",
                        APPLICATION_JSON));

        HarborAdminClient.HarborRobot robot = client.createRobot(BASE, "admin", "pw", PROJECT);
        assertThat(robot.id()).isEqualTo(42L);
        assertThat(robot.name()).isEqualTo("robot$t-acme+ci");
        assertThat(robot.secret()).isEqualTo("s3cr3t");
    }

    @Test
    void projectConflictOnCreateIsResolvedByReadingItBack() {
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withStatus(NOT_FOUND));
        server.expect(requestTo(BASE + "/api/v2.0/projects"))
                .andExpect(method(POST))
                .andRespond(withStatus(HttpStatus.CONFLICT));
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"project_id\":11,\"name\":\"t-acme\"}", APPLICATION_JSON));

        assertThat(client.ensureProject(BASE, "admin", "pw", PROJECT)).isEqualTo(11L);
    }

    @Test
    void findProjectIdReturnsNullInsteadOfCreating() {
        server.expect(requestTo(BASE + "/api/v2.0/projects/" + PROJECT))
                .andExpect(method(GET))
                .andRespond(withStatus(NOT_FOUND));

        assertThat(client.findProjectId(BASE, "admin", "pw", PROJECT)).isNull();
        server.verify();   // 没有 POST：删租户回收账号时不应顺手建项目
    }

    @Test
    void robotResponseWithoutSecretIsRejected() {
        server.expect(requestTo(BASE + "/api/v2.0/robots"))
                .andExpect(method(POST))
                .andRespond(withSuccess("{\"id\":42,\"name\":\"robot$t-acme+ci\"}",
                        APPLICATION_JSON));

        assertThatThrownBy(() -> client.createRobot(BASE, "admin", "pw", PROJECT))
                .hasMessageContaining("secret");
    }

    @Test
    void non2xxCarriesTheStatusButNotTheBody() {
        server.expect(requestTo(BASE + "/api/v2.0/robots"))
                .andExpect(method(POST))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body("{\"secret\":\"leaked\"}"));

        assertThatThrownBy(() -> client.createRobot(BASE, "admin", "pw", PROJECT))
                .hasMessageContaining("HTTP 500")
                .hasMessageNotContaining("leaked");
    }

    @Test
    void robotConflictMeansWeDeleteByNameThenCreate() {
        // 已存在的同名 robot（上一次同步留下的）：列表里能看到，删掉之后才能建
        server.expect(requestTo(BASE + "/api/v2.0/robots?page_size=100&q=Level%3Dproject,ProjectID%3D7"))
                .andExpect(method(GET))
                .andRespond(withSuccess("""
                        [{"id":41,"name":"robot$t-acme+ci"},{"id":43,"name":"robot$t-acme+other"}]
                        """, APPLICATION_JSON));
        server.expect(requestTo(BASE + "/api/v2.0/robots/41"))
                .andExpect(method(DELETE))
                .andRespond(withSuccess());

        client.deleteRobotByName(BASE, "admin", "pw", 7L, "robot$t-acme+ci");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void transportErrorsOmitHarborResponseAndAddress(boolean robotList, CapturedOutput output) {
        server.expect(request -> { }).andRespond(withException(new IOException("private-harbor")));
        assertThatThrownBy(() -> {
            if (robotList) {
                client.deleteRobotByName(BASE, "admin", "fixture", 7L, "robot");
            } else {
                client.findProjectId(BASE, "admin", "fixture", PROJECT);
            }
        }).isInstanceOf(CloudPlatformException.class).hasMessageContaining("Harbor")
                .hasMessageContaining("查询").hasMessageNotContaining("解析")
                .hasMessageNotContaining("private-harbor").hasMessageNotContaining(BASE);
        server.verify();
        assertThat(output.getAll()).doesNotContain("private-harbor");
    }

    @Test
    void robotProbeNeverStoresNetworkExceptionInSyncResult() {
        server.expect(request -> { }).andRespond(withException(new IOException("private-harbor")));
        assertThat(client.probeRobot(BASE, PROJECT, "fixture", "fixture"))
                .isNotBlank().doesNotContain("private-harbor", BASE);
        server.verify();
    }

    /** 有明确 JSON 解码异常时提示响应格式问题，连接失败单独报告查询阶段。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void malformedHarborPayloadIdentifiesParsingWithoutContent(boolean robots, CapturedOutput output) {
        server.expect(request -> { }).andRespond(withSuccess("private-harbor-json", APPLICATION_JSON));
        assertThatThrownBy(() -> {
            if (robots) {
                client.deleteRobotByName(BASE, "admin", "fixture", 7L, "robot");
            } else {
                client.findProjectId(BASE, "admin", "fixture", PROJECT);
            }
        }).isInstanceOf(CloudPlatformException.class).hasMessageContaining("解析 Harbor")
                .hasMessageNotContaining("private-harbor-json");
        server.verify();
        assertThat(output.getAll()).doesNotContain("private-harbor-json");
    }
}

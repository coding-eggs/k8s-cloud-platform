package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformIngressPortMapper;
import java.util.Date;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class GpuAdmissionSharedIngressMapperTest {
    @Test
    void appCanReleaseAndReusePortsWhileAdmissionTracksTheOriginalService() throws Exception {
        var db = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String path = "mapper/system/PlatformIngressPortMapper.xml";
        try (var xml = Resources.getResourceAsStream(path)) {
            new XMLMapperBuilder(xml, config, path, config.getSqlFragments()).parse();
        }
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession(true);
             var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    create table platform_application(id varchar primary key, slug varchar, cluster_id varchar,
                      namespace varchar, deleted_at timestamp, live_release_no int)
                    """);
            sql.execute("""
                    create table platform_ingress_port(id bigint primary key, cluster_id varchar, port int, namespace varchar,
                      app_id varchar, service_key varchar, owner_kind varchar, protocol varchar, status varchar,
                      released_at timestamp, created_at timestamp, updated_at timestamp)
                    """);
            try (var file = Resources.getResourceAsStream("db/migration/V2026_12_16_4__gpu_admission_shared_ingress.sql")) {
                sql.execute(new String(file.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            try (var file = Resources.getResourceAsStream("db/migration/V2026_12_17_2__gpu_admission_overview.sql")) {
                var ddl = new String(file.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split(";")[0];
                for (var col : ddl.split("ADD COLUMN ")) {
                    if (col.startsWith("`sync_")) sql.execute("alter table platform_gpu_admission_member add column " + col.trim().replaceAll(",$", ""));
                }
            }
            try (var file = Resources.getResourceAsStream("db/migration/V2026_12_17_3__gpu_policy_verification.sql")) {
                String ddl = new String(file.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                for (var col : ddl.split("ADD COLUMN ")) {
                    if (col.startsWith("`")) sql.execute("alter table platform_gpu_admission_member add column " + col.trim().replaceAll(",$", ""));
                }
            }
            sql.execute("insert into platform_application values ('app1','cloud','mgmt','platform-system',null,0)");
            sql.execute("""
                    insert into platform_ingress_port values (1,'mgmt',20026,'platform-system','app1',
                    'k8s-server','APP','HTTPS_R','ACTIVE',null,current_timestamp,current_timestamp)
                    """);
            var mapper = session.getMapper(PlatformIngressPortMapper.class);
            assertThat(mapper.countLegacyGpuAdmissions()).isZero();
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "k8s-server")).isEmpty();
            sql.execute("update platform_application set live_release_no = 1");
            session.clearCache(); // JDBC 直接更新不会使 MyBatis 的一级缓存失效。
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "k8s-server")).isEmpty();
            var reserved = mapper.selectActiveByService("app1", "k8s-server");
            reserved.setProtocol("HTTPS");
            assertThat(mapper.updateProtocol(reserved)).isOne();
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "k8s-server")).singleElement()
                    .satisfies(entry -> assertThat(entry.getBackendService()).isEqualTo("cloud-k8s-server"));
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "cloud-k8s-server")).hasSize(1);
            assertThat(mapper.gpuIngressCandidates("other", "platform-system", "k8s-server")).isEmpty();
            assertThat(mapper.gpuIngressCandidates("mgmt", "tenant", "k8s-server")).isEmpty();
            var app = mapper.lockGpuIngress(1);
            assertThat(mapper.insertGpuMember("east",1,"192.0.2.1")).isOne();
            assertThat(mapper.insertGpuMember("west",1,"192.0.2.2")).isOne();
            assertThat(mapper.updateGpuSources("east",1,"192.0.2.3")).isOne();
            var members = mapper.activeGpuAdmissions();
            assertThat(members).hasSize(2);
            assertThat(members.getFirst().getSourceIps()).isEqualTo("192.0.2.3");
            assertThat(members.getFirst().getManagementId()).isEqualTo("mgmt");
            assertThat(members.getFirst().getTargetId()).isEqualTo("east");
            app.setProtocol("HTTP");
            assertThat(mapper.updateProtocol(app)).isOne();
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "k8s-server")).isEmpty();
            assertThat(mapper.releaseService("app1","k8s-server",new Date())).isOne();
            sql.execute("update platform_ingress_port set app_id='other', service_key='other', status='ACTIVE' where id=1");
            sql.execute("""
                    insert into platform_ingress_port values (2,'mgmt',20075,'platform-system','app1',
                    'k8s-server','APP','HTTPS','ACTIVE',null,current_timestamp,current_timestamp)
                    """);
            assertThat(mapper.lockGpuMembers()).containsExactly("east","west");
            assertThat(mapper.activeGpuAdmissions()).allSatisfy(m -> {
                assertThat(m.getAppId()).isEqualTo("app1");
                assertThat(m.getServiceKey()).isEqualTo("k8s-server");
                assertThat(m.getPort()).isEqualTo(20026);
            });
            assertThat(mapper.gpuIngressCandidates("mgmt", "platform-system", "k8s-server"))
                    .singleElement().satisfies(m -> assertThat(m.getPort()).isEqualTo(20075));
            assertThat(mapper.claimGpuSync("east","task")).isOne();
            assertThat(mapper.claimGpuSync("east","manual")).isZero();
            assertThat(mapper.claimGpuSync("west","manual")).isOne();
            assertThat(mapper.releaseGpuSync("east","manual")).isZero();
            assertThat(mapper.releaseGpuSync("east","task")).isOne();
            assertThat(mapper.claimGpuSync("east","manual")).isOne();
            assertThat(mapper.beginGpuRepair("east",1,20026,"expired-task")).isZero();
            assertThat(mapper.beginGpuRepair("east",1,20026,"manual")).isOne();
            assertThat(mapper.completeGpuMove("east",1,20026)).isOne();
            assertThat(mapper.gpuPolicyCurrent("east",1,20026,180)).isFalse();
            mapper.markGpuPolicy(1,true);
            assertThat(mapper.gpuPolicyCurrent("east",1,20026,180)).isTrue();
            assertThat(mapper.gpuPolicyCurrent("east",1,20026,0)).isFalse();
            mapper.revokeGpuMember("west",1);
            mapper.markGpuPolicy(1,true);
            assertThat(mapper.gpuPolicyCurrent("west",1,20026,180)).isFalse();
            assertThat(mapper.moveGpuIngress(1,2,20075,"PENDING")).isEqualTo(2);
            assertThat(mapper.completeGpuMove("east",1,20026)).isZero();
            assertThat(mapper.completeGpuMove("east",2,20075)).isOne();
            var moved = mapper.activeGpuAdmissions();
            assertThat(moved.getFirst().getSyncState()).isEqualTo("ACTIVE");
            assertThat(moved.getLast().getSyncState()).isEqualTo("PENDING");
            assertThat(moved.getLast().getPort()).isEqualTo(20075);
            assertThat(mapper.releaseApp("app1",new Date())).isOne();
            assertThat(mapper.moveGpuIngress(2,2,20075,"MISSING")).isEqualTo(2);
            assertThat(mapper.activeGpuAdmissions()).allSatisfy(m -> assertThat(m.getSyncState()).isEqualTo("MISSING"));
            assertThat(mapper.deleteGpuMember("east",2)).isOne();
            assertThat(mapper.deleteGpuMember("west",2)).isOne();
            assertThat(mapper.activeGpuAdmissions()).isEmpty();
        }
    }
}

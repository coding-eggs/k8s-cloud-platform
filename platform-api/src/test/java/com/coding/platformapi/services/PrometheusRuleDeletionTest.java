package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.data.mapper.alert.NotificationChannelMapper;
import com.coding.data.mapper.alert.RuleNotifyMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.platformapi.k8s.K8sClient;
import java.io.InputStream;
import java.sql.Statement;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 验证删除单条规则时关联数据的清理范围。 */
class PrometheusRuleDeletionTest {
    private final K8sClient cluster = mock(K8sClient.class);
    private final NotificationChannelMapper channelMapper = mock(NotificationChannelMapper.class);
    private NotificationChannelService channels;
    private SqlSession session;
    private RuleNotifyMapper bindings;
    private RuleNotifyBinder binder;
    private PrometheusRuleService rules;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:ruleDelete;MODE=MySQL");
        Configuration config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String path = "mapper/alert/RuleNotifyMapper.xml";
        try (InputStream xml = Resources.getResourceAsStream(path)) {
            new XMLMapperBuilder(xml, config, path, config.getSqlFragments()).parse();
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession();
        try (Statement sql = session.getConnection().createStatement()) {
            sql.execute("""
                    create table platform_rule_notify (
                      id varchar primary key, cluster_id varchar, namespace varchar, rule_name varchar,
                      channel_code varchar, user_ids varchar, created_at timestamp, updated_at timestamp,
                      unique (cluster_id, namespace, rule_name))
                    """);
            sql.execute("""
                    insert into platform_rule_notify (id,cluster_id,namespace,rule_name,channel_code,user_ids) values
                    ('1','east','alpha','cpu','ops','["u1"]'),
                    ('2','west','alpha','cpu','shared','["u2"]'),
                    ('3','east','beta','cpu','shared','["u3"]'),
                    ('4','east','alpha','disk','shared','["u4"]')
                    """);
        }
        bindings = session.getMapper(RuleNotifyMapper.class);
        channels = new NotificationChannelService(channelMapper, bindings, "");
        binder = new RuleNotifyBinder(channels, bindings, mock(PlatformUserTenantMapper.class));
        rules = new PrometheusRuleService(cluster, null, null, binder, null);
    }

    @AfterEach
    void close() {
        if (session != null) {
            session.close();
        }
    }

    @Test
    void deletingReleasesOnlyThisRuleAndSameNameCannotInheritRecipients() {
        rules.delete("cpu", "tenant", "east", "alpha");
        assertThat(bindings.countByChannel("ops")).isZero();
        assertThat(bindings.countByChannel("shared")).isEqualTo(3);

        PrometheusRuleDTO replacement = new PrometheusRuleDTO();
        replacement.setClusterId("east");
        replacement.setNamespace("alpha");
        replacement.setName("cpu");
        binder.fill(replacement);
        assertThat(replacement.getNotifyChannel()).isNull();
        assertThat(replacement.getNotifyUserIds()).isNullOrEmpty();
    }

    @Test
    void sharedChannelCanOnlyBeDeletedAfterItsLastRuleIsGone() {
        rules.delete("cpu", "tenant", "west", "alpha");
        rules.delete("cpu", "tenant", "east", "beta");
        assertThatThrownBy(() -> channels.delete("shared"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("1 条规则");
        rules.delete("disk", "tenant", "east", "alpha");
        channels.delete("shared");
        verify(channelMapper).deleteByCode("shared");
    }

    @Test
    void failedClusterDeletePreservesTheChannelAndRecipients() {
        doThrow(new IllegalStateException("cluster unavailable")).when(cluster).delete(any());
        assertThatThrownBy(() -> rules.delete("cpu", "tenant", "east", "alpha"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(bindings.countByChannel("ops")).isOne();
        assertThat(bindings.selectByRule("east", "alpha", "cpu").getUserIds()).isEqualTo("[\"u1\"]");
    }
}

package com.coding.common.components;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.coding.data.mapper.auth.Oauth2JwkMapper;
import com.coding.data.models.auth.Oauth2Jwk;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 同时检查日志正文和异常堆栈，防止解析失败时回显密钥记录或异常携带的输入。 */
class JwkServiceTest {
    private final Oauth2JwkMapper mapper = mock(Oauth2JwkMapper.class);
    private final JwkService service = new JwkService(mapper);
    private final Logger logger = (Logger) LoggerFactory.getLogger(JwkService.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void captureEvents() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
        appender.stop();
    }

    /** 中间一条记录损坏时仍按数据库顺序加载其他密钥，保留解析位置以便排查。 */
    @Test
    void malformedKeyIsSkippedWithoutLoggingInput() throws JOSEException {
        Oauth2Jwk invalid = new Oauth2Jwk();
        invalid.setId("bootstrap-signing");
        invalid.setKid("kid-marker");
        invalid.setJwkJson("""
                {"kty":"invalid-type-marker","k":"key-material-marker"}
                """);
        when(mapper.selectAll()).thenReturn(List.of(valid("first"), invalid, valid("last")));

        assertThat(service.loadAllJwkFromDb()).extracting(JWK::getKeyID).containsExactly("first", "last");

        assertThat(failureLog()).contains("bootstrap-signing", "ParseException", "com.nimbusds.jose.jwk.JWK.parse")
                .doesNotContain("kid-marker", "invalid-type-marker", "key-material-marker");
    }

    /** 模拟消息、原因链和被抑制异常都携带输入，验证日志中不保留这些引用。 */
    @Test
    void nestedAndSuppressedMessagesStayOutOfTheLog() {
        IllegalArgumentException failure = new IllegalArgumentException("message-marker",
                new IllegalStateException("cause-marker"));
        failure.addSuppressed(new RuntimeException("suppressed-marker"));
        Oauth2Jwk invalid = mock(Oauth2Jwk.class);
        when(invalid.getId()).thenReturn("invalid-id-marker\nforged-line");
        when(invalid.getJwkJson()).thenThrow(failure);
        when(mapper.selectAll()).thenReturn(List.of(invalid));

        assertThat(service.loadAllJwkFromDb()).isEmpty();

        assertThat(failureLog()).contains("IllegalArgumentException")
                .doesNotContain("message-marker", "cause-marker", "suppressed-marker",
                        "invalid-id-marker", "forged-line");
    }

    /** 数据库访问失败仍交给调用方处理，不能被当成单条坏记录跳过。 */
    @Test
    void databaseFailureStillPropagates() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("database unavailable");
        when(mapper.selectAll()).thenThrow(failure);

        assertThatThrownBy(service::loadAllJwkFromDb).isSameAs(failure);
        assertThat(appender.list).isEmpty();
    }

    private String failureLog() {
        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.getFirst();
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        IThrowableProxy exception = event.getThrowableProxy();
        assertThat(exception).isNotNull();
        assertThat(exception.getCause()).isNull();
        assertThat(exception.getSuppressed()).isNullOrEmpty();
        return event.getFormattedMessage() + ThrowableProxyUtil.asString(exception);
    }

    private static Oauth2Jwk valid(String kid) throws JOSEException {
        Oauth2Jwk entity = new Oauth2Jwk();
        entity.setJwkJson(new OctetSequenceKeyGenerator(256).keyID(kid).generate().toJSONString());
        return entity;
    }
}

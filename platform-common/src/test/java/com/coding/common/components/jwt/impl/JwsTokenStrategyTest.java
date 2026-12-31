package com.coding.common.components.jwt.impl;

import com.coding.common.components.jwt.JwtProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyOperation;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.JWKGenerator;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 使用本次测试生成的密钥验证 JWS 契约，断言只比较状态和非敏感声明。 */
class JwsTokenStrategyTest {

    private static final JWTClaimsSet CLAIMS = new JWTClaimsSet.Builder().subject("test-user").build();

    /** 覆盖原有三类签名器。非对称密钥只向验签端提供公钥，并模拟从数据库重新解析 JWK。 */
    @ParameterizedTest
    @ValueSource(strings = {"HS256", "HS384", "HS512", "RS256", "RS384", "RS512",
            "PS256", "PS384", "PS512", "ES256", "ES384", "ES512"})
    void signsAndVerifiesWithConfiguredAlgorithm(String algorithm) throws Exception {
        JWK key = key(algorithm);
        JWK verificationKey = key instanceof OctetSequenceKey ? key : key.toPublicJWK();
        JwsTokenStrategy<String> reader = strategy(JWK.parse(verificationKey.toJSONString()));

        String token = strategy(key).generateToken("value", "access", 300, "test-user");
        SignedJWT result = (SignedJWT) reader.getJWT(token);

        assertThat(result.getState()).isEqualTo(JWSObject.State.VERIFIED);
        assertThat(result.getHeader().getAlgorithm().getName()).isEqualTo(algorithm);
        assertThat(result.getHeader().getKeyID()).isEqualTo("test-key");
        assertThat(result.getJWTClaimsSet().getSubject()).isEqualTo("test-user");
        assertThat(reader.parseToken(token, String.class)).isEqualTo("value");
        assertThat(reader.validateToken(token)).isTrue();
    }

    /** 多个同用途、同算法和同编号的候选保持来源顺序，第一把验签失败时不能改用下一把。 */
    @Test
    void preservesFirstMatchAndDoesNotRetryWithAnotherKey() throws Exception {
        JWK first = key("HS256");
        JWK second = key("HS256");
        JwsTokenStrategy<String> ordered = strategy(first, second);
        String token = ordered.generateToken("value", "access", 300, "test-user");

        assertThat(strategy(first).validateToken(token)).isTrue();
        assertThat(strategy(second).validateToken(token)).isFalse();
        assertThat(ordered.validateToken(token)).isTrue();
        assertThat(strategy(second, first).validateToken(token)).isFalse();
    }

    /** 模拟密钥源返回标注了正确算法、实际类型却不匹配的记录。解析和签名都应明确拒绝。 */
    @ParameterizedTest
    @ValueSource(strings = {"HS256", "RS256", "ES256"})
    void rejectsIncompatibleVerificationKey(String algorithm) throws Exception {
        JWK signingKey = key(algorithm);
        String token = strategy(signingKey).sign(CLAIMS, signingKey);
        JwsTokenStrategy<String> service = strategy(incompatibleKey(algorithm));

        assertThatThrownBy(() -> service.getJWT(token)).isInstanceOf(JOSEException.class);
        assertThat(service.validateToken(token)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HS256", "RS256", "ES256"})
    void rejectsIncompatibleSigningKeyBeforeSerialization(String algorithm) throws Exception {
        JWK wrongType = incompatibleKey(algorithm);
        assertThatThrownBy(() -> strategy(wrongType).sign(CLAIMS, wrongType)).isInstanceOf(JOSEException.class);
    }

    private static JWK incompatibleKey(String algorithm) throws JOSEException {
        JWKGenerator<? extends JWK> generator = "HS256".equals(algorithm)
                ? new ECKeyGenerator(Curve.P_256) : new OctetSequenceKeyGenerator(512);
        return generator.keyID("test-key").keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.parse(algorithm)).generate();
    }

    /** 用途与签名不符的密钥不参与选择，即使来源未执行筛选也不能用来验签。 */
    @Test
    void requiresSigningUseOnBothPathsAndFiltersBeforeChoosing() throws Exception {
        OctetSequenceKey key = (OctetSequenceKey) key("HS256");
        OctetSequenceKey encryption = new OctetSequenceKey.Builder(key).keyUse(KeyUse.ENCRYPTION).build();
        OctetSequenceKey unspecified = new OctetSequenceKey.Builder(key).keyUse(null).build();
        String token = strategy(key).sign(CLAIMS, key);
        JwsTokenStrategy<String> service = strategy((selector, context) -> {
            assertThat(selector.getMatcher().getKeyUses()).containsExactly(KeyUse.SIGNATURE);
            return selector.select(new JWKSet(List.of(encryption, key)));
        });

        assertThat(service.validateToken(token)).isTrue();
        for (JWK invalid : List.of(encryption, unspecified)) {
            JwsTokenStrategy<String> unfiltered = strategy((selector, context) -> List.of(invalid));
            assertThatThrownBy(() -> unfiltered.getJWT(token)).isInstanceOf(JOSEException.class);
            assertThatThrownBy(() -> service.sign(CLAIMS, invalid)).isInstanceOf(JOSEException.class);
        }
    }

    /** 声明了 key_ops 时按实际操作检查。客户端 HMAC 可不带 kid。 */
    @Test
    void respectsExplicitKeyOperationsAndAcceptsAbsentKeyId() throws Exception {
        OctetSequenceKey key = (OctetSequenceKey) key("HS256");
        JWK signer = new OctetSequenceKey.Builder(key).keyID(null)
                .keyOperations(Set.of(KeyOperation.SIGN)).build();
        JWK verifier = new OctetSequenceKey.Builder(key).keyID(null)
                .keyOperations(Set.of(KeyOperation.VERIFY)).build();
        String token = strategy(signer).sign(CLAIMS, signer);

        assertThat(strategy(verifier).validateToken(token)).isTrue();
        assertThatThrownBy(() -> strategy(signer).getJWT(token)).isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> strategy(verifier).sign(CLAIMS, verifier)).isInstanceOf(JOSEException.class);
    }

    /** 候选缺失时给出受控异常。上层布尔判断、剩余时长和令牌标识仍沿用原来的降级约定。 */
    @Test
    void emptySelectionFailsWithoutReadingClaims() throws Exception {
        JWK key = key("HS256");
        String token = strategy(key).generateToken("value", "access", 300, "test-user");
        JwsTokenStrategy<String> empty = strategy((selector, context) -> List.of());

        assertThatThrownBy(() -> empty.generateToken("value", "access", 300, "test-user"))
                .isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> empty.getJWT(token)).isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> empty.getData(token)).isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> empty.parseToken(token, String.class)).isInstanceOf(JOSEException.class);
        assertThat(empty.validateToken(token)).isFalse();
        assertThat(empty.getRemainingSeconds(token)).isZero();
        assertThat(empty.getTokenId(token)).isNull();
    }

    /** 编号、算法和用途相同但密钥内容不同，保留各类签名原有的验签失败异常。 */
    @ParameterizedTest
    @ValueSource(strings = {"HS256", "RS256", "ES256"})
    void rejectsInvalidSignature(String algorithm) throws Exception {
        JWK signingKey = key(algorithm);
        String token = strategy(signingKey).sign(CLAIMS, signingKey);
        JwsTokenStrategy<String> reader = strategy(key(algorithm));

        Class<? extends JOSEException> expected = signingKey instanceof OctetSequenceKey
                ? JOSEException.class : JWKException.class;
        assertThatThrownBy(() -> reader.getJWT(token)).isExactlyInstanceOf(expected).hasMessage("token 验签失败");
        assertThat(reader.validateToken(token)).isFalse();
    }

    /** 保留密钥轮换时的查询方式，按编号、签名用途与算法过滤后才使用来源顺序。 */
    @Test
    void selectsTheFirstMatchingKeyDuringRotation() throws Exception {
        OctetSequenceKey key = (OctetSequenceKey) key("HS256");
        OctetSequenceKey other = (OctetSequenceKey) key("HS256");
        JWK old = new OctetSequenceKey.Builder(other).keyID("previous").build();
        JWK differentAlgorithm = new OctetSequenceKey.Builder(other).algorithm(JWSAlgorithm.HS512).build();
        JwsTokenStrategy<String> service = strategy(old, differentAlgorithm, key);
        String token = strategy(key).generateToken("value", "access", 300, "test-user");

        assertThat(service.getData(token)).isEqualTo("value");
        assertThat(service.getTokenId(token)).isNotBlank();
        assertThat(service.getRemainingSeconds(token)).isPositive();
    }

    @Test
    void rejectsMissingKeyOrAlgorithmAndDoesNotEchoUnsupportedAlgorithm() throws Exception {
        OctetSequenceKey key = (OctetSequenceKey) key("HS256");
        JWK noAlgorithm = new OctetSequenceKey.Builder(key).algorithm(null).build();
        JWK unsupported = new OctetSequenceKey.Builder(key).algorithm(new JWSAlgorithm("algorithm-marker")).build();
        JwsTokenStrategy<String> service = strategy(key);

        assertThatThrownBy(() -> service.sign(CLAIMS, null)).isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> service.sign(CLAIMS, noAlgorithm)).isInstanceOf(JOSEException.class);
        assertThatThrownBy(() -> service.sign(CLAIMS, unsupported))
                .isInstanceOf(NoSuchAlgorithmException.class).satisfies(JwsTokenStrategyTest::assertSanitized);
        assertThatThrownBy(() -> service.getJWT("invalid-input-marker"))
                .isInstanceOf(ParseException.class).satisfies(JwsTokenStrategyTest::assertSanitized);
    }

    /** 来源返回同一材料但元数据与查询不符时也要拒绝，不能依赖来源一定执行过筛选。 */
    @Test
    void checksSelectedKeyIdAndAlgorithm() throws Exception {
        OctetSequenceKey key = (OctetSequenceKey) key("HS256");
        String token = strategy(key).sign(CLAIMS, key);
        JWK otherId = new OctetSequenceKey.Builder(key).keyID("other").build();
        JWK otherAlgorithm = new OctetSequenceKey.Builder(key).algorithm(JWSAlgorithm.HS512).build();
        for (JWK invalid : List.of(otherId, otherAlgorithm)) {
            JwsTokenStrategy<String> service = strategy((selector, context) -> List.of(invalid));
            assertThatThrownBy(() -> service.getJWT(token)).isInstanceOf(JOSEException.class);
        }
    }

    /** 第一把候选的私钥不可用时不能改签，也不能向调用方传递底层诊断原文。 */
    @Test
    void publicKeyCannotBeUsedForSigning() throws Exception {
        JWK key = key("RS256");
        JwsTokenStrategy<String> service = strategy(key.toPublicJWK(), key);
        assertThatThrownBy(() -> service.generateToken("value", "access", 300, "test-user"))
                .isInstanceOf(JOSEException.class).hasMessage("令牌签名失败");
    }

    /** 密钥仓库的运行时异常可能带有持久化参数，只保留故障类型和栈位置。 */
    @Test
    void sanitizesRepositoryFailureWithoutLosingItsType() {
        JwsTokenStrategy<String> service = strategy((selector, context) -> {
            throw new IllegalStateException("repository-marker");
        });
        assertThatThrownBy(() -> service.generateToken("value", "access", 300, "test-user"))
                .isInstanceOf(JOSEException.class).hasStackTraceContaining("IllegalStateException")
                .satisfies(JwsTokenStrategyTest::assertSanitized);
    }

    /** 密钥来源异常可能带有密钥、令牌或数据库原文。异常链和被抑制异常也不得传出。 */
    @Test
    void masksSourceFailureIncludingNestedExceptions() throws Exception {
        JWK key = key("HS256");
        String token = strategy(key).sign(CLAIMS, key);
        JwsTokenStrategy<String> broken = strategy((selector, context) -> {
            KeySourceException failure = new KeySourceException("source-marker",
                    new IllegalStateException("nested-marker"));
            failure.addSuppressed(new IllegalArgumentException("suppressed-marker"));
            throw failure;
        });

        assertThatThrownBy(() -> broken.getJWT(token)).isInstanceOf(JOSEException.class)
                .satisfies(JwsTokenStrategyTest::assertSanitized);
        assertThatThrownBy(() -> broken.generateToken("value", "access", 300, "test-user"))
                .isInstanceOf(JOSEException.class).satisfies(JwsTokenStrategyTest::assertSanitized);
    }

    private static void assertSanitized(Throwable failure) {
        assertThat(Throwables.getStackTrace(failure)).doesNotContain("-marker");
    }

    private static JWK key(String algorithm) throws JOSEException {
        JWKGenerator<? extends JWK> generator = switch (algorithm) {
            case "ES256" -> new ECKeyGenerator(Curve.P_256);
            case "ES384" -> new ECKeyGenerator(Curve.P_384);
            case "ES512" -> new ECKeyGenerator(Curve.P_521);
            case "HS256", "HS384", "HS512" -> new OctetSequenceKeyGenerator(512);
            default -> new RSAKeyGenerator(2048);
        };
        return generator.algorithm(JWSAlgorithm.parse(algorithm)).keyID("test-key")
                .keyUse(KeyUse.SIGNATURE).generate();
    }

    private static JwsTokenStrategy<String> strategy(JWK... keys) {
        return strategy(new ImmutableJWKSet<>(new JWKSet(List.of(keys))));
    }

    private static JwsTokenStrategy<String> strategy(JWKSource<SecurityContext> source) {
        return new JwsTokenStrategy<>(new JwtProperties(), JsonMapper.builder().build(), source);
    }
}

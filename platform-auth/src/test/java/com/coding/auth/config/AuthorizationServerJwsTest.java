package com.coding.auth.config;

import com.coding.auth.PlatformAuthApplication;
import com.coding.common.components.JwkService;
import com.coding.common.components.jwt.JwtProperties;
import com.coding.common.components.jwt.impl.JweTokenStrategy;
import com.coding.common.components.jwt.impl.JwsTokenStrategy;
import com.coding.data.models.system.SecurityUser;
import com.nimbusds.jose.JWEObject;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.AESDecrypter;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jose.jws.JwsAlgorithm;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 通过 Auth 的实际编码器检查签发顺序，只替换密钥存储和客户端密钥解封。 */
@ExtendWith(MockitoExtension.class)
class AuthorizationServerJwsTest {

    @Mock
    private JwkService keys;
    @Mock
    private JweTokenStrategy<Object> sealedSecrets;

    /** 客户端 HMAC 沿用解封后的密钥，不要求 kid，也不读取平台密钥。 */
    @Test
    void signsWithClientSecretWithoutLookingUpServerKeys() throws Exception {
        String secret = UUID.randomUUID().toString();
        when(sealedSecrets.getData("sealed-signature")).thenReturn(secret);
        CustomClientSetting setting = CustomClientSetting.builder().jwtType("JWS")
                .jwsSigAlg("HS256").jwsSecret("sealed-signature").build();

        Jwt jwt = encoder().encode(parameters(setting, MacAlgorithm.HS256));
        SignedJWT signed = SignedJWT.parse(jwt.getTokenValue());

        assertThat(signed.verify(new MACVerifier(secret.getBytes(StandardCharsets.UTF_8)))).isTrue();
        assertThat(signed.getHeader().getKeyID()).isNull();
        assertThat(signed.getJWTClaimsSet().getClaim(CustomClientSetting.CUSTOM_SETTING_KEY)).isNull();
        verifyNoInteractions(keys);
    }

    /** 加密令牌的内层仍按服务端密钥顺序签名，外层使用客户端配置，签名内容不包含内部设置。 */
    @Test
    void encryptsTheSignedTokenUsingTheFirstMatchingServerKey() throws Exception {
        RSAKey first = new RSAKeyGenerator(2048).algorithm(JWSAlgorithm.RS256)
                .keyUse(KeyUse.SIGNATURE).keyID("first").generate();
        RSAKey next = new RSAKeyGenerator(2048).algorithm(JWSAlgorithm.RS256)
                .keyUse(KeyUse.SIGNATURE).keyID("next").generate();
        when(keys.loadAllJwkFromDb()).thenReturn(List.of(first, next));
        String secret = UUID.randomUUID().toString().replace("-", "");
        when(sealedSecrets.getData("sealed-encryption")).thenReturn(secret);
        CustomClientSetting setting = CustomClientSetting.builder().jwtType("JWE").jwsSigAlg("RS256")
                .jweKeyAlg("A256KW").jweEncMethod("A256GCM").jweSecret("sealed-encryption").build();

        Jwt jwt = encoder().encode(parameters(setting, SignatureAlgorithm.RS256));
        JWEObject outer = JWEObject.parse(jwt.getTokenValue());
        outer.decrypt(new AESDecrypter(secret.getBytes(StandardCharsets.UTF_8)));
        SignedJWT inner = SignedJWT.parse(outer.getPayload().toString());

        assertThat(outer.getHeader().getContentType()).isEqualTo("JWT");
        assertThat(inner.getHeader().getKeyID()).isEqualTo("first");
        assertThat(inner.verify(new RSASSAVerifier(first.toPublicJWK()))).isTrue();
        assertThat(inner.getJWTClaimsSet().getSubject()).isEqualTo("test-user");
        assertThat(inner.getJWTClaimsSet().getClaim(CustomClientSetting.CUSTOM_SETTING_KEY)).isNull();
    }

    /** 首选密钥类型异常时沿用 Auth 的签发失败提示，不向后重试或进入 JWE。 */
    @Test
    void incompatibleFirstKeyIsReportedAsEncodingFailureBeforeJwe() throws Exception {
        JWK incompatible = new OctetSequenceKeyGenerator(512).algorithm(JWSAlgorithm.RS256)
                .keyUse(KeyUse.SIGNATURE).keyID("invalid-key-marker").generate();
        RSAKey next = new RSAKeyGenerator(2048).algorithm(JWSAlgorithm.RS256)
                .keyUse(KeyUse.SIGNATURE).keyID("next").generate();
        when(keys.loadAllJwkFromDb()).thenReturn(List.of(incompatible, next));
        CustomClientSetting setting = CustomClientSetting.builder().jwtType("JWE").jwsSigAlg("RS256")
                .jweKeyAlg("A256KW").jweSecret("sealed-encryption").build();
        JwtEncoder encoder = encoder();

        assertThatThrownBy(() -> encoder.encode(parameters(setting, SignatureAlgorithm.RS256)))
                .isInstanceOf(JwtEncodingException.class).hasMessage("jwt 签名失败").hasNoCause();
        verifyNoInteractions(sealedSecrets);
    }

    private JwtEncoder encoder() {
        JWKSource<SecurityContext> source = new PlatformAuthApplication().jwkSource(keys);
        JwsTokenStrategy<SecurityUser> signing = new JwsTokenStrategy<>(
                new JwtProperties(), JsonMapper.builder().build(), source);
        AuthorizationServerConfig config = new AuthorizationServerConfig();
        ReflectionTestUtils.setField(config, "jwsTokenStrategy", signing);
        ReflectionTestUtils.setField(config, "jweTokenStrategy", sealedSecrets);
        return config.jwtEncoder(source, new CustomJweEncoder(null, sealedSecrets));
    }

    private static JwtEncoderParameters parameters(CustomClientSetting setting, JwsAlgorithm algorithm) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().subject("test-user").issuedAt(now).expiresAt(now.plusSeconds(300))
                .claim(CustomClientSetting.CUSTOM_SETTING_KEY, setting).build();
        return JwtEncoderParameters.from(JwsHeader.with(algorithm).build(), claims);
    }
}

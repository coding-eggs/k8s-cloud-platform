package com.coding.common.components.jwt.impl;


import com.coding.common.components.jwt.JwtProperties;
import com.coding.common.components.jwt.JwtStrategy;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;


/**
 * jws 实现jwt 内容可被读取 base64 解码即可。保证完整性和真实性，防篡改。
 */
@Slf4j
@Component
@ConditionalOnBean(JwtProperties.class)
@RequiredArgsConstructor
public class JwsTokenStrategy<T> implements JwtStrategy<T> {

    private final JwtProperties jwtProperties;
    private final JsonMapper jsonMapper;

    private static final String CLAIM_KEY_TOKEN_ID = "jti";
    private static final String CLAIM_KEY_TYPE = "type";

    private final JWKSource<SecurityContext> jwkSource;

    /**
     * 将身份数据和有效期写入访问令牌。
     *
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    @Override
    public String generateToken(T t, String tokenType, long expirationSeconds, String subject)
            throws NoSuchAlgorithmException, InvalidKeySpecException, JOSEException {

        JWTClaimsSet claimsSet = new JWTClaimsSet.Builder()
                .subject(subject)
                .issuer(jwtProperties.getIssuer())
                .expirationTime(Date.from(Instant.now().plusSeconds(expirationSeconds)))
                .claim(jwtProperties.getDataKey(), t)
                .claim(CLAIM_KEY_TYPE, tokenType)
                .claim(CLAIM_KEY_TOKEN_ID, UUID.randomUUID().toString())
                .claim("iat", Instant.now().getEpochSecond())
                .build();
        JWK jwk = jwkSource.get(new JWKSelector(new JWKMatcher.Builder()
                .keyUse(KeyUse.SIGNATURE)
                .build()), null).getFirst();

        return sign(claimsSet, jwk);
    }

    /**
     * 对待签发的令牌执行签名。
     *
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    public String sign(JWTClaimsSet claimsSet, JWK jwk) throws NoSuchAlgorithmException, InvalidKeySpecException, JOSEException {

        JWSAlgorithm jwsAlgorithm = JWSAlgorithm.parse(jwk.getAlgorithm().getName());
        SignedJWT signedJWT = new SignedJWT(
                new JWSHeader.Builder(jwsAlgorithm)
                        .keyID(jwk.getKeyID())
                        .build(),
                claimsSet);
        //对称加密
        if (JWSAlgorithm.Family.HMAC_SHA.contains(jwsAlgorithm)) {
            if (jwk instanceof OctetSequenceKey octetSequenceKey) {
                MACSigner macSigner = new MACSigner(octetSequenceKey);
                signedJWT.sign(macSigner);
            }

        } else if (JWSAlgorithm.Family.RSA.contains(jwsAlgorithm)) {

            if (jwk instanceof RSAKey rsaKey) {
                RSASSASigner rsassaSigner = new RSASSASigner(rsaKey);
                signedJWT.sign(rsassaSigner);
            }

        } else if (JWSAlgorithm.Family.EC.contains(jwsAlgorithm)) {

            if (jwk instanceof ECKey ecKey) {
                ECDSASigner ecdsaSigner = new ECDSASigner(ecKey);
                signedJWT.sign(ecdsaSigner);
            }

        }  else {
            throw new NoSuchAlgorithmException("不支持的算法：" + jwk.getAlgorithm());
        }

        return signedJWT.serialize();
    }



    /**
     * 解析令牌并还原指定类型的业务数据。
     *
     * @throws ParseException 输入格式无法解析
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    @Override
    public T parseToken(String token, Class<T> clazz) throws ParseException, JOSEException, NoSuchAlgorithmException {
        JWTClaimsSet claimsFromToken = getJWT(token).getJWTClaimsSet();
        return jsonMapper.convertValue(claimsFromToken.getClaim(jwtProperties.getDataKey()), clazz);
    }

    /**
     * 读取令牌携带的业务数据。
     *
     * @throws ParseException 输入格式无法解析
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    @Override
    public String getData(String token) throws ParseException, NoSuchAlgorithmException, JOSEException {
        JWTClaimsSet claimsFromToken = getJWT(token).getJWTClaimsSet();
        return claimsFromToken.getClaimAsString(jwtProperties.getDataKey());
    }


    /**
     * 解析令牌并取得 JWT 对象。
     *
     * @throws ParseException 输入格式无法解析
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    @Override
    public JWT getJWT(String token) throws ParseException, JOSEException, NoSuchAlgorithmException {

        SignedJWT signedJWT = SignedJWT.parse(token);
        String keyID = signedJWT.getHeader().getKeyID();
        JWSAlgorithm jwsAlgorithm = signedJWT.getHeader().getAlgorithm();
        JWK jwk = jwkSource.get(new JWKSelector(new JWKMatcher.Builder()
                .keyID(keyID)
                .algorithm(jwsAlgorithm)
                .build()), null).getFirst();

        //对称加密
        if (JWSAlgorithm.Family.HMAC_SHA.contains(jwsAlgorithm)) {

            if (jwk instanceof OctetSequenceKey octetSequenceKey) {
                MACVerifier verifier = new MACVerifier(octetSequenceKey);
                boolean valid = signedJWT.verify(verifier);
                if (!valid) {
                    throw new JOSEException("token 验签失败");
                }
            }

        } else if (JWSAlgorithm.Family.RSA.contains(jwsAlgorithm)) {

            if (jwk instanceof RSAKey rsaKey) {
                RSASSAVerifier verifier = new RSASSAVerifier(rsaKey);
                boolean valid = signedJWT.verify(verifier);
                if (!valid) {
                    throw new JWKException("token 验签失败");
                }
            }

        } else if (JWSAlgorithm.Family.EC.contains(jwsAlgorithm)) {

            if (jwk instanceof ECKey ecKey) {
                ECDSAVerifier ecdsaVerifier = new ECDSAVerifier(ecKey);
                boolean valid = signedJWT.verify(ecdsaVerifier);
                if (!valid) {
                    throw new JWKException("token 验签失败");
                }
            }

        } else {
            throw new NoSuchAlgorithmException("不支持的算法：" + jwsAlgorithm.getName());
        }

        return signedJWT;
    }


    /** 检查令牌是否满足当前策略的校验条件。 */
    @Override
    public boolean validateToken(String token) {
        try {
            getJWT(token);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 计算令牌距离过期的剩余秒数。 */
    @Override
    public long getRemainingSeconds(String token) {
        try {
            JWTClaimsSet claims = getJWT(token).getJWTClaimsSet();
            Date expiration = claims.getExpirationTime();
            return (expiration.getTime() - System.currentTimeMillis()) / 1000;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 读取令牌自身的标识。 */
    @Override
    public String getTokenId(String token) {
        try {
            JWTClaimsSet claims = getJWT(token).getJWTClaimsSet();
            return claims.getClaim(CLAIM_KEY_TOKEN_ID).toString();
        } catch (Exception e) {
            return null;
        }
    }


}

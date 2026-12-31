package com.coding.common.components.jwt.impl;

import com.coding.common.components.jwt.JwtProperties;
import com.coding.common.components.jwt.JwtStrategy;
import com.coding.common.exception.FailureDiagnostics;
import com.nimbusds.jose.Algorithm;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKException;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.KeyOperation;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWT;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/** 按签名密钥配置签发 JWS，读取声明前先验证签名。 */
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
     * @param t 业务数据
     * @param tokenType 令牌类型
     * @param expirationSeconds 有效期秒数
     * @param subject 令牌主体
     * @return 使用首选签名密钥签发的令牌
     * @throws NoSuchAlgorithmException 签名算法不受支持
     * @throws JOSEException 签名密钥不可用或签名失败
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
        // 只选择签名用途，沿用密钥来源的优先级，不因首选密钥异常而改签。
        JWK jwk = firstSigningKey(new JWKMatcher.Builder().keyUse(KeyUse.SIGNATURE).build());
        return sign(claimsSet, jwk);
    }

    /**
     * 使用调用方选定的服务端密钥或客户端 HMAC 密钥签名。
     *
     * @param claimsSet 待签名的声明
     * @param jwk 由签发流程选定的签名密钥，客户端 HMAC 可以没有密钥编号
     * @return 已完成签名的紧凑格式令牌
     * @throws NoSuchAlgorithmException 签名算法不受支持
     * @throws JOSEException 密钥不符合签名要求或签名失败
     */
    public String sign(JWTClaimsSet claimsSet, JWK jwk)
            throws NoSuchAlgorithmException, InvalidKeySpecException, JOSEException {
        // Auth 编码器也会直接传入密钥，不能只在查询时限制用途。
        requireOperation(jwk, KeyOperation.SIGN);
        // 签发算法取自已选密钥的声明，不为缺失或不支持的算法设置默认值。
        JWSAlgorithm algorithm = signatureAlgorithm(jwk.getAlgorithm());
        try {
            // 算法和实际密钥类型同时匹配后再构造签名器。
            JWSSigner signer = createSigner(algorithm, jwk);
            JWSHeader header = new JWSHeader.Builder(algorithm).keyID(jwk.getKeyID()).build();
            SignedJWT signedJWT = new SignedJWT(header, claimsSet);
            signedJWT.sign(signer);
            return signedJWT.serialize();
        } catch (JOSEException | RuntimeException failure) {
            // 只保留异常类型和栈帧，Auth 继续按签名失败映射为 JwtEncodingException。
            throw new JOSEException("令牌签名失败", FailureDiagnostics.diagnostic(failure));
        }
    }

    /** 不在三种签名器之间回退，密钥不匹配时终止签发。 */
    private static JWSSigner createSigner(JWSAlgorithm algorithm, JWK key) throws JOSEException {
        return switch (key) {
            case OctetSequenceKey secret when JWSAlgorithm.Family.HMAC_SHA.contains(algorithm) -> new MACSigner(secret);
            case RSAKey rsa when JWSAlgorithm.Family.RSA.contains(algorithm) -> new RSASSASigner(rsa);
            case ECKey ec when JWSAlgorithm.Family.EC.contains(algorithm) -> new ECDSASigner(ec);
            default -> throw new JWKException("签名算法与密钥类型不匹配");
        };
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
     * 按令牌头选择签名密钥，仅返回已通过验签的令牌。
     *
     * @param token 待验签的紧凑格式 JWS
     * @return 已通过签名验证的 JWT
     * @throws ParseException 令牌格式无效
     * @throws NoSuchAlgorithmException 签名算法不受支持
     * @throws JOSEException 找不到可用密钥或验签失败
     */
    @Override
    public JWT getJWT(String token) throws ParseException, JOSEException, NoSuchAlgorithmException {
        SignedJWT signedJWT;
        try {
            signedJWT = SignedJWT.parse(token);
        } catch (ParseException | RuntimeException failure) {
            // 解析异常可能含令牌头原文，对调用方保留格式错误的异常类型。
            ParseException invalid = new ParseException("令牌格式无效", 0);
            invalid.initCause(FailureDiagnostics.diagnostic(failure));
            throw invalid;
        }
        JWSHeader header = signedJWT.getHeader();
        // 拒绝不受支持的算法，异常文案不包含令牌头中的值。
        JWSAlgorithm algorithm = signatureAlgorithm(header.getAlgorithm());
        // 保持原有编号和算法筛选，再限定签名用途，排除用于 JWE 的加密密钥。
        JWKMatcher matcher = new JWKMatcher.Builder().keyID(header.getKeyID())
                .algorithm(algorithm).keyUse(KeyUse.SIGNATURE).build();
        JWK key = firstSigningKey(matcher);
        // 签名和验签可以授权给不同密钥，验签前核对该密钥的操作限制。
        requireOperation(key, KeyOperation.VERIFY);

        boolean verified;
        try {
            // 所有支持的算法都经过同一个验签入口，构造验签器失败时不能继续读取声明。
            JWSVerifier verifier = createVerifier(algorithm, key);
            verified = signedJWT.verify(verifier);
        } catch (JOSEException | RuntimeException failure) {
            throw new JOSEException("令牌验签失败", FailureDiagnostics.diagnostic(failure));
        }
        if (!verified) {
            // 保留原有异常契约，HMAC 与非对称签名的失败类型不同。
            if (key instanceof OctetSequenceKey) {
                throw new JOSEException("token 验签失败");
            }
            throw new JWKException("token 验签失败");
        }
        return signedJWT;
    }

    /** 非对称算法允许使用对应的公钥验签，实际密钥类型必须与算法族一致。 */
    private static JWSVerifier createVerifier(JWSAlgorithm algorithm, JWK key) throws JOSEException {
        return switch (key) {
            case OctetSequenceKey secret when JWSAlgorithm.Family.HMAC_SHA.contains(algorithm) -> new MACVerifier(secret);
            case RSAKey rsa when JWSAlgorithm.Family.RSA.contains(algorithm) -> new RSASSAVerifier(rsa);
            case ECKey ec when JWSAlgorithm.Family.EC.contains(algorithm) -> new ECDSAVerifier(ec);
            default -> throw new JWKException("验签算法与密钥类型不匹配");
        };
    }

    /** 只接受来源返回的首项，并再次核对筛选条件，避免使用来源意外返回的其他密钥。 */
    private JWK firstSigningKey(JWKMatcher matcher) throws JOSEException {
        List<JWK> keys;
        try {
            keys = jwkSource.get(new JWKSelector(matcher), null);
        } catch (KeySourceException | RuntimeException failure) {
            // 来源异常的消息及原因链可能带有密钥材料。
            throw new JOSEException("读取签名密钥失败", FailureDiagnostics.diagnostic(failure));
        }
        JWK first = keys == null || keys.isEmpty() ? null : keys.getFirst();
        if (first == null || !matcher.matches(first)) {
            throw new JWKException("未找到匹配的签名密钥");
        }
        return first;
    }

    /** 平台签名密钥必须标注 sig。若声明了 key_ops，还须允许当前操作。 */
    private static void requireOperation(JWK key, KeyOperation operation) throws JWKException {
        if (key == null || !KeyUse.SIGNATURE.equals(key.getKeyUse())) {
            throw new JWKException("签名密钥不可用");
        }
        if (key.getKeyOperations() != null && !key.getKeyOperations().contains(operation)) {
            throw new JWKException("密钥不允许当前操作");
        }
    }

    /** 签发和验签沿用同一组算法族。未知算法名称可能来自外部令牌，不写入异常。 */
    private static JWSAlgorithm signatureAlgorithm(Algorithm declared) throws NoSuchAlgorithmException, JWKException {
        if (declared == null) {
            throw new JWKException("签名密钥缺少算法");
        }
        JWSAlgorithm algorithm = JWSAlgorithm.parse(declared.getName());
        if (JWSAlgorithm.Family.HMAC_SHA.contains(algorithm) || JWSAlgorithm.Family.RSA.contains(algorithm)
                || JWSAlgorithm.Family.EC.contains(algorithm)) {
            return algorithm;
        }
        throw new NoSuchAlgorithmException("不支持的签名算法");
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

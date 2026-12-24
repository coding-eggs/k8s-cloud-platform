package com.coding.common.components.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jwt.JWT;

import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.text.ParseException;

/**
 * jwt 策略接口
 */
public interface JwtStrategy<T> {


    /**
     * 根据令牌类型、有效期和主体签发令牌。
     *
     * @param t 令牌业务数据
     * @param tokenType 令牌类型
     * @param expirationSeconds 有效期，单位为秒
     * @param subject 令牌主体
     * @return 生成的令牌字符串
     * @throws NoSuchAlgorithmException 缺少所需算法
     * @throws ParseException 解析数据失败
     * @throws InvalidKeySpecException 密钥规格无效
     * @throws JOSEException JOSE 处理失败
     */
    String generateToken(T t, String tokenType, long expirationSeconds, String subject) throws NoSuchAlgorithmException, ParseException, InvalidKeySpecException, JOSEException;

    /**
     * 验证并解析令牌
     */
    T parseToken(String token, Class<T> clazz) throws  ParseException, JOSEException, NoSuchAlgorithmException, InvalidKeySpecException;


    /**
     * 读取令牌中的数据。
     *
     * @param token 待解析的令牌
     * @return 令牌数据文本
     * @throws ParseException 解析数据失败
     * @throws NoSuchAlgorithmException 缺少所需算法
     * @throws JOSEException JOSE 处理失败
     */
    String getData(String token) throws ParseException, NoSuchAlgorithmException, JOSEException;

    /**
     * 将令牌解析为 JWT 对象。
     *
     * @param token 待解析的令牌
     * @return 解析后的 JWT
     * @throws ParseException 解析数据失败
     * @throws JOSEException JOSE 处理失败
     * @throws NoSuchAlgorithmException 缺少所需算法
     * @throws InvalidKeySpecException 密钥规格无效
     */
    JWT getJWT(String token) throws ParseException, JOSEException, NoSuchAlgorithmException, InvalidKeySpecException;

    /**
     * 验证令牌是否有效
     */
    boolean validateToken(String token);

    /**
     * 获取令牌剩余有效期（秒）
     */
    long getRemainingSeconds(String token);

    /**
     * 获取令牌ID（用于防重放）
     */
    String getTokenId(String token);

}

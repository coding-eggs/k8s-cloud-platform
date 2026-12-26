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
     * 验证并解析令牌，将配置指定的业务数据声明转换为目标类型。
     *
     * @param token 待验证的令牌字符串
     * @param clazz 业务数据的目标类型
     * @return 从令牌中解析并转换得到的业务数据
     * @throws ParseException 令牌或声明集无法解析
     * @throws JOSEException 验签或解密等 JOSE 处理失败
     * @throws NoSuchAlgorithmException 所需的加密算法不可用
     * @throws InvalidKeySpecException 策略使用的密钥规格无效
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
     * 验证令牌是否有效。
     *
     * @param token 待验证的令牌字符串
     * @return 当前策略验证通过时返回 {@code true}，验证过程中发生异常时返回 {@code false}
     */
    boolean validateToken(String token);

    /**
     * 获取令牌剩余有效期。
     *
     * @param token 待读取过期时间的令牌字符串
     * @return 过期时间与当前时间相差的秒数，无法计算时返回 0
     */
    long getRemainingSeconds(String token);

    /**
     * 获取用于防重放的令牌标识。
     *
     * @param token 待读取标识的令牌字符串
     * @return 令牌标识，无法读取时返回 {@code null}
     */
    String getTokenId(String token);

}

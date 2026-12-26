package com.coding.platformapi.configs;

import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.components.jwt.PlatformJwtValidators;
import com.coding.common.components.jwt.QueryParameterBearerTokenResolver;
import com.coding.common.exception.EnumResponseType;
import com.nimbusds.jose.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.proc.*;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.StringUtils;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * platform-api 作为资源服务器，校验 platform-auth 签发的 JWT。
 *
 * <p>只校验「已登录」：接口级权限（权限表）与 403 审计都在平台网关（网关 spec §8）。
 * ⚠️ 前提是 api 端口只对网关开放（NetworkPolicy）—— 绕过网关直连 api 等于对所有登录用户全开。
 * 权限表本服务仍加载，只供 {@code /permission/match} 反查与启动交叉校验。
 */
@EnableWebSecurity
@Configuration(proxyBeanMethods = false)
public class ResourceServerConfig {

	/** 安全配置中声明的忽略路径。 */
	@Data
	@Configuration
	@ConfigurationProperties(prefix = "spring.security")
	public static class Properties {
		private String[] ignoreUrls;
	}


	/** 配置资源服务器的请求匹配、身份校验和访问规则。 */
	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, Properties properties,
										   JwtPermissionResolver permissionResolver,
										   @Value("${jwt.data-key:data}") String dataKey) {

		http
				.headers(header -> header
				.frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin)
				.cacheControl(HeadersConfigurer.CacheControlConfig::disable))
				.csrf(AbstractHttpConfigurer::disable)
				.authorizeHttpRequests(authorize -> authorize
						.requestMatchers(properties.getIgnoreUrls()).permitAll()
						//接口级判定（表驱动）已上收到网关，这里只要求登录
						.anyRequest().authenticated())
				//过滤器链层的认证/授权异常不会进 @ControllerAdvice，这里统一返回 ResponseData JSON
				.exceptionHandling(ex -> ex
						.authenticationEntryPoint((request, response, authException) ->
								writeAuthJson(response, 401, EnumResponseType.USER_UN_LOGIN))
						// 403 审计在网关（GatewayDeniedAuditor）；这里只剩方法级等少数拒绝，原样回 JSON
						.accessDeniedHandler((request, response, accessDeniedException) ->
								writeAuthJson(response, 403, EnumResponseType.NON_AUTH_ENTRY_POINT)))
				.oauth2ResourceServer(ors -> {
					//WS 握手无法带 Authorization 头，允许 token 走 query（access_token）
					//⚠️ /alert/webhook 例外：它用的是**共享密钥**，不是 JWT —— 那个 "Bearer xxx"
					//   会被 JWT 解码器拒掉（过滤器链层直接 401，控制器根本收不到）。
					//   故对这条路径**不解析 Bearer**，交给 AlertWebhookService 校验共享密钥。
					ors.bearerTokenResolver(new QueryParameterBearerTokenResolver() {
						@Override
						public String resolve(HttpServletRequest request) {
							return "/alert/webhook".equals(request.getServletPath()) ? null : super.resolve(request);
						}
					});
					//权限码不再随 token 下发（全量码表太大且有保鲜期），由 PermissionClosureResolver 按需解析
					ors.jwt(jwt -> jwt.jwtAuthenticationConverter(
							new PlatformJwtAuthenticationConverter(dataKey, permissionResolver)));
				});

		return http.build();
	}

	private void writeAuthJson(HttpServletResponse response, int status, EnumResponseType type) throws IOException {
		response.setStatus(status);
		response.setContentType("application/json;charset=UTF-8");
		response.getWriter().write(
				"{\"code\":" + type.getCode() + ",\"msg\":\"" + type.getMsg() + "\",\"data\":null}");
	}


	/** 提供资源服务器校验访问令牌所用的解码器。 */
	@Bean
	public JwtDecoder jwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
								 OAuth2JwtProperties oAuth2JwtProperties) {
		NimbusJwtDecoder decoder = buildDecoder(jwkSetUri, oAuth2JwtProperties);
		//自定义 decoder 会让 Boot 的 audiences 属性失效，aud 白名单必须在这里显式装上（理由见 PlatformJwtValidators）
		decoder.setJwtValidator(PlatformJwtValidators.withAudiences(oAuth2JwtProperties.getAudiences()));
		return decoder;
	}

	/** 根据资源服务器的令牌配置创建解码器。 */
	private NimbusJwtDecoder buildDecoder(String jwkSetUri, OAuth2JwtProperties oAuth2JwtProperties) {

		if (StringUtils.hasText(oAuth2JwtProperties.getType()) && "JWE".equals(oAuth2JwtProperties.getType())) {

			if (oAuth2JwtProperties.getJwe() != null) {
				//对称密钥
				String secret = oAuth2JwtProperties.getJwe().getSecret();
				//对称密钥加密算法
				String secretAlg = oAuth2JwtProperties.getJwe().getSecretAlg();
				//内容管理算法
				String encMethod = oAuth2JwtProperties.getJwe().getEncMethod();
				JWEAlgorithm jweAlgorithm = JWEAlgorithm.parse(secretAlg);
				//对称加密的JWE
				return NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
						.jwsAlgorithms(c -> c.addAll(getSupportAlg()))
						.jwtProcessorCustomizer(jwtProcessor -> {
							jwtProcessor.setJWEKeySelector(new JWEDecryptionKeySelector<>(jweAlgorithm, EncryptionMethod.parse(encMethod),
									//创建固定的jwkSource ，如有其他jwkSource，这里可直接更换 selector 策略
									(jwkSelector, context) -> {
										OctetSequenceKey octetSequenceKey = new OctetSequenceKey.Builder(secret.getBytes(StandardCharsets.UTF_8))
												.keyUse(KeyUse.ENCRYPTION)
												.algorithm(jweAlgorithm)
												.build();
										return Stream.of(octetSequenceKey).collect(Collectors.toUnmodifiableList());
									}));
						})
						.build();

			}else {
				//TODO 非对称加密的JWE需要给 auth server 提供 可用的jwk set uri, 解密自然也需要自己来设置jwkSources
				return new NimbusJwtDecoder(new DefaultJWTProcessor<>());
			}


		}else {
			if (oAuth2JwtProperties.getJws() != null) {
				//对称签名密钥
				String secret = oAuth2JwtProperties.getJws().getSecret();
				//对称签名密钥算法
				String secretAlg = oAuth2JwtProperties.getJws().getSecretAlg();
				SecretKey secretKey = new SecretKeySpec(
						secret.getBytes(StandardCharsets.UTF_8),
						getHMAC(secretAlg)
				);
				return NimbusJwtDecoder.withSecretKey(secretKey)
						.macAlgorithm(MacAlgorithm.from(secretAlg))
						.build();
			}else {
				//显示声明支持的算法
				return NimbusJwtDecoder.withJwkSetUri(jwkSetUri)
						.jwsAlgorithms(c -> c.addAll(getSupportAlg()))
						.build();
			}
		}
	}

	/** 获取当前配置所支持的签名算法。 */
	public List<SignatureAlgorithm> getSupportAlg() {
		return List.of(SignatureAlgorithm.RS256, SignatureAlgorithm.RS384, SignatureAlgorithm.RS512,
				SignatureAlgorithm.ES256, SignatureAlgorithm.ES384, SignatureAlgorithm.ES512);
	}

	/** 将令牌使用的 JOSE 算法名映射到对应的 HMAC 算法。 */
	public String getHMAC(String joseAlg) {
		return switch (joseAlg) {
            case "HS384" -> "HmacSHA384";
			case "HS512" -> "HmacSHA512";
			default -> "HmacSHA256";
		};
	}


	/** 配置跨域请求允许的来源和访问条件。 */
	@Bean
	public CorsConfigurationSource corsConfigurationSource() {
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		CorsConfiguration config = new CorsConfiguration();
		config.addAllowedHeader("*");
		config.addAllowedMethod("*");
		// allowCredentials=true 时 allowedOrigins 不能含字面量 "*"，用 pattern 回显请求 Origin
		config.addAllowedOriginPattern("*");
		config.setAllowCredentials(true);
		source.registerCorsConfiguration("/**", config);
		return source;
	}

}

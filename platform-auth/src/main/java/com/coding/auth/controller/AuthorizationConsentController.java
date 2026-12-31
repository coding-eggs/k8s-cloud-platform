package com.coding.auth.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.auth.client.OAuth2Scope;
import com.coding.auth.client.PlatformScopes;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;

/** OAuth2 授权确认的认证服务入口。 */
@Tag(name = "OAuth2 授权确认")
@RequiredArgsConstructor
@Controller
public class AuthorizationConsentController {

    private static final String CONSENT_PAGE = "/consent.html";

    private final RegisteredClientRepository registeredClientRepository;
    private final OAuth2AuthorizationConsentService authorizationConsentService;

    /**
     * 跳转到 OAuth2 授权确认页面。
     *
     * @param principal 当前登录主体，确认页的用户名从该主体取得
     * @param clientId 授权请求携带的客户端标识 {@code client_id}
     * @param scope 本次请求的 OAuth2 授权范围，多个值以空格分隔
     * @param state 原授权请求的状态值，编码后传给确认页
     * @param userCode 可选的设备授权用户码，非空时传给确认页
     */
    @Operation(summary = "跳转到 OAuth2 授权确认页面")
    @GetMapping(value = "/oauth2/consent")
    public String consent(Principal principal,
                          @RequestParam(OAuth2ParameterNames.CLIENT_ID) String clientId,
                          @RequestParam(OAuth2ParameterNames.SCOPE) String scope,
                          @RequestParam(OAuth2ParameterNames.STATE) String state,
                          @RequestParam(name = OAuth2ParameterNames.USER_CODE, required = false) String userCode) {
        StringBuilder url = new StringBuilder(CONSENT_PAGE);
        // 将授权参数逐项编码后转交确认页，避免参数值中的分隔符改变查询串。
        url.append("?client_id=").append(encode(clientId));
        url.append("&scope=").append(encode(scope));
        url.append("&state=").append(encode(state));
        // 确认页展示的用户名取自登录身份。
        url.append("&username=").append(encode(principal.getName()));
        if (userCode != null && !userCode.isEmpty()) {
            url.append("&user_code=").append(encode(userCode));
        }
        return "redirect:" + url;
    }

    /**
     * 查询已授权和待确认的权限范围。
     *
     * @param principalName 用于查询该客户端既有授权记录的用户名
     * @param clientId 授权请求携带的客户端标识 {@code client_id}
     * @param scope 本次请求的 OAuth2 授权范围，多个值以空格分隔
     */
    @Operation(summary = "查询已授权和待确认的权限范围")
    @GetMapping("/consent/details")
    @ResponseBody
    public ScopeList getConsentDetails(
            @RequestParam("principalName") String principalName,
            @RequestParam(OAuth2ParameterNames.CLIENT_ID) String clientId,
            @RequestParam(OAuth2ParameterNames.SCOPE) String scope) {

        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);

        // 请求携带的是 client_id，查询授权记录用的是注册表内部 ID 和用户名。
        OAuth2AuthorizationConsent currentAuthorizationConsent =
                this.authorizationConsentService.findById(registeredClient.getId(), principalName);

        Set<String> authorizedScopes = (currentAuthorizationConsent != null)
                ? currentAuthorizationConsent.getScopes()
                : Collections.emptySet();

        // 解析请求的 scopes
        Set<String> requestedScopes = new HashSet<>(List.of(StringUtils.delimitedListToStringArray(scope, " ")));

        // 只对本次请求的范围分组，历史已批准但本次未请求的范围不返回。
        Set<String> scopesToApprove = new HashSet<>();

        Set<String> previouslyApprovedScopes = new HashSet<>();

        for (String s : requestedScopes) {
            if (authorizedScopes.contains(s)) {
                previouslyApprovedScopes.add(s);
            } else {
                scopesToApprove.add(s);
            }
        }

        // 两组权限共用作用域目录，目录外的值由 PlatformScopes.describe 提供通用说明。
        List<OAuth2Scope> scopesToApproveList = scopesToApprove.stream()
                .map(this::toScopeDTO)
                .toList();

        List<OAuth2Scope> previouslyApprovedList = previouslyApprovedScopes.stream()
                .map(this::toScopeDTO)
                .toList();

        return new ScopeList(scopesToApproveList, previouslyApprovedList);
    }

    /**
     * unChoseScopeList 为本次待确认的范围，choseScopeList 为本次请求中此前已批准的范围。
     *
     * @param unChoseScopeList 未选的授权范围
     * @param choseScopeList 已选的授权范围
     */
    @Schema(description = "授权确认页面已选和未选的权限范围")
    public record ScopeList(
            @Schema(description = "未选的授权范围") List<OAuth2Scope> unChoseScopeList,
            @Schema(description = "已选的授权范围") List<OAuth2Scope> choseScopeList) {}


    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private OAuth2Scope toScopeDTO(String scope) {
        return PlatformScopes.describe(scope);
    }


}

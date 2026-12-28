package com.coding.auth.config;

import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformRoleMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用默认认证链和内存会话验证浏览器能在会话失效后重新打开登录页。 */
@SpringJUnitWebConfig(SessionCookieRegressionTest.Slice.class)
@TestPropertySource(properties = "spring.security.ignore-urls=/login.html,/user/login,/session/logout")
@MockitoBean(types = {PlatformUserMapper.class, PlatformRoleMapper.class, PasswordEncoder.class, LoginSuccessHandler.class})
class SessionCookieRegressionTest {

    @EnableWebMvc
    @EnableConfigurationProperties
    @Configuration(proxyBeanMethods = false)
    @Import(SecurityConfig.class)
    static class Slice implements WebMvcConfigurer {
        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }

        @Override
        public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
        }
    }

    @MockitoBean
    private SessionRegistry sessionRegistry;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private MockMvc mvc;

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) {
        // 让 Spring Session 在安全链之前解析 Cookie，仅用内存仓库替代 Redis。
        SessionRepositoryFilter<MapSession> sessionFilter = new SessionRepositoryFilter<>(new MapSessionRepository(sessions));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(sessionFilter, context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    /** 浏览器访问受保护地址时保存原请求，使用此时实际签发的会话 Cookie。 */
    private Cookie beginLogin(String contextPath) throws Exception {
        return mvc.perform(get(contextPath + "/session/keepalive").contextPath(contextPath).accept(MediaType.TEXT_HTML))
                .andExpect(redirectedUrl(contextPath + "/login.html"))
                .andExpect(cookie().path("SESSION", contextPath))
                .andReturn().getResponse().getCookie("SESSION");
    }

    @Test
    void loginPageKeepsTheSessionHoldingTheSavedRequest() throws Exception {
        Cookie issued = beginLogin("/auth");
        mvc.perform(get("/auth/login.html").contextPath("/auth").cookie(issued).accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(cookie().doesNotExist("SESSION"));
        assertThat(sessions).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/auth", "/test-auth"})
    void staleCookieDoesNotRedirectLoginPageBackToItselfRepeatedly(String contextPath) throws Exception {
        Cookie stale = beginLogin(contextPath);
        // 模拟服务端会话已过期，浏览器仍携带之前签发的 Cookie。
        sessions.clear();
        String login = contextPath + "/login.html";
        MockHttpServletResponse redirect = mvc.perform(get(login).contextPath(contextPath).cookie(stale)
                        .accept(MediaType.TEXT_HTML))
                .andExpect(redirectedUrl(login))
                .andReturn().getResponse();

        // 只有名称、路径都匹配的删除指令才会让浏览器在下一跳停止发送原 Cookie。
        boolean cleared = Arrays.stream(redirect.getCookies()).anyMatch(cookie -> cookie.getMaxAge() == 0
                && stale.getName().equals(cookie.getName()) && stale.getPath().equals(cookie.getPath()));
        MockHttpServletRequestBuilder follow = get(redirect.getRedirectedUrl()).contextPath(contextPath)
                .accept(MediaType.TEXT_HTML);
        if (!cleared) {
            follow.cookie(stale);
        }
        mvc.perform(follow).andExpect(status().isOk())
                .andExpect(content().string(containsString("action=\"user/login\"")));
        assertThat(redirect.getCookie("JSESSIONID")).isNull();
    }

    @Test
    void registryExpiredSessionClearsOnlyTheApplicationCookie() throws Exception {
        Cookie issued = beginLogin("/auth");
        // 会话仍在仓库中，由并发会话过滤器识别登记表上的过期标记。
        assertThat(sessions).hasSize(1);
        String id = sessions.keySet().iterator().next();
        SessionInformation expired = new SessionInformation("user", id, new Date());
        expired.expireNow();
        when(sessionRegistry.getSessionInformation(id)).thenReturn(expired);

        mvc.perform(get("/auth/login.html").contextPath("/auth").cookie(issued).accept(MediaType.TEXT_HTML))
                .andExpect(redirectedUrl("/auth/login.html"))
                .andExpect(cookie().doesNotExist("JSESSIONID"))
                .andExpect(cookie().path("SESSION", "/auth"))
                .andExpect(cookie().maxAge("SESSION", 0));
    }

    @Test
    void expiredKeepaliveStillReturnsJsonAndLogoutStillClearsTheCookie() throws Exception {
        Cookie stale = beginLogin("/auth");
        sessions.clear();
        mvc.perform(get("/auth/session/keepalive").contextPath("/auth").cookie(stale).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.USER_SESSION_EXPIRED.getCode()));
        mvc.perform(post("/auth/session/logout").contextPath("/auth").cookie(stale))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(EnumResponseType.SUCCESS.getCode()))
                .andExpect(cookie().path("SESSION", "/auth")).andExpect(cookie().maxAge("SESSION", 0));
    }
}

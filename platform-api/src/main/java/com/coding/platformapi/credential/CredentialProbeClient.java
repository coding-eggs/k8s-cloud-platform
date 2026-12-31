package com.coding.platformapi.credential;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.platformapi.outbound.OutboundProxy;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * 测试连接的**出站**那一半。规则全在 {@link CredentialProbe}（纯函数、可单测），
 * 本类只负责「发请求 + 把响应喂给规则」。
 *
 * <p>超时范式与 {@code PromDiscoveryClient} 一致（{@code SimpleClientHttpRequestFactory} 显式设置），
 * **绝不用默认的无限等待** —— 对端黑洞会把请求线程挂住（spec §5.5）。
 *
 * <p><b>重定向策略 {@code NEVER}</b>（spec §5.2）：跟随重定向会让「通不通」变成「对端愿不愿意带你跳」，
 * 而且 {@code Authorization} 头在重定向中的传递规则是 host / 跳转类型相关的 ——
 * 一旦被丢弃就是假阴性，现象是「地址明明对、凭据明明对，就是不通」，极难排查。
 * 因此 3xx 一律按状态码返回，由 {@link CredentialProbe} 转成「对端要求地址为 X」的可操作提示。
 *
 * <p>⚠️ 这条要求**必须由构造器里的 {@code followRedirects(NEVER)} 真正落实** ——
 * 早期版本用 {@code SimpleClientHttpRequestFactory}，而它基于 {@code HttpURLConnection}，
 * **没有任何关重定向的 API** 且默认跟随，于是「文档写 NEVER、代码在跟随」。
 * 现在改用 {@link JdkClientHttpRequestFactory} + 显式的 {@code HttpClient.Redirect.NEVER}。
 * {@code CredentialProbeClientTest} 里有一条打本地 {@code HttpServer} 的用例钉住它。
 */
@Slf4j
@Component
public class CredentialProbeClient {

    private static final int CONNECT_TIMEOUT_MS = 5_000;

    private static final int READ_TIMEOUT_MS = 10_000;

    private final RestClient restClient;

    /**
     * ⚠️ <b>必须标 {@code @Autowired}</b>：本类还有第二个（包级私有、给测试注入
     * {@code MockRestServiceServer} 用的）构造器。有多个构造器又没有无参构造器时，
     * Spring **不会**自己挑一个 —— 不标它就报 {@code No default constructor found}，启动直接失败。
     */
    @Autowired
    public CredentialProbeClient(OutboundProxy proxy) {
        // ⚠️ 重定向必须**真正**关掉 —— 这是 spec §5.2 的硬要求，而
        // SimpleClientHttpRequestFactory（HttpURLConnection）**根本没有**关重定向的 API，
        // 它的默认行为就是跟随。曾经因此出现过「javadoc 声称 NEVER、代码却在跟随」。
        // 跟随的代价：跳转后 Authorization 可能被丢弃 → 目标返 401 → 报「凭据不通过」（假阴性，
        // 正是本模块最要防的那类误判），且「把 Location 给用户一键回填」那条路径永不触发。
        // JDK HttpClient 默认就是 NEVER，这里显式写出来让它有据可查。
        HttpClient http = HttpClient.newBuilder()
                // 代理由 OutboundProxy 的白名单决定 —— 只有列进去的目标走代理
                // （Docker Hub / 外网 git host），内网 gitlab / Harbor 一律直连
                .proxy(proxy.selector())
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofMillis(READ_TIMEOUT_MS));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 测试用：注入一个绑定了 {@code MockRestServiceServer} 的 RestClient。
     * 默认构造器造的客户端不可注入，URL 拼接与 Basic 头就只能靠部署后手验。
     */
    CredentialProbeClient(RestClient restClient) {
        this.restClient = restClient;
    }

    /** 探测 Git 地址及所给凭据是否可用。 */
    public ProbeResult probeGit(String repoUrl, String username, String secret) {
        // 探测仓库的引用查询端点，按 Git 的响应正文和重定向地址判断结果。
        return probe(CredentialProbe.gitProbeUrl(repoUrl), username, secret, true);
    }

    /**
     * 探测 registry。**URL 由调用方（各档的 {@code probeSpec}）给** ——
     * 不同档的 API 站点不一样，{@code <endpoint>/v2/} 只对 Harbor 成立
     * （Docker Hub 的 API 站在 {@code hub.docker.com}，不是它的 endpoint {@code docker.io}）。
     */
    public ProbeResult probeRegistry(String url, String username, String secret) {
        return probeRegistry(url, username, secret, null);
    }

    /**
     * 按仓库适配器指定的地址探测连接。
     *
     * @param url 要访问的镜像仓库探测地址
     * @param username 仓库用户名，用户名和口令均为空白时按匿名连接判定响应
     * @param secret 仓库口令或令牌，使用 Basic 认证时与用户名一起编码
     * @param notFoundMessage 目标仓库返回 404 时的提示，传 {@code null} 使用通用提示
     */
    public ProbeResult probeRegistry(String url, String username, String secret, String notFoundMessage) {
        return probeRegistry(url, username, secret, notFoundMessage, null);
    }

    /**
     * 探测镜像仓库连接，允许适配器指定认证请求头。
     *
     * @param url 要访问的镜像仓库探测地址
     * @param username 仓库用户名，用户名和口令均为空白时按匿名连接判定响应
     * @param secret 仓库口令或令牌，使用 Basic 认证时与用户名一起编码
     * @param notFoundMessage 目标仓库返回 404 时的提示，传 {@code null} 使用通用提示
     * @param authorizationHeader 完整的 Authorization 请求头值，非空白时优先于 Basic 认证
     */
    public ProbeResult probeRegistry(String url, String username, String secret,
                                     String notFoundMessage, String authorizationHeader) {
        return probe(url, username, secret, false, notFoundMessage, authorizationHeader);
    }

    /** 发送凭据探测请求并整理结果。 */
    private ProbeResult probe(String url, String username, String secret, boolean git) {
        return probe(url, username, secret, git, null);
    }

    /** 发送凭据探测请求并整理结果。 */
    private ProbeResult probe(String url, String username, String secret, boolean git,
                              String notFoundMessage) {
        return probe(url, username, secret, git, notFoundMessage, null);
    }

    /** 发送凭据探测请求并整理结果。 */
    private ProbeResult probe(String url, String username, String secret, boolean git,
                              String notFoundMessage, String authorizationHeader) {
        try {
            boolean anonymous = !StringUtils.hasText(username) && !StringUtils.hasText(secret);
            RestClient.RequestHeadersSpec<?> spec = restClient.get().uri(URI.create(url));
            if (StringUtils.hasText(authorizationHeader)) {
                spec.header(HttpHeaders.AUTHORIZATION, authorizationHeader);
            } else if (!anonymous) {
                // ⚠️ 匿名时**根本不发这个头**。发一个 `Basic Og==`（只有冒号的空 Basic）
                // 会让有些对端判成「凭据错误」，于是匿名连接永远测不过，看起来却像地址不对。
                spec.header(HttpHeaders.AUTHORIZATION, basic(username, secret));
            }
            ProbeResult response = spec.exchange((request, res) -> {
                        String body = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
                        String location = res.getHeaders().getFirst(HttpHeaders.LOCATION);
                        int status = res.getStatusCode().value();
                        return git
                                ? CredentialProbe.classifyGit(status, body, location)
                                : CredentialProbe.classifyRegistry(status, anonymous,
                                        notFoundMessage == null
                                                ? "地址不对：该地址不是 registry（/v2/ 不存在）"
                                                : notFoundMessage);
                    });
            return response != null ? response : ProbeResult.fail("对端返回空响应");
        } catch (IllegalArgumentException e) {
            // URI.create 对「不是绝对地址 / 含非法字符」抛这个：那是**地址格式**问题，不是网络问题。
            // 报成「网络不可达（请确认平台服务器能出站访问该地址）」会把管理员引去查平台出站策略，
            // 而且那句话会被写进 last_verify_error 长期显示在列表里 —— 错误归因的伤害。
            log.warn("凭据测试地址格式非法", FailureDiagnostics.diagnostic(e));
            return ProbeResult.fail("地址格式不对：请填以 http:// 或 https:// 开头的完整地址");
        } catch (Exception e) {
            // 不可达是最需要提示到位的一类：平台服务器必须能出站访问该地址（spec §0.1 的环境提醒）
            log.warn("凭据测试连接失败", FailureDiagnostics.diagnostic(e));
            return ProbeResult.fail("网络不可达，请确认平台服务器能出站访问该地址");
        }
    }

    private static String basic(String username, String secret) {
        String raw = (username == null ? "" : username) + ":" + (secret == null ? "" : secret);
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
}

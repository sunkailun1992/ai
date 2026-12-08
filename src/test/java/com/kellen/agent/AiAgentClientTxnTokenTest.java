package com.kellen.agent;

import com.ai.support.AgentInstances;
import com.ai.support.AgentStub;
import com.ai.support.ResourceServerFixture;
import com.ai.support.TestIdentities;
import com.ai.support.UserContextTestModes;
import com.kellen.config.AiAgentClientProperties;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.oauth2.client.FleetOAuth2ClientAutoConfiguration;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenServiceClient;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenUnavailableException;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ai 调 ai-agent 带上本请求的事务令牌（第三期）：照旧用 RFC 8693 换来的 ai-agent 访问令牌（真实 OAuth2 客户端自动配置与 utils 的出站
 * 过滤器，Keycloak 令牌端点与 ai-agent 都是本机回环替身），另在 {@code Txn-Token} 头带事务令牌。令牌在 {@code boundedElastic} 线程上申请，
 * 不占订阅线程；{@code off}、会话拿不到令牌时不带这个头；申请失败时 strict 不调 ai-agent（也不去换访问令牌），permissive 记“本该拒绝”后
 * 不带头照调。订阅在测试线程上，与控制器在 servlet 请求线程上订阅一样：令牌交换的当前用户在建请求时从安全上下文记下。
 */
@SpringBootTest(classes = AiAgentClientTxnTokenTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.config.name=agent-txn-token-isolated", "spring.cloud.nacos.config.enabled=false",
                "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.import-check.enabled=false",
                "test.agent.txn-token.fixture=true", ResourceServerFixture.ISSUER,
                "spring.security.oauth2.client.registration.github-ai-agent.provider=keycloak",
                "spring.security.oauth2.client.registration.github-ai-agent.client-id=github-ai",
                "spring.security.oauth2.client.registration.github-ai-agent.client-secret=fixture-ai-secret",
                "spring.security.oauth2.client.registration.github-ai-agent.authorization-grant-type=urn:ietf:params:oauth:grant-type:token-exchange",
                "fleet.security.oauth2.token-exchange.github-ai-agent.audience=github-ai-agent"})
class AiAgentClientTxnTokenTest {

    private static final String TOKEN_PATH = "/realms/github-dev/protocol/openid-connect/token";

    private static final String USER = "u-txn";

    private static final String ACCESS_TOKEN = ResourceServerFixture.accessToken(USER);

    static final AgentStub AGENT = AgentStub.start();

    static final List<Map<String, String>> TOKEN_REQUESTS = new CopyOnWriteArrayList<>();

    static final AtomicInteger ISSUED = new AtomicInteger();

    static final HttpServer KEYCLOAK = keycloak();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Autowired
    FleetOAuth2Clients oauth2Clients;

    @Autowired
    OAuth2AuthorizedClientService authorizedClients;

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.client.provider.keycloak.token-uri",
                () -> "http://127.0.0.1:" + KEYCLOAK.getAddress().getPort() + TOKEN_PATH);
    }

    @AfterAll
    static void stop() {
        AGENT.close();
        KEYCLOAK.stop(0);
    }

    @BeforeEach
    void signIn() {
        AGENT.reset();
        TOKEN_REQUESTS.clear();
        authorizedClients.removeAuthorizedClient(AiAgentClient.AGENT_REGISTRATION, USER);
        Metrics.globalRegistry.add(registry);
        Instant now = Instant.now();
        Jwt jwt = Jwt.withTokenValue(ACCESS_TOKEN).header("alg", "RS256").claim("user_id", USER)
                .issuedAt(now).expiresAt(now.plusSeconds(300)).build();
        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt,
                SecurityContextResult.ok(TestIdentities.user(USER, "t1", null)), List.of(), USER));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void agentCallCarriesTheTxnTokenHeaderBesidesTheExchangedAccessToken() {
        TxnTokenSession session = session(request -> "synthetic-txn-token-1");

        assertThat(stream(client("strict"), session)).containsExactly("synthetic-answer");

        assertThat(TOKEN_REQUESTS).singleElement().satisfies(request -> assertThat(request)
                .containsEntry("subject_token", ACCESS_TOKEN).containsEntry("audience", "github-ai-agent"));
        assertThat(AGENT.received()).singleElement().satisfies(call -> {
            assertThat(call.headers()).containsEntry("txn-token", "synthetic-txn-token-1");
            assertThat(call.headers()).containsEntry("authorization", "Bearer exchanged-" + ISSUED.get());
            assertThat(call.body()).doesNotContain("synthetic-txn-token-1", ACCESS_TOKEN);
        });
        assertThat(decisions()).isZero();
    }

    @Test
    void tokenIsAcquiredOffTheEventLoop() {
        AtomicReference<String> acquiredOn = new AtomicReference<>();
        TxnTokenSession session = session(request -> {
            acquiredOn.set(Thread.currentThread().getName());
            return "synthetic-txn-token-2";
        });

        assertThat(stream(client("strict"), session)).containsExactly("synthetic-answer");

        assertThat(acquiredOn.get()).startsWith("boundedElastic");
        assertThat(AGENT.received()).singleElement().satisfies(call ->
                assertThat(call.headers()).containsEntry("txn-token", "synthetic-txn-token-2"));
    }

    @Test
    void offModeSendsNoTxnTokenHeader() {
        TxnTokenSession session = session(request -> "synthetic-txn-token-3");

        assertThat(stream(client("off"), session)).containsExactly("synthetic-answer");

        assertThat(AGENT.received()).singleElement().satisfies(call -> {
            assertThat(call.headers()).doesNotContainKey("txn-token");
            assertThat(call.headers().get("authorization")).startsWith("Bearer exchanged-");
        });
        assertThat(session.acquired()).isFalse();
    }

    @Test
    void unavailableSessionSendsNoTxnTokenHeader() {
        assertThat(stream(client("strict"), TxnTokenSession.unavailable())).containsExactly("synthetic-answer");

        assertThat(AGENT.received()).singleElement().satisfies(call -> assertThat(call.headers()).doesNotContainKey("txn-token"));
        assertThat(decisions()).isZero();
    }

    @Test
    void strictAcquisitionFailureNeverCallsTheAgent() {
        TxnTokenSession session = session(request -> {
            throw new TxnTokenUnavailableException("synthetic outage");
        });

        assertThatThrownBy(() -> stream(client("strict"), session)).isInstanceOf(TxnTokenUnavailableException.class);

        assertThat(AGENT.received()).isEmpty();
        assertThat(TOKEN_REQUESTS).isEmpty();
        assertThat(decisions("rejected", "acquisition_failed")).isEqualTo(1);
    }

    @Test
    void permissiveAcquisitionFailureStillCallsTheAgentWithoutTheHeader() {
        TxnTokenSession session = session(request -> {
            throw new TxnTokenDeniedException("invalid_request", "synthetic denial");
        });

        assertThat(stream(client("permissive"), session)).containsExactly("synthetic-answer");

        assertThat(AGENT.received()).singleElement().satisfies(call -> {
            assertThat(call.headers()).doesNotContainKey("txn-token");
            assertThat(call.headers().get("authorization")).startsWith("Bearer exchanged-");
        });
        assertThat(decisions("would_reject", "acquisition_failed")).isEqualTo(1);
    }

    private AiAgentClient client(String mode) {
        AiModelSelectionService selection = mock(AiModelSelectionService.class);
        when(selection.currentProvider()).thenReturn("qwen");
        return new AiAgentClient(new AiAgentClientProperties(Duration.ofSeconds(5), "qwen"), selection, oauth2Clients,
                AgentInstances.of("ai-agent", AGENT.baseUrl()).internalHttp(null), UserContextTestModes.of(mode));
    }

    private static List<String> stream(AiAgentClient client, TxnTokenSession session) {
        return client.patientAnalysisStream("c1", "qwen", "system", "synthetic-input", "", "", "", List.of(), "ai",
                USER, "t1", "t1", "p1", session).collectList().block(Duration.ofSeconds(10));
    }

    private static TxnTokenSession session(TxnTokenServiceClient client) {
        return TxnTokenSession.acquiring(new TxnTokenRequest(ACCESS_TOKEN, "t1", null, "https", null), client);
    }

    /** 判定计数：同名计数器可能有多个（组合注册表的子计数器），按标签求和。 */
    private double decisions(String result, String reason) {
        return registry.find("fleet.user.context.decisions").tag("link", "http").tag("side", "consumer").tag("service", "-")
                .tag("result", result).tag("reason", reason).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double decisions() {
        return registry.find("fleet.user.context.decisions").counters().stream().mapToDouble(Counter::count).sum();
    }

    private static HttpServer keycloak() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext(TOKEN_PATH, exchange -> {
                TOKEN_REQUESTS.add(form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] bytes = ("{\"access_token\":\"exchanged-" + ISSUED.incrementAndGet()
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"issued_token_type\":\"urn:ietf:params:oauth:token-type:access_token\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(bytes);
                }
            });
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> form(String body) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            if (!pair.isEmpty()) {
                String[] parts = pair.split("=", 2);
                values.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                        parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
            }
        }
        return values;
    }

    /**
     * 测试上下文：与 {@code AiAgentClientTokenExchangeTest} 同一套 OAuth2 客户端自动配置；Agent 客户端按各用例的模式现建。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "test.agent.txn-token.fixture", havingValue = "true")
    @Import(ResourceServerFixture.class)
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class, JacksonAutoConfiguration.class,
            PropertyPlaceholderAutoConfiguration.class, ConfigurationPropertiesAutoConfiguration.class,
            OAuth2ClientAutoConfiguration.class, OAuth2ClientWebSecurityAutoConfiguration.class, FleetOAuth2ClientAutoConfiguration.class})
    static class Config {
    }
}

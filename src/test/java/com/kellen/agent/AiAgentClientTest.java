package com.kellen.agent;

import com.ai.support.AgentInstances;
import com.ai.support.AgentStub;
import com.kellen.config.AiAgentClientProperties;
import com.kellen.http.internal.CallRejectedIOException;
import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryTestPolicies;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ai 直连 ai-agent（服务身份第二期）：经内部 HTTP 客户端在服务发现里找 ai-agent，不再读 AgentCard 地址、也不再绕回网关；
 * 灰度请求的流式分析与模型查询，在 ai-agent 有灰度实例时都只到 {@code ai-agent-canary-<标签>}，选不到就失败、不回落正常实例；没有灰度实例时去
 * 正常实例。两种都带一张现签给 ai-agent 的凭据。
 */
class AiAgentClientTest {

    private final AgentStub stable = AgentStub.start();

    private final AgentStub canary = AgentStub.start();

    @AfterEach
    void stop() {
        stable.close();
        canary.close();
        CanaryContext.clear();
    }

    @Test
    void streamGoesToTheDiscoveredAgentWithAnExchangedToken() {
        AiAgentClient client = client(AgentInstances.of("ai-agent", stable.baseUrl()));

        assertThat(stream(client)).containsExactly("synthetic-answer");

        assertThat(stable.received()).singleElement().satisfies(call -> {
            assertThat(call.method()).isEqualTo("POST");
            assertThat(call.path()).isEqualTo(AgentStub.STREAM_PATH);
            assertThat(call.headers().get("authorization")).isEqualTo("Bearer exchanged-fixture");
            assertThat(call.headers()).doesNotContainKey("x-traffic-canary-grant");
        });
    }

    @Test
    void canaryStreamAndModelBothGoToTheCanaryAgent() {
        AiAgentClient client = canaryClient(AgentInstances.of("ai-agent", stable.baseUrl())
                .with("ai-agent-canary-gray", canary.baseUrl()), "ai-agent");
        CanaryContext.set(CanaryTestPolicies.MARKED);

        assertThat(stream(client)).containsExactly("synthetic-answer");
        assertThat(client.model("qwen").model()).isEqualTo("synthetic-model");

        assertThat(canary.received()).hasSize(2).allSatisfy(AiAgentClientTest::assertGrantForTheAgent);
        assertThat(canary.received()).extracting(AgentStub.Received::method).containsExactlyInAnyOrder("POST", "GET");
        assertThat(stable.received()).isEmpty();
    }

    @Test
    void missingCanaryAgentFailsInsteadOfUsingStable() {
        AiAgentClient client = canaryClient(AgentInstances.of("ai-agent", stable.baseUrl()), "ai-agent");
        CanaryContext.set(CanaryTestPolicies.MARKED);

        assertThatThrownBy(() -> stream(client));
        assertThatThrownBy(() -> client.model("qwen"));
        assertThat(stable.received()).isEmpty();
    }

    /** 标记照带：ai-agent 再往下调有灰度实例的服务（如 ai-memory）时还认得出这是灰度请求。 */
    @Test
    void canaryRequestsUseTheNormalAgentWhenItHasNoCanaryInstance() {
        AiAgentClient client = canaryClient(AgentInstances.of("ai-agent", stable.baseUrl()), "ai-memory");
        CanaryContext.set(CanaryTestPolicies.MARKED);

        assertThat(stream(client)).containsExactly("synthetic-answer");

        assertThat(stable.received()).singleElement().satisfies(AiAgentClientTest::assertGrantForTheAgent);
    }

    /**
     * 查模型名不再另包限时，只靠内部 HTTP 等响应头的时限（服务间熔断设计稿“内部 HTTP”）：卡住的 ai-agent 每次都计入熔断，
     * 卡住 5 次后熔断打开，第 6 次不发出去、立刻失败。等响应头调成 200 毫秒，熔断按设计稿缺省（最近 10 次里至少 5 次、失败过半就打开）。
     */
    @Test
    void theModelLookupIsCountedByTheBreaker() {
        AgentInstances instances = AgentInstances.of("ai-agent", stable.baseUrl());
        // JVM 里第一个 Netty 请求要几百毫秒（加载类、起事件循环），会吃掉调短的 200 毫秒：先用缺省超时的客户端正常查一次。
        assertThat(client(instances).model("qwen").model()).isEqualTo("synthetic-model");
        stable.reset();
        stable.stall();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FleetResilience resilience = new FleetResilience(new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 32, Map.of()), meters);
        try (FleetInternalHttp http = instances.internalHttp(resilience,
                AgentInstances.timeouts(Duration.ofMillis(200), Duration.ofSeconds(45)))) {
            AiAgentClient client = client(http);
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> client.model("qwen")).isInstanceOf(WebClientRequestException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
            }
            awaitUntil(() -> stable.received().size() == 5);

            assertThatThrownBy(() -> client.model("qwen")).isInstanceOf(WebClientRequestException.class)
                    .hasCauseInstanceOf(CallRejectedIOException.class);
            assertThat(stable.received()).as("第 6 次没有发到 ai-agent").hasSize(5);
            Counter rejected = meters.find("fleet.resilience.rejections")
                    .tags("target", "ai-agent", "lane", "stable", "reason", "breaker").counter();
            assertThat(rejected).isNotNull();
            assertThat(rejected.count()).isEqualTo(1);
        } finally {
            // 换成 off 会停用熔断器，打开状态的定时转换不会留到后面的用例里。
            resilience.apply(ResilienceSettings.DISABLED);
        }
    }

    @Test
    void noGatewayUrlIsConfiguredAnyMore() throws IOException {
        assertThat(Arrays.stream(AiAgentClientProperties.class.getRecordComponents()).map(RecordComponent::getName))
                .containsExactly("defaultProvider");
        try (InputStream bootstrap = getClass().getResourceAsStream("/application-prod.yml")) {
            assertThat(new String(bootstrap.readAllBytes(), StandardCharsets.UTF_8))
                    .doesNotContain("gateway-base-url", "LOCAL_CANARY_GATEWAY_BASE_URL", "agent-client");
        }
    }

    private static List<String> stream(AiAgentClient client) {
        return client.patientAnalysisStream("c1", "qwen", "system", "hello", "", "", "", List.of(), "caller",
                "u1", "t1", "t1", "p1", com.kellen.security.txn.TxnTokenSession.unavailable()).collectList()
                .block(Duration.ofSeconds(10));
    }

    private static AiAgentClient client(AgentInstances instances) {
        return client(instances.internalHttp());
    }

    /** ai 自己是正常实例；{@code canaryServices} 是登记了灰度实例的服务。 */
    private static AiAgentClient canaryClient(AgentInstances instances, String... canaryServices) {
        return client(instances.internalHttp(CanaryTestPolicies.stable("ai", canaryServices)));
    }

    private static void assertGrantForTheAgent(AgentStub.Received call) {
        CanaryGrant grant = CanaryGrant.verify(call.headers().get("x-traffic-canary-grant"), CanaryTestPolicies.KEY, Instant.now());
        assertThat(grant).isNotNull();
        assertThat(grant.service()).isEqualTo("ai-agent");
        assertThat(grant.tag()).isEqualTo("gray");
    }

    private static AiAgentClient client(FleetInternalHttp internalHttp) {
        FleetOAuth2Clients oauth2 = mock(FleetOAuth2Clients.class);
        when(oauth2.webClientConfiguration(AiAgentClient.AGENT_REGISTRATION)).thenReturn(builder -> builder.filter((request, next) ->
                next.exchange(ClientRequest.from(request).header("Authorization", "Bearer exchanged-fixture").build())));
        AiModelSelectionService selection = mock(AiModelSelectionService.class);
        when(selection.currentProvider()).thenReturn("qwen");
        return new AiAgentClient(selection, oauth2, internalHttp, com.ai.support.UserContextTestModes.of("off"));
    }

    /** 有总时限的条件等待：每 10 毫秒看一次，最多 5 秒。 */
    private static void awaitUntil(BooleanSupplier condition) {
        long started = System.nanoTime();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - started).as("5 秒内没有等到条件成立").isLessThan(TimeUnit.SECONDS.toNanos(5));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }
}

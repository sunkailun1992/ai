package com.kellen.agent;

import com.ai.support.AgentInstances;
import com.ai.support.AgentStub;
import com.kellen.config.AiAgentClientProperties;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.ClientRequest;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ai 直连 ai-agent（服务身份第二期）：经内部 HTTP 客户端在服务发现里找 ai-agent，不再读 AgentCard 地址、也不再绕回网关；
 * 带灰度授权时流式分析与模型查询都只到 {@code ai-agent-canary-<标签>}，授权按 ai-agent 重签，选不到灰度实例就失败、不回落稳定实例。
 */
class AiAgentClientTest {

    private static final String KEY = randomKey();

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
        AiAgentClient client = client(AgentInstances.of("ai-agent", stable.baseUrl())
                .with("ai-agent-canary-kellen-local", canary.baseUrl()));
        CanaryContext.set(snapshot("ai", "kellen-local"));

        assertThat(stream(client)).containsExactly("synthetic-answer");
        assertThat(client.model("qwen").model()).isEqualTo("synthetic-model");

        assertThat(canary.received()).hasSize(2).allSatisfy(call -> {
            CanaryGrant grant = CanaryGrant.verify(call.headers().get("x-traffic-canary-grant"), KEY, Instant.now());
            assertThat(grant).isNotNull();
            assertThat(grant.service()).isEqualTo("ai-agent");
            assertThat(grant.tag()).isEqualTo("kellen-local");
        });
        assertThat(canary.received()).extracting(AgentStub.Received::method).containsExactlyInAnyOrder("POST", "GET");
        assertThat(stable.received()).isEmpty();
    }

    @Test
    void missingCanaryAgentFailsInsteadOfUsingStable() {
        AiAgentClient client = client(AgentInstances.of("ai-agent", stable.baseUrl()));
        CanaryContext.set(snapshot("ai", "kellen-local"));

        assertThatThrownBy(() -> stream(client));
        assertThatThrownBy(() -> client.model("qwen"));
        assertThat(stable.received()).isEmpty();
    }

    @Test
    void noGatewayUrlIsConfiguredAnyMore() throws IOException {
        assertThat(Arrays.stream(AiAgentClientProperties.class.getRecordComponents()).map(RecordComponent::getName))
                .containsExactly("timeout", "defaultProvider");
        try (InputStream dev = getClass().getResourceAsStream("/application-dev.yml")) {
            assertThat(new String(dev.readAllBytes(), StandardCharsets.UTF_8))
                    .doesNotContain("gateway-base-url", "LOCAL_CANARY_GATEWAY_BASE_URL", "agent-client");
        }
    }

    private static List<String> stream(AiAgentClient client) {
        return client.patientAnalysisStream("c1", "qwen", "system", "hello", "", "", "", List.of(), "caller",
                "u1", "t1", "t1", "p1", com.kellen.security.txn.TxnTokenSession.unavailable()).collectList()
                .block(Duration.ofSeconds(10));
    }

    private static AiAgentClient client(AgentInstances instances) {
        FleetOAuth2Clients oauth2 = mock(FleetOAuth2Clients.class);
        when(oauth2.webClientConfiguration(AiAgentClient.AGENT_REGISTRATION)).thenReturn(builder -> builder.filter((request, next) ->
                next.exchange(ClientRequest.from(request).header("Authorization", "Bearer exchanged-fixture").build())));
        AiModelSelectionService selection = mock(AiModelSelectionService.class);
        when(selection.currentProvider()).thenReturn("qwen");
        return new AiAgentClient(new AiAgentClientProperties(Duration.ofSeconds(5), "qwen"), selection, oauth2,
                instances.internalHttp(KEY), com.ai.support.UserContextTestModes.of("off"));
    }

    private static CanaryContext.Snapshot snapshot(String service, String tag) {
        String token = CanaryGrant.issue(service, tag, Instant.now().plusSeconds(30), KEY);
        return new CanaryContext.Snapshot(CanaryGrant.verify(token, KEY, Instant.now()), token);
    }

    private static String randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}

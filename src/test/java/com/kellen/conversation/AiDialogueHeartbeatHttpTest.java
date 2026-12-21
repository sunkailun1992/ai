package com.kellen.conversation;

import com.ai.support.AgentInstances;
import com.ai.support.AgentTokenFixture;
import com.ai.support.FixtureUsers;
import com.ai.support.ResourceServerFixture;
import com.ai.support.UserContextTestModes;
import com.kellen.agent.AiAgentClient;
import com.kellen.agent.AiModelSelectionService;
import com.kellen.audit.ChatAuditService;
import com.kellen.auth.AiRequestIdentityResolver;
import com.kellen.file.MediaInputValidator;
import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.http.internal.FleetInternalHttpProperties;
import com.kellen.memory.DbChatMemoryService;
import com.kellen.memory.PatientMemoryService;
import com.kellen.observability.AiModelCallObserver;
import com.kellen.prompt.AiRolePromptService;
import com.kellen.rag.RagRetrievalClient;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.ResilienceMode;
import com.kellen.resilience.ResilienceSettings;
import com.kellen.resilience.ResilienceSettings.Limits;
import com.kellen.resilience.ResilienceSettings.WindowType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对话的心跳与时限（服务间熔断设计稿“流式对话”）：真实的 HTTP、控制器、编排与 ai-agent 客户端，ai-agent 是本机回环上的替身，
 * 取知识库、记忆、审计、附件校验用替身。
 *
 * <p>用例要的超时不同（缺省；正文间隔调成 300 毫秒；等响应头调成 200 毫秒、熔断打开），所以每个用例自己起一个最小的 Web 应用，
 * 不共用上下文。内部 HTTP 客户端的连接池与熔断也是每个用例自己的，随应用关掉；Reactor Netty 的全局事件循环只影响第一次请求快慢，
 * 调短了超时的用例先正常对话一次把它热起来，再让熔断从头统计。ai-agent 替身每个用例一个、随机端口、响应带 {@code Connection: close}，
 * 卡住的请求在用例结束时放开。</p>
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class AiDialogueHeartbeatHttpTest {

    private static final String HEARTBEAT = ":keep-alive";

    private static final String MODEL_FAILURE = "data:[模型调用失败]";

    private static final FleetInternalHttpProperties DEFAULT_TIMEOUTS =
            AgentInstances.timeouts(Duration.ofSeconds(8), Duration.ofSeconds(45));

    private static final Duration CLIENT_WAIT = Duration.ofSeconds(10); // 客户端等一次对话的总时限。

    private static final Duration FROZEN_CLIENT_WAIT = Duration.ofSeconds(4); // ai-agent 卡住时客户端最多等多久：远长于调成的 200 毫秒，短于缺省的 8 秒。

    private final ExecutorService agentThreads = Executors.newCachedThreadPool();

    private final CountDownLatch released = new CountDownLatch(1);

    private final RagRetrievalClient rag = mock(RagRetrievalClient.class);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpServer agent;

    private FleetResilience resilience = FleetResilience.disabled();

    private ConfigurableApplicationContext ai;

    private int port;

    @AfterEach
    void stop() {
        released.countDown();
        // 换成 off 会停用熔断器，打开状态的定时转换不会留到后面的用例里。
        resilience.apply(ResilienceSettings.DISABLED);
        if (ai != null) {
            ai.close();
        }
        if (agent != null) {
            agent.stop(0);
        }
        agentThreads.shutdownNow();
        http.shutdownNow();
    }

    /**
     * 准备工作（校验附件、取知识库）留在接口线程上做完才发第一行：取知识库的替身没返回前，连响应头都没有；返回后先发心跳，再发正文。
     * ai-agent 替身等客户端读到心跳才发正文（最多等 5 秒），先后由次序决定，不靠时机。
     */
    @Test
    void beatsStartAfterThePreparation() throws Exception {
        CountDownLatch ragEntered = new CountDownLatch(1);
        CountDownLatch ragReturns = new CountDownLatch(1);
        CountDownLatch beatSeen = new CountDownLatch(1);
        when(rag.retrieveContext(any(), any())).thenAnswer(invocation -> {
            ragEntered.countDown();
            ragReturns.await(5, TimeUnit.SECONDS);
            return "";
        });
        startAgent(exchange -> {
            sseHeaders(exchange);
            try (OutputStream body = exchange.getResponseBody()) {
                beatSeen.await(5, TimeUnit.SECONDS);
                body.write("data:synthetic-answer\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        startAi(DEFAULT_TIMEOUTS);

        CompletableFuture<HttpResponse<Stream<String>>> response = http.sendAsync(chatRequest(), HttpResponse.BodyHandlers.ofLines());
        assertThat(ragEntered.await(5, TimeUnit.SECONDS)).as("取知识库的替身应被调用").isTrue();
        assertThatThrownBy(() -> response.get(300, TimeUnit.MILLISECONDS)).as("取知识库没返回前不该有任何输出")
                .isInstanceOf(TimeoutException.class);

        ragReturns.countDown();
        List<String> lines = new ArrayList<>();
        try (Stream<String> body = response.get(10, TimeUnit.SECONDS).body()) {
            Iterator<String> iterator = body.iterator();
            while (iterator.hasNext()) {
                String line = iterator.next();
                if (line.isBlank()) {
                    continue;
                }
                lines.add(line);
                if (line.equals(HEARTBEAT)) {
                    beatSeen.countDown();
                }
            }
        }

        assertThat(lines).first().isEqualTo(HEARTBEAT);
        assertThat(lines).containsSubsequence(HEARTBEAT, "data:synthetic-answer");
        assertThat(lines).noneMatch(line -> line.startsWith("event:error"));
    }

    /**
     * ai-agent 发两段后停住，正文间隔调成 300 毫秒：对话以现有的出错提示正常结束（客户端读完整个响应，不是断线），记失败审计，
     * 不记成功、不写助手记忆。
     */
    @Test
    void aSilentAgentEndsTheDialogueWithAMessage() throws Exception {
        when(rag.retrieveContext(any(), any())).thenReturn("");
        startAgent(exchange -> {
            sseHeaders(exchange);
            OutputStream body = exchange.getResponseBody();
            body.write("data:synthetic-one\n\ndata:synthetic-two\n\n".getBytes(StandardCharsets.UTF_8));
            body.flush();
            awaitRelease();
            exchange.close();
        });
        startAi(AgentInstances.timeouts(Duration.ofSeconds(8), Duration.ofMillis(300)));

        HttpResponse<String> response = http.send(chatRequest(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsSubsequence("data:synthetic-one", "data:synthetic-two", "event:error", MODEL_FAILURE);
        ChatAuditService audit = ai.getBean(ChatAuditService.class);
        verify(audit).recordFailure(any(), any(), any(), any(), any(), any(), any(), any());
        verify(audit, never()).recordSuccess(any(), any(), any(), any(), any(), any(), any(), any());
        verify(ai.getBean(DbChatMemoryService.class), never()).addMessage(any(), eq("assistant"), any());
    }

    /**
     * ai-agent 不回响应头，等响应头调成 200 毫秒：每次都以出错提示结束，客户端每次最多等 4 秒（有总时限的等待，不量耗时；
     * 用的若不是调成的 200 毫秒而是缺省的 8 秒，客户端先超时，用例失败）。连着 5 次以后熔断打开，第 6 次不发到 ai-agent，直接给出提示。
     */
    @Test
    void aFrozenAgentIsReportedQuickly() throws Exception {
        when(rag.retrieveContext(any(), any())).thenReturn("");
        AtomicBoolean frozen = new AtomicBoolean();
        AtomicInteger frozenRequests = new AtomicInteger();
        startAgent(exchange -> {
            if (frozen.get()) {
                frozenRequests.incrementAndGet();
                awaitRelease();
                exchange.close();
                return;
            }
            sseHeaders(exchange);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write("data:synthetic-answer\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        resilience = new FleetResilience(enforce(), meters);
        startAi(AgentInstances.timeouts(Duration.ofMillis(200), Duration.ofSeconds(45)));
        // 第一次请求要几百毫秒（加载类、起 Netty 事件循环），会吃掉调短的 200 毫秒：先正常对话一次，结果不论，再让熔断从头统计。
        http.send(chatRequest(), HttpResponse.BodyHandlers.ofString());
        resilience.apply(ResilienceSettings.DISABLED);
        resilience.apply(enforce());
        frozen.set(true);

        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> response = http.send(chatRequest(FROZEN_CLIENT_WAIT), HttpResponse.BodyHandlers.ofString());
            assertThat(response.body()).as("第 %d 次", i).contains("event:error", MODEL_FAILURE);
        }
        awaitUntil(() -> frozenRequests.get() == 5);

        HttpResponse<String> rejected = http.send(chatRequest(FROZEN_CLIENT_WAIT), HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.body()).contains("event:error", MODEL_FAILURE);
        assertThat(frozenRequests.get()).as("第 6 次没有发到 ai-agent").isEqualTo(5);
        Counter rejections = meters.find("fleet.resilience.rejections")
                .tags("target", "ai-agent", "lane", "stable", "reason", "breaker").counter();
        assertThat(rejections).isNotNull();
        assertThat(rejections.count()).isEqualTo(1);
    }

    /**
     * 安全头在接口方法运行之前就写好（utils 2.5.1 的 {@code FleetSecurityHeadersAutoConfiguration}，测试夹具也装上）：
     * 取知识库的替身在接口线程上看响应，{@code X-Content-Type-Options} 已经在了。晚写时接口线程要等过滤器链返回才补写，
     * 那时推送心跳的线程可能正在提交响应，两个线程同时改不加锁的响应头，会截断响应或丢掉安全头。
     */
    @Test
    void securityHeadersAreWrittenBeforeTheStreamStarts() throws Exception {
        AtomicReference<String> seenDuringPreparation = new AtomicReference<>("取知识库的替身没被调用");
        when(rag.retrieveContext(any(), any())).thenAnswer(invocation -> {
            HttpServletResponse current = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                    ? attributes.getResponse() : null;
            seenDuringPreparation.set(current == null ? "接口线程上没有响应"
                    : current.containsHeader("X-Content-Type-Options") ? "安全头已写" : "安全头还没写");
            return "";
        });
        startAgent(exchange -> {
            sseHeaders(exchange);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write("data:synthetic-answer\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        startAi(DEFAULT_TIMEOUTS);

        HttpResponse<String> response = http.send(chatRequest(), HttpResponse.BodyHandlers.ofString());

        assertThat(seenDuringPreparation.get()).isEqualTo("安全头已写");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(response.body()).contains("data:synthetic-answer");
    }

    /** 熔断按设计稿缺省：最近 10 次里至少 5 次、失败过半就打开，打开 10 秒。 */
    private static ResilienceSettings enforce() {
        return new ResilienceSettings(ResilienceMode.ENFORCE,
                new Limits(WindowType.COUNT, 10, 5, 50f, Duration.ofSeconds(10), 50), 32, Map.of());
    }

    private void startAgent(HttpHandler handler) throws IOException {
        agent = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        agent.setExecutor(agentThreads);
        agent.createContext("/api/agents/patient-analysis/stream", handler);
        agent.start();
    }

    private void startAi(FleetInternalHttpProperties timeouts) {
        Fixture fixture = new Fixture("http://127.0.0.1:" + agent.getAddress().getPort(), timeouts, resilience, rag);
        ai = new SpringApplicationBuilder(Beans.class).web(WebApplicationType.SERVLET).bannerMode(Banner.Mode.OFF)
                .properties("server.port=0", "server.address=127.0.0.1", "spring.config.name=dialogue-heartbeat-isolated",
                        "spring.cloud.nacos.config.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
                        "spring.cloud.nacos.config.import-check.enabled=false", "test.dialogue.heartbeat.fixture=true",
                        ResourceServerFixture.ISSUER)
                .initializers(context -> context.getBeanFactory().registerSingleton("heartbeatFixture", fixture))
                .run();
        ai.getBean(FixtureUsers.class).put("synthetic-user", "synthetic-tenant", null);
        port = ((WebServerApplicationContext) ai).getWebServer().getPort();
    }

    private HttpRequest chatRequest() {
        return chatRequest(CLIENT_WAIT);
    }

    /** 对话请求；客户端最多等 {@code wait}，到时没收完就抛超时。 */
    private HttpRequest chatRequest(Duration wait) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ai/chat"))
                .timeout(wait).header("Content-Type", "application/json")
                .header("Accept", "text/event-stream").header("Authorization", ResourceServerFixture.bearer("synthetic-user"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"conversationId\":\"fixture\",\"message\":\"synthetic-input\"}"))
                .build();
    }

    /** typed-sse-v1 的响应头，正文长度不定（分块）；不复用连接。 */
    private static void sseHeaders(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("X-AI-Stream-Protocol", "typed-sse-v1");
        exchange.getResponseHeaders().set("Connection", "close");
        exchange.sendResponseHeaders(200, 0);
    }

    /** 替身里卡住，直到用例结束。 */
    private void awaitRelease() {
        try {
            released.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 有总时限的条件等待：每 10 毫秒看一次，最多 5 秒。 */
    private static void awaitUntil(BooleanSupplier condition) {
        long started = System.nanoTime();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - started).as("5 秒内没有等到条件成立").isLessThan(TimeUnit.SECONDS.toNanos(5));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    /**
     * 每个用例给应用的东西：ai-agent 替身地址、内部 HTTP 的超时、熔断、取知识库的替身。
     *
     * @param agentUrl   ai-agent 替身的根地址
     * @param timeouts   内部 HTTP 的超时与连接池
     * @param resilience 熔断
     * @param rag        取知识库的替身
     */
    record Fixture(String agentUrl, FleetInternalHttpProperties timeouts, FleetResilience resilience, RagRetrievalClient rag) {
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "test.dialogue.heartbeat.fixture", havingValue = "true")
    @Import({ResourceServerFixture.class, AiRequestIdentityResolver.class})
    @ImportAutoConfiguration({TomcatServletWebServerAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class})
    static class Beans {

        @Bean
        SimpleMeterRegistry metrics() {
            return new SimpleMeterRegistry();
        }

        @Bean
        DbChatMemoryService memory() {
            DbChatMemoryService memory = mock(DbChatMemoryService.class);
            when(memory.shortMemoryContext(any())).thenReturn("");
            return memory;
        }

        @Bean
        ChatAuditService audit() {
            return mock(ChatAuditService.class);
        }

        @Bean(destroyMethod = "close")
        FleetInternalHttp agentHttp(Fixture fixture) {
            return AgentInstances.of("ai-agent", fixture.agentUrl()).internalHttp(null, fixture.resilience(), fixture.timeouts());
        }

        @Bean
        AiAgentClient client(FleetInternalHttp agentHttp) {
            return new AiAgentClient(mock(AiModelSelectionService.class), AgentTokenFixture.fixedToken("fixture-agent-token"),
                    agentHttp, UserContextTestModes.of("off"));
        }

        @Bean
        AiDialogueService dialogue(Fixture fixture, DbChatMemoryService memory, ChatAuditService audit, AiAgentClient client,
                                   SimpleMeterRegistry metrics) {
            PatientMemoryService patient = mock(PatientMemoryService.class);
            when(patient.patientContext(any(), any())).thenReturn("");
            MediaInputValidator media = mock(MediaInputValidator.class);
            when(media.validateUrlMedia(any())).thenReturn(List.of());
            when(media.summarize(any())).thenReturn("");
            AiRolePromptService prompt = mock(AiRolePromptService.class);
            when(prompt.resolve(any(), any())).thenReturn(
                    new AiRolePromptService.ResolvedPrompt("patient-analysis", "fixture", "synthetic"));
            return new AiDialogueService(memory, media, audit, prompt, patient, new AiModelCallObserver(metrics), client, fixture.rag());
        }

        @Bean
        AiDialogueController controller(AiDialogueService dialogue, AiRequestIdentityResolver identities) {
            return new AiDialogueController(dialogue, identities);
        }
    }
}

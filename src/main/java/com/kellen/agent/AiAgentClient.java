package com.kellen.agent;

import com.kellen.http.internal.FleetInternalHttp;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.oauth2.client.FleetOAuth2Clients;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.security.txn.TxnTokenUnavailableException;
import com.kellen.security.txn.TxnTokens;
import com.kellen.security.txn.UserContextDecisions;
import com.kellen.security.txn.UserContextModes;
import com.kellen.traffic.CanaryContext;
import com.kellen.file.MediaInput;

import org.springframework.http.MediaType;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * 主 AI 服务调用独立 Agent 执行服务的 HTTP 客户端。
 *
 * <p>经 utils 的内部 HTTP 客户端直连 ai-agent（服务身份第二期）：在 Nacos 服务发现里选 {@value #AGENT_SERVICE} 的实例，
 * 内部 HTTP 打开时走 mTLS 并核对对端身份是 ai-agent；不再读 AgentCard 地址、也不再绕回网关（AgentCard 地址仍是网关的公开地址，
 * 供外部客户端用）。带灰度授权时目标改成 {@code ai-agent-canary-<标签>} 并按 ai-agent 重签授权，选不到就失败、不回落稳定实例；
 * 流式与模型查询两类请求都按灰度走。灰度快照在调用线程上取下，随请求带进去（订阅可能换线程）。</p>
 *
 * <p>每个请求都带 RFC 8693 令牌交换换来的访问令牌（客户端注册 {@value #AGENT_REGISTRATION}：当前用户的令牌换成受众
 * {@code github-ai-agent} 的令牌）；没换到令牌就报错，不调用 ai-agent。当前用户在建请求时记下（utils 的
 * {@code webClientConfiguration}）：排在访问令牌前面的事务令牌过滤器在 {@code boundedElastic} 线程上往下调，换线程后线程变量里已经没有当前用户。</p>
 *
 * <p>流式请求另在 {@code Txn-Token} 头带本请求的事务令牌（服务身份第三期）：ai-agent 核对它与访问令牌属于同一用户后沿用它调 ai-memory。
 * 令牌由排在最前的过滤器在 {@code boundedElastic} 线程上取（第一次用时向 user 申请，会阻塞），不在建请求之前取：建请求时才记当前用户，
 * 先换线程取令牌再建请求，令牌交换就没有当前用户了。用户上下文模式 {@code off}、会话拿不到令牌（{@link TxnTokenSession#unavailable()}）
 * 时不带这个头。申请失败时：strict 记“拒绝”并报错，不调 ai-agent，也不去换访问令牌；permissive 记“本该拒绝”，不带这个头照调
 * （ai-agent 自己申请）。判定计 {@code fleet.user.context.decisions{link=http,side=consumer,service=-}}。</p>
 *
 * <p>过滤器从外到内：事务令牌 → 访问令牌 → 灰度 → 选实例 → 熔断 → 核对身份 → 发送（服务间熔断设计稿“内部 HTTP”）。两种令牌都在熔断外面取：
 * Keycloak 或 user 变慢不算 ai-agent 的失败。熔断按“ai-agent + 泳道”统计，超时由 utils 的内部 HTTP 管：过熔断以后等响应头 8 秒，
 * 超时算失败；之后正文 45 秒没有数据就以出错结束（ai-agent 每 15 秒发一行心跳），不计入熔断。熔断打开时请求不发出，与超时一样按
 * I/O 失败抛出（{@code WebClientRequestException}），对话照常以出错提示结束。查模型名也只靠这两段超时，不再另包限时：外面的限时一到，
 * 熔断看到的是调用方取消，不会计成失败。</p>
 */
@Service
public class AiAgentClient {

    /** 调用 ai-agent 的出站客户端注册 ID（Nacos ai-spring.yaml 的 spring.security.oauth2.client.registration.github-ai-agent）。 */
    public static final String AGENT_REGISTRATION = "github-ai-agent";

    /** ai-agent 在服务发现里的名字。 */
    static final String AGENT_SERVICE = "ai-agent";

    static final String PATIENT_ANALYSIS_PATH = "/api/agents/patient-analysis/stream";

    private static final String MODEL_PATH = "/api/agents/model";

    /** 本请求的事务令牌会话在 WebClient 请求属性里的键（只在本客户端里用）。 */
    private static final String TXN_SESSION_ATTRIBUTE = AiAgentClient.class.getName() + ".txnSession";

    /** utils 的判定计数约定：不在 Dubbo 调用里时接口名为 {@code -}。 */
    private static final String NO_INTERFACE = "-";

    private static final String ACQUISITION_FAILED = "acquisition_failed";

    private final AiModelSelectionService modelSelectionService;
    private final WebClient webClient;

    /**
     * 构造 Agent HTTP 客户端。
     *
     * @param modelSelectionService 当前模型选择服务。
     * @param oauth2Clients         utils 的出站令牌工具，按 {@value #AGENT_REGISTRATION} 注册做令牌交换。
     * @param internalHttp          utils 的内部 HTTP 客户端（服务发现、灰度、mTLS）。
     * @param userContextModes      utils 的用户上下文模式（{@code off} 时不带 {@code Txn-Token} 头）。
     */
    public AiAgentClient(AiModelSelectionService modelSelectionService,
                         FleetOAuth2Clients oauth2Clients,
                         FleetInternalHttp internalHttp,
                         UserContextModes userContextModes) {
        this.modelSelectionService = modelSelectionService;
        this.webClient = internalHttp.webClient(AGENT_SERVICE).apply(oauth2Clients.webClientConfiguration(AGENT_REGISTRATION))
                // 事务令牌过滤器排在最前：取不到令牌（strict）时不去选实例，也不换访问令牌。
                .filters(filters -> filters.add(0, txnTokenFilter(userContextModes))).build();
    }

    /**
     * 给带了事务令牌会话（请求属性 {@link #TXN_SESSION_ATTRIBUTE}）的请求加 {@code Txn-Token} 头，规则见类注释。
     *
     * @param modes 用户上下文模式
     * @return 过滤器
     */
    private static ExchangeFilterFunction txnTokenFilter(UserContextModes modes) {
        return (request, next) -> {
            SecurityMode mode = modes.current();
            Object attribute = request.attribute(TXN_SESSION_ATTRIBUTE).orElse(null);
            if (mode == SecurityMode.OFF || !(attribute instanceof TxnTokenSession session) || session == TxnTokenSession.unavailable()) {
                return next.exchange(request);
            }
            return Mono.fromCallable(session::token).subscribeOn(Schedulers.boundedElastic())
                    .map(token -> ClientRequest.from(request).headers(headers -> headers.set(TxnTokens.HTTP_HEADER, token)).build())
                    .onErrorResume(failure -> failure instanceof TxnTokenDeniedException || failure instanceof TxnTokenUnavailableException,
                            failure -> {
                                if (mode == SecurityMode.STRICT) {
                                    UserContextDecisions.record("http", "consumer", NO_INTERFACE, "rejected", ACQUISITION_FAILED);
                                    return Mono.error(failure);
                                }
                                UserContextDecisions.record("http", "consumer", NO_INTERFACE, "would_reject", ACQUISITION_FAILED);
                                return Mono.just(request);
                            })
                    .flatMap(next::exchange);
        };
    }

    /**
     * 调用患者分析 Agent 流式接口。请求在订阅时（{@code Flux.defer} 里）建立，令牌交换以那时线程上安全上下文里的当前用户为主体：
     * 要在 servlet 请求线程里订阅。
     *
     * @param conversationId  会话 ID。
     * @param provider        可选模型供应商覆盖，通常为空，由 Agent 自己配置。
     * @param systemPrompt    主服务解析后的角色系统提示词。
     * @param message         用户本轮输入。
     * @param instruction     本轮补充要求。
     * @param historyContext  主服务裁剪后的历史上下文。
     * @param ragContext      主服务或后续 RAG 工具整理的检索上下文。
     * @param attachments     本轮附件。
     * @param caller          调用方标识。
     * @param userId          操作用户 ID。
     * @param tenantId        当前业务租户 ID。
     * @param sourceTenantId  来源业务租户 ID。
     * @param patientId       患者 ID。
     * @param txnSession      本请求的事务令牌会话；为空按 {@link TxnTokenSession#unavailable()}。
     * @return Agent SSE 文本流。
     */
    public Flux<String> patientAnalysisStream(String conversationId,
                                              String provider,
                                              String systemPrompt,
                                              String message,
                                              String instruction,
                                              String historyContext,
                                              String ragContext,
                                              List<MediaInput> attachments,
                                              String caller,
                                              String userId,
                                              String tenantId,
                                              String sourceTenantId,
                                              String patientId,
                                              TxnTokenSession txnSession) {
        AgentChatRequest request = new AgentChatRequest(
                text(conversationId),
                effectiveProvider(provider),
                text(systemPrompt),
                text(message),
                text(instruction),
                text(historyContext),
                text(ragContext),
                attachments == null ? List.of() : attachments,
                text(caller),
                text(conversationId),
                text(userId),
                text(tenantId),
                text(sourceTenantId),
                text(patientId)
        );
        CanaryContext.Snapshot canary = CanaryContext.get();
        TxnTokenSession session = txnSession == null ? TxnTokenSession.unavailable() : txnSession;
        return Flux.defer(() -> {
            var outgoing = webClient.post().uri(PATIENT_ANALYSIS_PATH)
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(request)
                    .attribute(TXN_SESSION_ATTRIBUTE, session);
            if (canary != null) {
                outgoing.attribute(FleetInternalHttp.CANARY_ATTRIBUTE, canary);
            }
            if (StringUtils.hasText(tenantId)) {
                // ai-agent 的资源服务器按 X-Tenant-Id 经 user 业务上下文核实活动租户，与正文的租户一致才放行。
                outgoing.header("X-Tenant-Id", text(tenantId));
            }
            return outgoing.header("X-AI-Stream-Protocol", "typed-sse-v1")
                    .accept(MediaType.TEXT_EVENT_STREAM).exchangeToFlux(response -> {
                if (response.statusCode().isError()) {
                    return response.createException().flatMapMany(Flux::error);
                }
                if (!response.statusCode().is2xxSuccessful()) {
                    return Flux.error(new IllegalStateException("AI_AGENT_STREAM_PROTOCOL_INVALID"));
                }
                final MediaType contentType;
                try {
                    contentType = response.headers().contentType().orElse(null);
                } catch (IllegalArgumentException error) {
                    return Flux.error(new IllegalStateException("AI_AGENT_STREAM_PROTOCOL_INVALID"));
                }
                if (contentType == null || !"text".equalsIgnoreCase(contentType.getType())
                        || !"event-stream".equalsIgnoreCase(contentType.getSubtype())
                        || !List.of("typed-sse-v1").equals(response.headers().header("X-AI-Stream-Protocol"))) {
                    return Flux.error(new IllegalStateException("AI_AGENT_STREAM_PROTOCOL_INVALID"));
                }
                // HTTP 200 本身不是输出成功；空 EOF 不能触发上层成功审计。取消不会走此分支。
                return response.bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                        .<String>handle((event, sink) -> {
                            if ("error".equals(event.event())) {
                                sink.error(new AiAgentExecutionException());
                            } else if (event.event() != null && !event.event().isEmpty()
                                    && !"message".equals(event.event())) {
                                sink.error(new IllegalStateException("AI_AGENT_STREAM_PROTOCOL_INVALID"));
                            } else if (event.data() != null && !event.data().isEmpty()) {
                                sink.next(event.data());
                            }
                        })
                        .switchIfEmpty(Flux.error(new IllegalStateException("AI_AGENT_STREAM_EMPTY")));
            });
        });
    }

    /**
     * 查询指定 Provider 在 Agent 执行层对应的模型名。时限只靠内部 HTTP 的两段超时（见类注释），卡住、熔断打开都抛
     * {@code WebClientRequestException}。
     *
     * @param provider Provider，可空时使用当前默认选择。
     * @return Agent 执行层模型信息。
     */
    public AgentModelResult model(String provider) {
        CanaryContext.Snapshot canary = CanaryContext.get();
        var request = webClient.get().uri(uri -> uri.path(MODEL_PATH).queryParam("provider", effectiveProvider(provider)).build());
        if (canary != null) {
            request.attribute(FleetInternalHttp.CANARY_ATTRIBUTE, canary);
        }
        return request.retrieve()
                .bodyToMono(AgentModelResult.class)
                .block();
    }

    private String text(String value) {
        return value == null ? "" : value.trim();
    }

    private String effectiveProvider(String provider) {
        String requested = text(provider);
        return StringUtils.hasText(requested) ? requested : modelSelectionService.currentProvider();
    }

    private record AgentChatRequest(
            String conversationId,
            String provider,
            String systemPrompt,
            String message,
            String instruction,
            String historyContext,
            String ragContext,
            List<MediaInput> attachments,
            String caller,
            String traceId,
            String userId,
            String tenantId,
            String sourceTenantId,
            String patientId
    ) {
    }

    /**
     * Agent 执行层模型信息。
     *
     * @param provider           Provider。
     * @param model              模型名。
     * @param supportedProviders 支持的 Provider 列表。
     */
    public record AgentModelResult(
            String provider,
            String model,
            List<String> supportedProviders
    ) {
    }
}

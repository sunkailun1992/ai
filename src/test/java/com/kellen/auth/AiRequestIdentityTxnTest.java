package com.kellen.auth;

import com.ai.support.TestIdentities;
import com.kellen.agent.AiAgentClient;
import com.kellen.audit.ChatAuditService;
import com.kellen.conversation.AiChatRequest;
import com.kellen.conversation.AiDialogueService;
import com.kellen.file.MediaInputValidator;
import com.kellen.memory.DbChatMemoryService;
import com.kellen.memory.PatientMemoryService;
import com.kellen.observability.AiModelCallObserver;
import com.kellen.prompt.AiRolePromptService;
import com.kellen.rag.RagRetrievalClient;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.rpc.rag.RagRetrievalRpcService;
import com.kellen.security.UserContextHolder;
import com.kellen.security.oauth2.FleetAuthenticationToken;
import com.kellen.security.oauth2.SecurityContextResult;
import com.kellen.security.txn.TxnTokenBinding;
import com.kellen.security.txn.TxnTokenRequest;
import com.kellen.security.txn.TxnTokenSession;
import com.kellen.traffic.CanaryTestPolicies;
import com.kellen.utils.context.TenantContextHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 本轮身份带着本请求的事务令牌会话（第三期）：解析器从认证结果取会话；{@code bindUser()} 在绑定用户的同一处把会话绑到线程上（utils 的
 * Dubbo 消费方过滤器按线程取），{@code suspendUser()} 同时解除，关闭时恢复原值。对话编排在 Reactor 线程上调 rag 时也带得上会话（设计测试 8）。
 */
class AiRequestIdentityTxnTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        UserContextHolder.clear();
        TenantContextHolder.clear();
    }

    @Test
    void bindUserAlsoBindsTheRequestsSession() {
        TxnTokenSession session = session();
        AiRequestIdentity identity = new AiRequestIdentity(TestIdentities.user("u1", "t1", null), session);

        try (var user = identity.bindUser()) {
            assertThat(TxnTokenBinding.current()).containsSame(session);
            try (var suspended = AiRequestIdentity.suspendUser()) {
                assertThat(TxnTokenBinding.current()).isEmpty();
                assertThat(UserContextHolder.get()).isNull();
            }
            assertThat(TxnTokenBinding.current()).containsSame(session);
        }
        assertThat(TxnTokenBinding.current()).isEmpty();
        // 绑定不申请：第一次真要令牌（调下游）时才申请。
        assertThat(session.acquired()).isFalse();
    }

    @Test
    void resolverTakesTheSessionFromTheAuthentication() {
        TxnTokenSession session = session();
        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt("u1"),
                SecurityContextResult.ok(TestIdentities.user("u1", "t1", null)), List.of(), "u1", session));
        assertThat(new AiRequestIdentityResolver().current().txnSession()).isSameAs(session);

        SecurityContextHolder.getContext().setAuthentication(new FleetAuthenticationToken(jwt("u2"),
                SecurityContextResult.ok(TestIdentities.user("u2", "t1", null)), List.of(), "u2"));
        assertThat(new AiRequestIdentityResolver().current().txnSession()).isSameAs(TxnTokenSession.unavailable());
    }

    @Test
    void ragRetrievalOnAReactorThreadCarriesTheToken() {
        TxnTokenSession session = session();
        AiRequestIdentity identity = new AiRequestIdentity(TestIdentities.user("u1", "t1", null), session);
        AtomicReference<Optional<TxnTokenSession>> seen = new AtomicReference<>();
        AtomicReference<String> thread = new AtomicReference<>();
        RagRetrievalRpcService rpc = request -> {
            // 同步 Dubbo 调用的消费方过滤器（utils 的 TxnTokenConsumerFilter）在调用线程上按 TxnTokenBinding.current() 取会话。
            seen.set(TxnTokenBinding.current());
            thread.set(Thread.currentThread().getName());
            return new RagRetrievalRpcDTO();
        };
        RagRetrievalClient rag = new RagRetrievalClient(CanaryTestPolicies.stable("ai"));
        ReflectionTestUtils.setField(rag, "ragRetrievalRpcService", rpc);
        AiAgentClient agent = mock(AiAgentClient.class);
        when(agent.patientAnalysisStream(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any())).thenReturn(Flux.just("synthetic-answer"));
        Scheduler worker = Schedulers.newParallel("parallel-txn", 1);
        try {
            assertThat(dialogue(agent, rag).stream(new AiChatRequest("fixture", "synthetic-question", null), identity)
                    .subscribeOn(worker).collectList().block(Duration.ofSeconds(10))).containsExactly("synthetic-answer");

            assertThat(thread.get()).startsWith("parallel-txn");
            assertThat(seen.get()).containsSame(session);
            // 本轮结束后这条 worker 上不残留会话：下一个请求复用同一线程时拿不到上一轮的令牌。
            assertThat(Mono.fromCallable(TxnTokenBinding::current).subscribeOn(worker).block(Duration.ofSeconds(5))).isEmpty();
        } finally {
            worker.dispose();
        }
    }

    private static TxnTokenSession session() {
        return TxnTokenSession.acquiring(new TxnTokenRequest("synthetic-access-token", "t1", null, "https", null),
                request -> "synthetic-txn-token");
    }

    private static Jwt jwt(String userId) {
        Instant now = Instant.now();
        return Jwt.withTokenValue("synthetic-access-token-for-" + userId).header("alg", "RS256").claim("user_id", userId)
                .issuedAt(now).expiresAt(now.plusSeconds(300)).build();
    }

    private static AiDialogueService dialogue(AiAgentClient agent, RagRetrievalClient rag) {
        DbChatMemoryService memory = mock(DbChatMemoryService.class);
        when(memory.shortMemoryContext(any())).thenReturn("");
        PatientMemoryService patient = mock(PatientMemoryService.class);
        when(patient.patientContext(any(), any())).thenReturn("");
        MediaInputValidator media = mock(MediaInputValidator.class);
        when(media.validateUrlMedia(any())).thenReturn(List.of());
        when(media.summarize(any())).thenReturn("");
        AiRolePromptService prompt = mock(AiRolePromptService.class);
        when(prompt.resolve(any(), any())).thenReturn(new AiRolePromptService.ResolvedPrompt("patient-analysis", "fixture", "synthetic"));
        return new AiDialogueService(memory, media, mock(ChatAuditService.class), prompt, patient,
                new AiModelCallObserver(new SimpleMeterRegistry()), agent, rag);
    }
}

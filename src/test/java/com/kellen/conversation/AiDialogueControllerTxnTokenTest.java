package com.kellen.conversation;

import com.ai.support.TestIdentities;
import com.kellen.auth.AiRequestIdentityResolver;
import com.kellen.security.txn.TxnTokenDeniedException;
import com.kellen.security.txn.TxnTokenUnavailableException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * strict 下取不到事务令牌（user 的令牌服务拒绝或暂不可用，ai 不调 ai-agent）时，错误事件与令牌交换失败一样提示“AI Agent 令牌获取失败”，
 * 不回显异常原文。
 */
class AiDialogueControllerTxnTokenTest {

    static Stream<RuntimeException> failures() {
        return Stream.of(new TxnTokenUnavailableException("synthetic outage"),
                new TxnTokenDeniedException("invalid_request", "synthetic denial"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void txnTokenFailureUsesTheAgentTokenMessage(RuntimeException failure) {
        AiDialogueService dialogue = mock(AiDialogueService.class);
        AiRequestIdentityResolver identities = mock(AiRequestIdentityResolver.class);
        when(identities.current()).thenReturn(TestIdentities.of("u1", "t1"));
        when(dialogue.stream(any(), any())).thenReturn(Flux.error(failure));

        List<ServerSentEvent<String>> events = new AiDialogueController(dialogue, identities)
                .chat(new AiChatRequest("fixture", "synthetic-input", null)).collectList().block(Duration.ofSeconds(5));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.event()).isEqualTo("error");
            assertThat(event.data()).isEqualTo("\n[AI Agent 令牌获取失败] 请稍后重试").doesNotContain("synthetic");
        });
    }
}

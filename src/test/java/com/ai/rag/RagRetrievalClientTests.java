package com.ai.rag;

import com.kellen.rag.RagRetrievalClient;
import com.kellen.rpc.rag.RagRetrievalRpcDTO;
import com.kellen.rpc.rag.RagRetrievalRpcRequest;
import com.kellen.rpc.rag.RagRetrievalRpcService;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryTestPolicies;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagRetrievalClientTests {

    @AfterEach
    void clearCanary() {
        CanaryContext.clear();
    }

    @Test
    void shouldReturnContextWhenRagMatches() {
        RagRetrievalRpcService rpcService = mock(RagRetrievalRpcService.class);
        RagRetrievalRpcDTO dto = new RagRetrievalRpcDTO();
        dto.setMatched(true);
        dto.setContext("  reference context  ");
        when(rpcService.retrieve(any(RagRetrievalRpcRequest.class))).thenReturn(dto);

        String context = client(rpcService, "rag").retrieveContext("患者问题", "conversation-1");

        assertEquals("reference context", context);
    }

    @Test
    void shouldReturnEmptyContextWhenRagUnavailable() {
        String context = client(null, "rag").retrieveContext("患者问题", "conversation-1");

        assertEquals("", context);
    }

    @Test
    void rpcUnavailabilityFailsOnlyForCanaryTraffic() {
        RagRetrievalClient client = client(unavailable(), "rag");

        assertEquals("", client.retrieveContext("患者问题", "conversation-1"));
        CanaryContext.set(CanaryTestPolicies.MARKED);
        var error = assertThrows(RagRetrievalClient.CanaryUnavailableException.class,
                () -> client.retrieveContext("患者问题", "conversation-1"));
        assertEquals("RAG_CANARY_UNAVAILABLE", error.getMessage());
    }

    /** rag 没有灰度实例时，灰度请求也由正常实例检索：出了问题照旧只是少了资料，不能让名单里的人整轮对话失败。 */
    @Test
    void canaryTrafficServedByANormalRagDegradesLikeEveryoneElse() {
        CanaryContext.set(CanaryTestPolicies.MARKED);

        assertEquals("", client(unavailable(), "ai").retrieveContext("患者问题", "conversation-1"));
        assertEquals("", client(null, "ai").retrieveContext("患者问题", "conversation-1"));
    }

    @Test
    void canaryRequiresRpcResponseButAllowsSuccessfulNoMatch() {
        CanaryContext.set(CanaryTestPolicies.MARKED);
        assertThrows(RagRetrievalClient.CanaryUnavailableException.class,
                () -> client(null, "rag").retrieveContext("患者问题", "conversation-1"));

        RagRetrievalRpcService rpcService = mock(RagRetrievalRpcService.class);
        RagRetrievalClient client = client(rpcService, "rag");
        assertThrows(RagRetrievalClient.CanaryUnavailableException.class,
                () -> client.retrieveContext("患者问题", "conversation-1"));

        RagRetrievalRpcDTO noMatch = new RagRetrievalRpcDTO();
        noMatch.setEnabled(true);
        when(rpcService.retrieve(any(RagRetrievalRpcRequest.class))).thenReturn(noMatch);
        assertEquals("", client.retrieveContext("患者问题", "conversation-1"));
    }

    /** ai 自己是正常实例；{@code canaryServices} 是登记了灰度实例的服务。 */
    private static RagRetrievalClient client(RagRetrievalRpcService rpcService, String... canaryServices) {
        RagRetrievalClient client = new RagRetrievalClient(CanaryTestPolicies.stable("ai", canaryServices));
        ReflectionTestUtils.setField(client, "ragRetrievalRpcService", rpcService);
        return client;
    }

    private static RagRetrievalRpcService unavailable() {
        RagRetrievalRpcService rpcService = mock(RagRetrievalRpcService.class);
        when(rpcService.retrieve(any(RagRetrievalRpcRequest.class)))
                .thenThrow(new RpcException(RpcException.NO_INVOKER_AVAILABLE_AFTER_FILTER, "synthetic-private-rpc-details"));
        return rpcService;
    }
}

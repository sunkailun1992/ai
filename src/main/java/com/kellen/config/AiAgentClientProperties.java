package com.kellen.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 调用 ai-agent 的配置：只剩默认模型供应商。
 *
 * <p>ai-agent 经服务发现直连（见 {@code AiAgentClient}），这里不配地址。调用的超时都由 utils 的内部 HTTP 管
 * （{@code fleet.http.internal.*}：等响应头 8 秒、正文间隔 45 秒），查模型名不再另包一层限时，原来的
 * {@code ai.agent-client.timeout} 已删除（服务间熔断设计稿“内部 HTTP”）。</p>
 *
 * @param defaultProvider 默认 Agent 模型供应商，{@code ai_model_selection} 里没有选择时用。
 */
@ConfigurationProperties(prefix = "ai.agent-client")
public record AiAgentClientProperties(
        @DefaultValue("google") String defaultProvider
) {
}

package com.smartdesk.agent.engine.llm;

import java.util.function.Consumer;

/**
 * 统一流式 LLM 网关接口：屏蔽 Mock 流式压测仿真与真实 OpenAI 兼容模型差异
 */
public interface LlmGateway {

    LlmStreamResult streamAnswer(
            String systemPrompt,
            String userPrompt,
            String mockDraft,
            Consumer<String> onToken
    );

    String mode();

    record LlmStreamResult(
            String content,
            long ttftMs,
            long latencyMs,
            int promptTokens,
            int completionTokens,
            String mode
    ) {
    }
}

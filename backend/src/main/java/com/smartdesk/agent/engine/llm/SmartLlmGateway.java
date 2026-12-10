package com.smartdesk.agent.engine.llm;

import com.smartdesk.agent.config.SmartDeskProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 双模式流式 LLM 网关：
 * - MOCK 模式：按配置模拟首字延迟 (TTFT) 与逐片吐出，零 API 成本支撑本地开发、竞赛演示与高并发压测
 * - REAL 模式：通过 Spring AI ChatClient 接入 DeepSeek / Qwen / OpenAI 流式接口
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SmartLlmGateway implements LlmGateway {

    private final SmartDeskProperties properties;
    private final ObjectProvider<ChatModel> chatModelProvider;

    @Override
    public LlmStreamResult streamAnswer(
            String systemPrompt,
            String userPrompt,
            String mockDraft,
            Consumer<String> onToken
    ) {
        if (properties.getLlm().isMockEnabled()) {
            return streamMock(systemPrompt, userPrompt, mockDraft, onToken);
        }
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            log.warn("Real ChatModel bean unavailable, fallback to MOCK stream");
            return streamMock(systemPrompt, userPrompt, mockDraft, onToken);
        }
        return streamReal(chatModel, systemPrompt, userPrompt, onToken);
    }

    @Override
    public String mode() {
        return properties.getLlm().isMockEnabled() ? "MOCK_STREAM" : "REAL_SPRING_AI";
    }

    private LlmStreamResult streamMock(
            String systemPrompt,
            String userPrompt,
            String mockDraft,
            Consumer<String> onToken
    ) {
        long startNs = System.nanoTime();
        String text = (mockDraft == null || mockDraft.isBlank()) ? "收到您的问题，正在为您处理。" : mockDraft;
        long ttftCfg = Math.max(0L, properties.getLlm().getMockTtftMs());
        long tokenDelayCfg = Math.max(0L, properties.getLlm().getMockTokenDelayMs());

        if (ttftCfg > 0) {
            sleepQuietly(ttftCfg);
        }

        long ttftMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        int chunkSize = 6;
        for (int i = 0; i < text.length(); i += chunkSize) {
            String piece = text.substring(i, Math.min(i + chunkSize, text.length()));
            if (onToken != null) {
                onToken.accept(piece);
            }
            if (tokenDelayCfg > 0 && i + chunkSize < text.length()) {
                sleepQuietly(tokenDelayCfg);
            }
        }

        long latencyMs = Math.max(ttftMs, (System.nanoTime() - startNs) / 1_000_000L);
        return new LlmStreamResult(
                text,
                ttftMs,
                latencyMs,
                estimateTokens((systemPrompt == null ? "" : systemPrompt) + (userPrompt == null ? "" : userPrompt)),
                estimateTokens(text),
                "MOCK_STREAM"
        );
    }

    private LlmStreamResult streamReal(
            ChatModel chatModel,
            String systemPrompt,
            String userPrompt,
            Consumer<String> onToken
    ) {
        long startNs = System.nanoTime();
        AtomicLong firstTokenNs = new AtomicLong(-1L);
        StringBuilder full = new StringBuilder();

        ChatClient client = ChatClient.create(chatModel);
        client.prompt()
                .system(systemPrompt == null ? "" : systemPrompt)
                .user(userPrompt == null ? "" : userPrompt)
                .stream()
                .content()
                .doOnNext(chunk -> {
                    if (chunk != null && !chunk.isEmpty()) {
                        firstTokenNs.compareAndSet(-1L, System.nanoTime());
                        full.append(chunk);
                        if (onToken != null) {
                            onToken.accept(chunk);
                        }
                    }
                })
                .blockLast();

        long endNs = System.nanoTime();
        long latencyMs = Math.max(1L, (endNs - startNs) / 1_000_000L);
        long ttftMs = firstTokenNs.get() > 0
                ? Math.max(1L, (firstTokenNs.get() - startNs) / 1_000_000L)
                : latencyMs;
        String output = full.toString();

        return new LlmStreamResult(
                output,
                ttftMs,
                latencyMs,
                estimateTokens((systemPrompt == null ? "" : systemPrompt) + (userPrompt == null ? "" : userPrompt)),
                estimateTokens(output),
                "REAL_SPRING_AI"
        );
    }

    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return Math.max(1, (int) Math.ceil(text.length() * 0.7));
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

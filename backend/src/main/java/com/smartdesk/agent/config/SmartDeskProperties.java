package com.smartdesk.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "smartdesk")
public class SmartDeskProperties {

    private LlmProperties llm = new LlmProperties();
    private RagProperties rag = new RagProperties();

    @Data
    public static class LlmProperties {
        private boolean mockEnabled = true;
        private long mockTtftMs = 150L;
        private long mockTokenDelayMs = 15L;
    }

    @Data
    public static class RagProperties {
        private int embeddingDim = 1024;
        private int topK = 5;
        private int rrfK = 60;
    }
}

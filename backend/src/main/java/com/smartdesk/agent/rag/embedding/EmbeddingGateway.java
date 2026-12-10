package com.smartdesk.agent.rag.embedding;

import java.util.List;

/**
 * 统一向量化网关接口：屏蔽 Mock 本地确定性向量与真实大模型 Embedding API 差异
 */
public interface EmbeddingGateway {

    /**
     * 单条文本向量化（固定输出配置维度，默认 1024）
     */
    float[] embed(String text);

    /**
     * 批量文本向量化
     */
    List<float[]> embedBatch(List<String> texts);

    /**
     * 当前运行模式标识（MOCK_NGRAM_HASH / REAL_OPENAI_COMPAT）
     */
    String mode();

    /**
     * 将向量转换为 PostgreSQL pgvector 字面量格式: [0.123456,-0.234567,...]
     */
    static String toPgVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 10);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(java.util.Locale.ROOT, "%.6f", vector[i]));
        }
        sb.append(']');
        return sb.toString();
    }
}

package com.smartdesk.agent.rag.embedding;

import com.smartdesk.agent.config.SmartDeskProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 双模式向量化实现：
 * 1) Mock 模式：基于中文单字/双字/三字滑窗 + 英文词元 Feature Hashing + L2 归一化，
 *    零成本且保留真实词面语义相似度，支持本地精准演示、自动化评测与高并发 HNSW 压测。
 * 2) Real 模式：委托 Spring AI EmbeddingModel 对接真实 Embedding API 并统一维度归一化。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SmartEmbeddingGateway implements EmbeddingGateway {

    private static final Pattern ASCII_TOKEN_PATTERN = Pattern.compile("[a-z0-9][a-z0-9_-]*");

    private final SmartDeskProperties properties;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;

    @Override
    public float[] embed(String text) {
        if (properties.getLlm().isMockEnabled()) {
            return deterministicHashEmbed(text, properties.getRag().getEmbeddingDim());
        }
        EmbeddingModel model = embeddingModelProvider.getIfAvailable();
        if (model == null) {
            log.warn("Real EmbeddingModel bean unavailable, fallback to deterministic hash embedding");
            return deterministicHashEmbed(text, properties.getRag().getEmbeddingDim());
        }
        float[] raw = model.embed(text == null ? "" : text);
        return alignDimensionAndNormalize(raw, properties.getRag().getEmbeddingDim());
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (properties.getLlm().isMockEnabled()) {
            int dim = properties.getRag().getEmbeddingDim();
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                vectors.add(deterministicHashEmbed(text, dim));
            }
            return vectors;
        }
        EmbeddingModel model = embeddingModelProvider.getIfAvailable();
        if (model == null) {
            return texts.stream()
                    .map(t -> deterministicHashEmbed(t, properties.getRag().getEmbeddingDim()))
                    .toList();
        }
        List<float[]> rawList = model.embed(texts);
        int dim = properties.getRag().getEmbeddingDim();
        return rawList.stream()
                .map(v -> alignDimensionAndNormalize(v, dim))
                .toList();
    }

    @Override
    public String mode() {
        return properties.getLlm().isMockEnabled() ? "MOCK_NGRAM_HASH" : "REAL_OPENAI_COMPAT";
    }

    /**
     * 确定性 Feature Hashing 向量：
     * - 中文提取 unigram (权0.6) + bigram (权1.4) + trigram (权1.2)
     * - 英文/数字编号（如 SKU-902 / VIP3）提取完整词元 (权1.8)
     * - 使用 Signed Hashing 降低哈希碰撞偏差，最后 L2 归一化
     */
    public static float[] deterministicHashEmbed(String text, int dim) {
        float[] vec = new float[dim];
        if (text == null || text.isBlank()) {
            vec[0] = 1.0f;
            return vec;
        }
        String normalized = text.toLowerCase(Locale.ROOT);

        // 1. 英文/数字代码词元（高权重，利于专有名词/单号）
        Matcher matcher = ASCII_TOKEN_PATTERN.matcher(normalized);
        while (matcher.find()) {
            String token = matcher.group();
            addFeature(vec, "en:" + token, 1.8f);
        }

        // 2. 中文字符序列滑窗（1/2/3-gram）
        StringBuilder cjkBuf = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (isCjk(ch)) {
                cjkBuf.append(ch);
            } else if (!cjkBuf.isEmpty()) {
                hashCjkSequence(vec, cjkBuf.toString());
                cjkBuf.setLength(0);
            }
        }
        if (!cjkBuf.isEmpty()) {
            hashCjkSequence(vec, cjkBuf.toString());
        }

        return l2Normalize(vec);
    }

    private static void hashCjkSequence(float[] vec, String seq) {
        int len = seq.length();
        for (int i = 0; i < len; i++) {
            addFeature(vec, "c1:" + seq.charAt(i), 0.6f);
            if (i + 1 < len) {
                addFeature(vec, "c2:" + seq.substring(i, i + 2), 1.4f);
            }
            if (i + 2 < len) {
                addFeature(vec, "c3:" + seq.substring(i, i + 3), 1.2f);
            }
        }
    }

    private static void addFeature(float[] vec, String feature, float weight) {
        int h = fnv1a32(feature);
        int idx = Math.floorMod(h, vec.length);
        float sign = ((h >>> 31) == 0) ? 1.0f : -1.0f;
        vec[idx] += sign * weight;
    }

    private static int fnv1a32(String s) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < s.length(); i++) {
            hash ^= s.charAt(i);
            hash *= 0x01000193;
        }
        return hash;
    }

    private static boolean isCjk(char ch) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(ch);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A;
    }

    private static float[] alignDimensionAndNormalize(float[] raw, int targetDim) {
        float[] aligned = new float[targetDim];
        int copyLen = Math.min(raw.length, targetDim);
        System.arraycopy(raw, 0, aligned, 0, copyLen);
        return l2Normalize(aligned);
    }

    private static float[] l2Normalize(float[] vec) {
        double sumSq = 0.0;
        for (float v : vec) {
            sumSq += (double) v * v;
        }
        if (sumSq == 0.0) {
            vec[0] = 1.0f;
            return vec;
        }
        float norm = (float) Math.sqrt(sumSq);
        for (int i = 0; i < vec.length; i++) {
            vec[i] /= norm;
        }
        return vec;
    }
}

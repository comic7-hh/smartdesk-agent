package com.smartdesk.agent.rag;

import com.smartdesk.agent.rag.chunking.MarkdownHeadingChunker;
import com.smartdesk.agent.rag.embedding.EmbeddingGateway;
import com.smartdesk.agent.rag.embedding.SmartEmbeddingGateway;
import com.smartdesk.agent.rag.model.KbDtos.SearchHit;
import com.smartdesk.agent.rag.model.VisibilityRole;
import com.smartdesk.agent.rag.retrieval.HybridRagService;
import com.smartdesk.agent.rag.retrieval.HybridRagService.CandidateRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RagCoreUnitTest {

    @Test
    void aclAllowedRolesEnforcesStrictHierarchy() {
        assertThat(VisibilityRole.PUBLIC.allowedDocumentRoles())
                .containsExactly("PUBLIC");
        assertThat(VisibilityRole.CUSTOMER.allowedDocumentRoles())
                .containsExactly("PUBLIC", "CUSTOMER")
                .doesNotContain("INTERNAL_AGENT", "ADMIN");
        assertThat(VisibilityRole.INTERNAL_AGENT.allowedDocumentRoles())
                .containsExactly("PUBLIC", "CUSTOMER", "INTERNAL_AGENT")
                .doesNotContain("ADMIN");
        assertThat(VisibilityRole.fromStringOrDefault("UNKNOWN_HACKER", VisibilityRole.PUBLIC))
                .isEqualTo(VisibilityRole.PUBLIC);
    }

    @Test
    void markdownChunkerPreservesHeadingsAndOverlapsLongSections() {
        MarkdownHeadingChunker chunker = new MarkdownHeadingChunker();
        String md = """
                # 退货政策
                七天无理由退货规则说明。

                # 质保条款
                """ + "便携显示器提供一年质保服务支持只换不修。".repeat(25);

        List<String> chunks = chunker.chunk("售后手册", md, 200, 40);
        assertThat(chunks).hasSizeGreaterThanOrEqualTo(3);
        assertThat(chunks.get(0)).contains("【售后手册 / 退货政策】").contains("七天无理由");
        assertThat(chunks.get(1)).contains("【售后手册 / 质保条款】");
    }

    @Test
    void deterministicHashEmbeddingPreservesCosineSimilarity() {
        float[] v1 = SmartEmbeddingGateway.deterministicHashEmbed("VIP3会员申请极速退款条件是什么", 1024);
        float[] v2 = SmartEmbeddingGateway.deterministicHashEmbed("VIP3会员300元以内支持免审极速退款", 1024);
        float[] v3 = SmartEmbeddingGateway.deterministicHashEmbed("今天杭州西湖天气晴朗适合郊游", 1024);

        assertThat(v1).hasSize(1024);
        double simRelated = cosine(v1, v2);
        double simUnrelated = cosine(v1, v3);
        assertThat(simRelated).isGreaterThan(simUnrelated + 0.25);

        String literal = EmbeddingGateway.toPgVectorLiteral(v1);
        assertThat(literal).startsWith("[").endsWith("]");
    }

    @Test
    void rrfFusionPromotesDualChannelHits() {
        CandidateRow a = new CandidateRow(1L, 10L, "DocA", "PUBLIC", 0, "A", 0.90);
        CandidateRow b = new CandidateRow(2L, 10L, "DocB", "PUBLIC", 1, "B", 0.85);
        CandidateRow c = new CandidateRow(3L, 10L, "DocC", "PUBLIC", 2, "C", 0.80);

        // 向量路排序: A(1), B(2) ; 关键词路排序: B(1), C(2) -> B 双路均命中应跃升至第一
        List<SearchHit> hits = HybridRagService.fuseWithRrf(List.of(a, b), List.of(b, c), 60, 3);
        assertThat(hits).hasSize(3);
        assertThat(hits.get(0).chunkId()).isEqualTo(2L);
        assertThat(hits.get(0).refTag()).isEqualTo("[Ref#1]");
        assertThat(hits.get(0).vectorRank()).isEqualTo(2);
        assertThat(hits.get(0).keywordRank()).isEqualTo(1);
        assertThat(hits.get(0).score()).isCloseTo(1.0 / 62 + 1.0 / 61, within(0.0002));
    }

    private double cosine(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        return dot;
    }
}

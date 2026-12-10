package com.smartdesk.agent.rag.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 阶段 2 RAG 模块统一 DTO 集合
 */
public final class KbDtos {

    private KbDtos() {
    }

    public enum RetrievalMode {
        VECTOR_ONLY,
        KEYWORD_ONLY,
        HYBRID_RRF
    }

    public record CreateDocumentRequest(
            String tenantId,
            @NotBlank(message = "文档标题不能为空") String title,
            String sourceType,
            String visibilityRole,
            @NotBlank(message = "文档内容不能为空") String content
    ) {
        public String resolvedTenantId() {
            return (tenantId == null || tenantId.isBlank()) ? "demo_tenant" : tenantId.trim();
        }

        public String resolvedSourceType() {
            return (sourceType == null || sourceType.isBlank()) ? "MARKDOWN" : sourceType.trim().toUpperCase();
        }

        public VisibilityRole resolvedVisibilityRole() {
            return VisibilityRole.fromStringOrDefault(visibilityRole, VisibilityRole.PUBLIC);
        }
    }

    public record DocumentSummary(
            long id,
            String tenantId,
            String title,
            String sourceType,
            String visibilityRole,
            String parseStatus,
            int chunkCount,
            String errorMsg,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record IngestMessage(
            long docId,
            String tenantId,
            boolean forceFailForTest
    ) {
        public IngestMessage(long docId, String tenantId) {
            this(docId, tenantId, false);
        }
    }

    public record SearchRequest(
            String tenantId,
            String userRole,
            @NotBlank(message = "检索问题不能为空") String query,
            RetrievalMode mode,
            @Min(1) @Max(20) Integer topK
    ) {
        public String resolvedTenantId() {
            return (tenantId == null || tenantId.isBlank()) ? "demo_tenant" : tenantId.trim();
        }

        public VisibilityRole resolvedUserRole() {
            return VisibilityRole.fromStringOrDefault(userRole, VisibilityRole.CUSTOMER);
        }

        public RetrievalMode resolvedMode() {
            return mode == null ? RetrievalMode.HYBRID_RRF : mode;
        }

        public int resolvedTopK(int defaultTopK) {
            return (topK == null || topK <= 0) ? defaultTopK : topK;
        }
    }

    public record SearchHit(
            String refTag,
            long chunkId,
            long docId,
            String docTitle,
            String visibilityRole,
            int chunkIndex,
            String content,
            double score,
            Integer vectorRank,
            Integer keywordRank
    ) {
    }

    public record SearchResponse(
            String query,
            String userRole,
            List<String> allowedRoles,
            RetrievalMode mode,
            long latencyMs,
            List<SearchHit> hits
    ) {
    }

    public record ModeEvalMetrics(
            RetrievalMode mode,
            int totalCases,
            double recallAt5,
            double mrr,
            double avgLatencyMs
    ) {
    }

    public record AclLeakCaseResult(
            String query,
            String userRole,
            boolean blocked,
            int leakedCount
    ) {
    }

    public record EvalReport(
            String embeddingMode,
            int seededDocs,
            int totalChunks,
            Map<String, ModeEvalMetrics> retrievalComparison,
            int aclSecurityCases,
            double aclBlockRate,
            List<AclLeakCaseResult> aclDetails
    ) {
    }
}

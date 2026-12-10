package com.smartdesk.agent.rag.retrieval;

import com.smartdesk.agent.config.SmartDeskProperties;
import com.smartdesk.agent.rag.embedding.EmbeddingGateway;
import com.smartdesk.agent.rag.model.KbDtos.RetrievalMode;
import com.smartdesk.agent.rag.model.KbDtos.SearchHit;
import com.smartdesk.agent.rag.model.KbDtos.SearchRequest;
import com.smartdesk.agent.rag.model.KbDtos.SearchResponse;
import com.smartdesk.agent.rag.model.VisibilityRole;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 带 SQL 级 ACL 权限隔离的混合检索 RAG 引擎：
 * - 向量路：pgvector 余弦距离 (<=>) 走 HNSW 索引
 * - 关键词路：pg_trgm word_similarity (GIN) + tsvector (GIN) + 专有编码精准加权
 * - 融合层：RRF (Reciprocal Rank Fusion) 倒数排名融合 + [Ref#N] 溯源标记
 */
@Service
@RequiredArgsConstructor
public class HybridRagService {

    private static final Pattern CODE_TOKEN_PATTERN = Pattern.compile("[A-Za-z]{2,}[_-]?\\d+[A-Za-z0-9_-]*");

    private final JdbcClient jdbcClient;
    private final EmbeddingGateway embeddingGateway;
    private final SmartDeskProperties properties;

    public SearchResponse search(SearchRequest req) {
        long startNs = System.nanoTime();

        String tenantId = req.resolvedTenantId();
        VisibilityRole userRole = req.resolvedUserRole();
        List<String> allowedRoles = userRole.allowedDocumentRoles();
        RetrievalMode mode = req.resolvedMode();
        int topK = req.resolvedTopK(properties.getRag().getTopK());
        int candidateLimit = Math.max(topK * 4, 20);
        String query = req.query().trim();

        List<SearchHit> finalHits;
        switch (mode) {
            case VECTOR_ONLY -> {
                List<CandidateRow> vecRows = queryVectorCandidates(tenantId, allowedRoles, query, candidateLimit);
                finalHits = toSingleModeHits(vecRows, topK, true);
            }
            case KEYWORD_ONLY -> {
                List<CandidateRow> kwRows = queryKeywordCandidates(tenantId, allowedRoles, query, candidateLimit);
                finalHits = toSingleModeHits(kwRows, topK, false);
            }
            case HYBRID_RRF -> {
                List<CandidateRow> vecRows = queryVectorCandidates(tenantId, allowedRoles, query, candidateLimit);
                List<CandidateRow> kwRows = queryKeywordCandidates(tenantId, allowedRoles, query, candidateLimit);
                finalHits = fuseWithRrf(vecRows, kwRows, properties.getRag().getRrfK(), topK);
            }
            default -> throw new IllegalStateException("Unsupported retrieval mode: " + mode);
        }

        long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        return new SearchResponse(query, userRole.name(), allowedRoles, mode, latencyMs, finalHits);
    }

    private List<CandidateRow> queryVectorCandidates(String tenantId, List<String> allowedRoles, String query, int limit) {
        float[] qVec = embeddingGateway.embed(query);
        String vecLiteral = EmbeddingGateway.toPgVectorLiteral(qVec);

        // ORDER BY embedding <=> CAST(...) ASC 以确保 PostgreSQL 命中 HNSW 向量索引
        return jdbcClient.sql("""
                        SELECT c.id AS chunk_id,
                               c.doc_id,
                               d.title AS doc_title,
                               c.visibility_role,
                               c.chunk_index,
                               c.content,
                               (1.0 - (c.embedding <=> CAST(:qVec AS vector))) AS score
                        FROM kb_chunk c
                        JOIN kb_document d ON d.id = c.doc_id
                        WHERE c.tenant_id = :tenantId
                          AND c.visibility_role IN (:allowedRoles)
                          AND d.parse_status = 'READY'
                          AND c.embedding IS NOT NULL
                        ORDER BY c.embedding <=> CAST(:qVec AS vector) ASC
                        LIMIT :limit
                        """)
                .param("qVec", vecLiteral)
                .param("tenantId", tenantId)
                .param("allowedRoles", allowedRoles)
                .param("limit", limit)
                .query((rs, rowNum) -> new CandidateRow(
                        rs.getLong("chunk_id"),
                        rs.getLong("doc_id"),
                        rs.getString("doc_title"),
                        rs.getString("visibility_role"),
                        rs.getInt("chunk_index"),
                        rs.getString("content"),
                        rs.getDouble("score")
                ))
                .list();
    }

    private List<CandidateRow> queryKeywordCandidates(String tenantId, List<String> allowedRoles, String query, int limit) {
        String codeToken = extractCodeToken(query);
        boolean hasCodeToken = !codeToken.isEmpty();

        return jdbcClient.sql("""
                        SELECT c.id AS chunk_id,
                               c.doc_id,
                               d.title AS doc_title,
                               c.visibility_role,
                               c.chunk_index,
                               c.content,
                               (
                                   COALESCE(word_similarity(:query, c.content), 0.0) * 1.5
                                   + COALESCE(ts_rank_cd(c.content_tsv, plainto_tsquery('simple', :query)), 0.0) * 2.0
                                   + CASE WHEN :hasCodeToken AND c.content ILIKE ('%' || :codeToken || '%') THEN 1.2 ELSE 0.0 END
                               ) AS score
                        FROM kb_chunk c
                        JOIN kb_document d ON d.id = c.doc_id
                        WHERE c.tenant_id = :tenantId
                          AND c.visibility_role IN (:allowedRoles)
                          AND d.parse_status = 'READY'
                          AND (
                              word_similarity(:query, c.content) > 0.06
                              OR c.content_tsv @@ plainto_tsquery('simple', :query)
                              OR (:hasCodeToken AND c.content ILIKE ('%' || :codeToken || '%'))
                          )
                        ORDER BY score DESC
                        LIMIT :limit
                        """)
                .param("query", query)
                .param("hasCodeToken", hasCodeToken)
                .param("codeToken", codeToken)
                .param("tenantId", tenantId)
                .param("allowedRoles", allowedRoles)
                .param("limit", limit)
                .query((rs, rowNum) -> new CandidateRow(
                        rs.getLong("chunk_id"),
                        rs.getLong("doc_id"),
                        rs.getString("doc_title"),
                        rs.getString("visibility_role"),
                        rs.getInt("chunk_index"),
                        rs.getString("content"),
                        rs.getDouble("score")
                ))
                .list();
    }

    private List<SearchHit> toSingleModeHits(List<CandidateRow> rows, int topK, boolean isVector) {
        int size = Math.min(rows.size(), topK);
        List<SearchHit> hits = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            CandidateRow row = rows.get(i);
            int rank = i + 1;
            hits.add(new SearchHit(
                    "[Ref#" + rank + "]",
                    row.chunkId(),
                    row.docId(),
                    row.docTitle(),
                    row.visibilityRole(),
                    row.chunkIndex(),
                    row.content(),
                    round4(row.score()),
                    isVector ? rank : null,
                    isVector ? null : rank
            ));
        }
        return hits;
    }

    /**
     * RRF (Reciprocal Rank Fusion) 倒数排名融合纯函数：
     * score(d) = Σ 1 / (k + rank_i(d))
     */
    public static List<SearchHit> fuseWithRrf(
            List<CandidateRow> vectorRows,
            List<CandidateRow> keywordRows,
            int rrfK,
            int topK
    ) {
        Map<Long, RrfAccumulator> map = new LinkedHashMap<>();

        for (int i = 0; i < vectorRows.size(); i++) {
            CandidateRow row = vectorRows.get(i);
            int rank = i + 1;
            RrfAccumulator acc = map.computeIfAbsent(row.chunkId(), id -> new RrfAccumulator(row));
            acc.vectorRank = rank;
            acc.rrfScore += 1.0 / (rrfK + rank);
        }

        for (int i = 0; i < keywordRows.size(); i++) {
            CandidateRow row = keywordRows.get(i);
            int rank = i + 1;
            RrfAccumulator acc = map.computeIfAbsent(row.chunkId(), id -> new RrfAccumulator(row));
            acc.keywordRank = rank;
            acc.rrfScore += 1.0 / (rrfK + rank);
        }

        List<RrfAccumulator> sorted = map.values().stream()
                .sorted(Comparator.comparingDouble((RrfAccumulator a) -> a.rrfScore).reversed())
                .limit(topK)
                .toList();

        List<SearchHit> hits = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            RrfAccumulator acc = sorted.get(i);
            CandidateRow r = acc.row;
            hits.add(new SearchHit(
                    "[Ref#" + (i + 1) + "]",
                    r.chunkId(),
                    r.docId(),
                    r.docTitle(),
                    r.visibilityRole(),
                    r.chunkIndex(),
                    r.content(),
                    round4(acc.rrfScore),
                    acc.vectorRank,
                    acc.keywordRank
            ));
        }
        return hits;
    }

    static String extractCodeToken(String query) {
        Matcher m = CODE_TOKEN_PATTERN.matcher(query);
        return m.find() ? m.group() : "";
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    public record CandidateRow(
            long chunkId,
            long docId,
            String docTitle,
            String visibilityRole,
            int chunkIndex,
            String content,
            double score
    ) {
    }

    private static final class RrfAccumulator {
        final CandidateRow row;
        double rrfScore = 0.0;
        Integer vectorRank;
        Integer keywordRank;

        RrfAccumulator(CandidateRow row) {
            this.row = row;
        }
    }
}

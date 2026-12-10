package com.smartdesk.agent.rag.pipeline;

import com.smartdesk.agent.config.RabbitMqConfig;
import com.smartdesk.agent.rag.chunking.MarkdownHeadingChunker;
import com.smartdesk.agent.rag.embedding.EmbeddingGateway;
import com.smartdesk.agent.rag.model.KbDtos.CreateDocumentRequest;
import com.smartdesk.agent.rag.model.KbDtos.DocumentSummary;
import com.smartdesk.agent.rag.model.KbDtos.IngestMessage;
import com.smartdesk.agent.rag.model.VisibilityRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 文档入库与异步切片编排服务：
 * - 写入 kb_document 后通过 RabbitMQ 异步解耦切片与向量化
 * - 消费端与同步重跑共用同一套 Redisson 分布式锁 + 事务幂等重建切片逻辑
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentIngestService {

    private final JdbcClient jdbcClient;
    private final RabbitTemplate rabbitTemplate;
    private final RedissonClient redissonClient;
    private final MarkdownHeadingChunker chunker;
    private final EmbeddingGateway embeddingGateway;
    private final TransactionTemplate transactionTemplate;

    /**
     * 提交新文档并异步投递至 RabbitMQ 切片队列
     */
    public DocumentSummary submitAsync(CreateDocumentRequest req, boolean forceFailForTest) {
        String tenantId = req.resolvedTenantId();
        VisibilityRole role = req.resolvedVisibilityRole();
        String sourceType = req.resolvedSourceType();

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                        INSERT INTO kb_document (tenant_id, title, source_type, visibility_role, raw_content, parse_status)
                        VALUES (:tenantId, :title, :sourceType, :visibilityRole, :rawContent, 'PENDING')
                        RETURNING id
                        """)
                .param("tenantId", tenantId)
                .param("title", req.title().trim())
                .param("sourceType", sourceType)
                .param("visibilityRole", role.name())
                .param("rawContent", req.content())
                .update(keyHolder);

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to retrieve generated kb_document id");
        }
        long docId = key.longValue();

        rabbitTemplate.convertAndSend(
                RabbitMqConfig.KB_EXCHANGE,
                RabbitMqConfig.KB_INGEST_ROUTING_KEY,
                new IngestMessage(docId, tenantId, forceFailForTest)
        );
        log.info("Submitted document docId={} tenant={} role={} to RabbitMQ ingest queue", docId, tenantId, role);

        return getDocument(docId).orElseThrow();
    }

    /**
     * 核心解析与向量入库逻辑（带 Redisson 文档级分布式锁 + 幂等清理旧分片 + 事务落库）
     */
    public int processDocument(long docId, String tenantId) {
        String lockKey = "smartdesk:lock:kb:ingest:" + docId;
        RLock lock = redissonClient.getLock(lockKey);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(3, 60, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("Document ingest lock busy for docId=" + docId);
            }

            DocRecord doc = jdbcClient.sql("""
                            SELECT id, tenant_id, title, visibility_role, raw_content
                            FROM kb_document
                            WHERE id = :docId AND tenant_id = :tenantId
                            """)
                    .param("docId", docId)
                    .param("tenantId", tenantId)
                    .query((rs, rowNum) -> new DocRecord(
                            rs.getLong("id"),
                            rs.getString("tenant_id"),
                            rs.getString("title"),
                            rs.getString("visibility_role"),
                            rs.getString("raw_content")
                    ))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Document not found: docId=" + docId));

            jdbcClient.sql("UPDATE kb_document SET parse_status = 'PROCESSING', error_msg = NULL, updated_at = NOW() WHERE id = :docId")
                    .param("docId", docId)
                    .update();

            List<String> chunks = chunker.chunk(doc.title(), doc.rawContent());
            if (chunks.isEmpty()) {
                throw new IllegalArgumentException("Document produced 0 chunks: docId=" + docId);
            }

            List<float[]> vectors = embeddingGateway.embedBatch(chunks);

            // 事务内幂等覆盖旧分片并更新文档为 READY
            transactionTemplate.executeWithoutResult(status -> {
                jdbcClient.sql("DELETE FROM kb_chunk WHERE doc_id = :docId")
                        .param("docId", docId)
                        .update();

                for (int i = 0; i < chunks.size(); i++) {
                    String content = chunks.get(i);
                    String vectorLiteral = EmbeddingGateway.toPgVectorLiteral(vectors.get(i));
                    jdbcClient.sql("""
                                    INSERT INTO kb_chunk (doc_id, tenant_id, visibility_role, chunk_index, content, token_count, embedding)
                                    VALUES (:docId, :tenantId, :visibilityRole, :chunkIndex, :content, :tokenCount, CAST(:embedding AS vector))
                                    """)
                            .param("docId", doc.id())
                            .param("tenantId", doc.tenantId())
                            .param("visibilityRole", doc.visibilityRole())
                            .param("chunkIndex", i)
                            .param("content", content)
                            .param("tokenCount", estimateTokens(content))
                            .param("embedding", vectorLiteral)
                            .update();
                }

                jdbcClient.sql("""
                                UPDATE kb_document
                                SET parse_status = 'READY', chunk_count = :chunkCount, error_msg = NULL, updated_at = NOW()
                                WHERE id = :docId
                                """)
                        .param("chunkCount", chunks.size())
                        .param("docId", docId)
                        .update();
            });

            log.info("Processed document docId={} title='{}' role={} chunks={} mode={}",
                    doc.id(), doc.title(), doc.visibilityRole(), chunks.size(), embeddingGateway.mode());
            return chunks.size();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while acquiring ingest lock for docId=" + docId, e);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public void markDocumentFailed(long docId, String errorMsg) {
        String truncated = errorMsg == null ? "Unknown ingest error"
                : (errorMsg.length() > 500 ? errorMsg.substring(0, 500) : errorMsg);
        jdbcClient.sql("""
                        UPDATE kb_document
                        SET parse_status = 'FAILED', error_msg = :errorMsg, updated_at = NOW()
                        WHERE id = :docId
                        """)
                .param("errorMsg", truncated)
                .param("docId", docId)
                .update();
    }

    public List<DocumentSummary> listDocuments(String tenantId) {
        String resolvedTenant = (tenantId == null || tenantId.isBlank()) ? "demo_tenant" : tenantId.trim();
        return jdbcClient.sql("""
                        SELECT id, tenant_id, title, source_type, visibility_role, parse_status, chunk_count, error_msg, created_at, updated_at
                        FROM kb_document
                        WHERE tenant_id = :tenantId
                        ORDER BY id DESC
                        """)
                .param("tenantId", resolvedTenant)
                .query((rs, rowNum) -> new DocumentSummary(
                        rs.getLong("id"),
                        rs.getString("tenant_id"),
                        rs.getString("title"),
                        rs.getString("source_type"),
                        rs.getString("visibility_role"),
                        rs.getString("parse_status"),
                        rs.getInt("chunk_count"),
                        rs.getString("error_msg"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)
                ))
                .list();
    }

    public Optional<DocumentSummary> getDocument(long docId) {
        return jdbcClient.sql("""
                        SELECT id, tenant_id, title, source_type, visibility_role, parse_status, chunk_count, error_msg, created_at, updated_at
                        FROM kb_document
                        WHERE id = :docId
                        """)
                .param("docId", docId)
                .query((rs, rowNum) -> new DocumentSummary(
                        rs.getLong("id"),
                        rs.getString("tenant_id"),
                        rs.getString("title"),
                        rs.getString("source_type"),
                        rs.getString("visibility_role"),
                        rs.getString("parse_status"),
                        rs.getInt("chunk_count"),
                        rs.getString("error_msg"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)
                ))
                .optional();
    }

    private int estimateTokens(String text) {
        // 粗略估算中英文混合 Token 数，避免引入额外 Tokenizer 重量级依赖
        return Math.max(1, (int) Math.ceil(text.length() * 0.7));
    }

    private record DocRecord(long id, String tenantId, String title, String visibilityRole, String rawContent) {
    }
}

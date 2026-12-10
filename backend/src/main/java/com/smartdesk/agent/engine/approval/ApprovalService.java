package com.smartdesk.agent.engine.approval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalDecisionRequest;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalDecisionResponse;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalSummary;
import com.smartdesk.agent.engine.model.EngineDtos.ChatMessageRecord;
import com.smartdesk.agent.engine.model.EngineDtos.SessionState;
import com.smartdesk.agent.engine.model.EngineDtos.ToolExecResult;
import com.smartdesk.agent.engine.session.SessionMemoryService;
import com.smartdesk.agent.engine.tool.OrderBizToolService;
import com.smartdesk.agent.engine.trace.TraceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 高危操作人机协同（Human-in-the-loop）审批、Checkpoint 挂起与断点续跑引擎：
 * - 挂起防重：SHA-256 业务幂等键 + Redisson 锁 + PostgreSQL UNIQUE(idempotency_key)
 * - 审批执行防重：Redisson 分布式锁 + PostgreSQL 事务内 CAS 原子更新 (WHERE status = 'PENDING')，
 *   确保 100 并发同时点击审批时，底层资金/改址写操作严格仅执行 1 次！
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final JdbcClient jdbcClient;
    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final OrderBizToolService toolService;
    private final SessionMemoryService sessionMemoryService;
    private final TraceService traceService;

    /**
     * 挂起高危工具并保存执行快照 (Checkpoint)
     */
    public ApprovalSummary suspendForApproval(
            String tenantId,
            String sessionId,
            String turnId,
            String userId,
            String toolName,
            Map<String, Object> toolArgs,
            String riskReason,
            String originalQuery
    ) {
        String idempotencyKey = buildIdempotencyKey(tenantId, sessionId, toolName, toolArgs);
        String lockKey = "smartdesk:lock:approval:create:" + idempotencyKey;
        RLock lock = redissonClient.getLock(lockKey);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(3, 15, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("Approval creation lock busy");
            }

            // 幂等检查：相同会话相同参数的待审批单已存在则直接复用，防止大模型重试重复弹窗
            Optional<ApprovalSummary> existing = findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                log.info("Idempotent hit on existing approvalId={} status={}", existing.get().approvalId(), existing.get().status());
                return existing.get();
            }

            String approvalId = "apr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            Map<String, Object> checkpoint = new LinkedHashMap<>();
            checkpoint.put("turnId", turnId);
            checkpoint.put("userId", userId);
            checkpoint.put("originalQuery", originalQuery);
            checkpoint.put("toolName", toolName);
            checkpoint.put("toolArgs", toolArgs);

            try {
                jdbcClient.sql("""
                                INSERT INTO agent_approval (
                                    approval_id, session_id, tenant_id, idempotency_key,
                                    tool_name, tool_args, checkpoint_context, risk_reason, status
                                ) VALUES (
                                    :approvalId, :sessionId, :tenantId, :idempotencyKey,
                                    :toolName, CAST(:toolArgs AS jsonb), CAST(:checkpoint AS jsonb), :riskReason, 'PENDING'
                                )
                                """)
                        .param("approvalId", approvalId)
                        .param("sessionId", sessionId)
                        .param("tenantId", tenantId)
                        .param("idempotencyKey", idempotencyKey)
                        .param("toolName", toolName)
                        .param("toolArgs", toJson(toolArgs))
                        .param("checkpoint", toJson(checkpoint))
                        .param("riskReason", riskReason)
                        .update();
            } catch (DataIntegrityViolationException dup) {
                // 数据库 UNIQUE(idempotency_key) 最终兜底
                return findByIdempotencyKey(idempotencyKey).orElseThrow(() -> dup);
            }

            sessionMemoryService.transitionState(sessionId, SessionState.WAITING_APPROVAL, "ActionAgent", false);
            return getApproval(approvalId).orElseThrow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating approval", e);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 人工审批决策 + 高并发幂等防重 + 断点续跑恢复会话
     */
    public ApprovalDecisionResponse decide(String approvalId, ApprovalDecisionRequest req) {
        long startNs = System.nanoTime();
        String decision = req.decision().trim().toUpperCase();
        boolean approve;
        if ("APPROVE".equals(decision) || "APPROVED".equals(decision)) {
            approve = true;
        } else if ("REJECT".equals(decision) || "REJECTED".equals(decision)) {
            approve = false;
        } else {
            throw new IllegalArgumentException("Invalid decision: " + req.decision() + " (expected APPROVE or REJECT)");
        }

        String lockKey = "smartdesk:lock:approval:decide:" + approvalId;
        RLock lock = redissonClient.getLock(lockKey);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(5, 30, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("Approval decision lock busy for approvalId=" + approvalId);
            }

            // 事务内原子抢占 PENDING 状态，彻底杜绝并发重复执行写操作
            DecisionTxOutcome outcome = transactionTemplate.execute(status -> {
                ApprovalFullRecord record = findFullRecord(approvalId)
                        .orElseThrow(() -> new IllegalArgumentException("Approval not found: " + approvalId));

                if (!"PENDING".equalsIgnoreCase(record.status())) {
                    return new DecisionTxOutcome(record, false, true, null);
                }

                String nextStatus = approve ? "APPROVED" : "REJECTED";
                int updated = jdbcClient.sql("""
                                UPDATE agent_approval
                                SET status = :nextStatus,
                                    reviewer_id = :reviewerId,
                                    review_comment = :comment,
                                    updated_at = NOW()
                                WHERE approval_id = :approvalId AND status = 'PENDING'
                                """)
                        .param("nextStatus", nextStatus)
                        .param("reviewerId", req.resolvedReviewer())
                        .param("comment", req.resolvedComment())
                        .param("approvalId", approvalId)
                        .update();

                if (updated == 0) {
                    ApprovalFullRecord latest = findFullRecord(approvalId).orElse(record);
                    return new DecisionTxOutcome(latest, false, true, null);
                }

                if (!approve) {
                    Map<String, Object> rejectData = Map.of(
                            "rejected", true,
                            "reviewerId", req.resolvedReviewer(),
                            "comment", req.resolvedComment()
                    );
                    jdbcClient.sql("""
                                    UPDATE agent_approval
                                    SET exec_result = CAST(:execResult AS jsonb), updated_at = NOW()
                                    WHERE approval_id = :approvalId
                                    """)
                            .param("execResult", toJson(rejectData))
                            .param("approvalId", approvalId)
                            .update();
                    return new DecisionTxOutcome(record, true, false,
                            new ToolExecResult(record.toolName(), toolService.riskLevelOf(record.toolName()),
                                    false, buildRejectedReply(record, req.resolvedComment()), rejectData));
                }

                // 审批通过：从 Checkpoint 恢复上下文并执行真实高危写工具
                String userId = String.valueOf(record.checkpointContext().getOrDefault("userId", "u_1001"));
                ToolExecResult execResult = toolService.executeApprovedHighRiskTool(
                        record.toolName(), record.toolArgs(), record.tenantId(), record.sessionId(), userId
                );

                Map<String, Object> resultPayload = new LinkedHashMap<>(execResult.data());
                resultPayload.put("success", execResult.success());
                resultPayload.put("summary", execResult.summary());

                jdbcClient.sql("""
                                UPDATE agent_approval
                                SET status = 'EXECUTED',
                                    exec_result = CAST(:execResult AS jsonb),
                                    updated_at = NOW()
                                WHERE approval_id = :approvalId
                                """)
                        .param("execResult", toJson(resultPayload))
                        .param("approvalId", approvalId)
                        .update();

                return new DecisionTxOutcome(record, true, false, execResult);
            });

            if (outcome == null) {
                throw new IllegalStateException("Unexpected null transaction outcome");
            }

            ApprovalFullRecord rec = outcome.record();
            if (outcome.duplicate()) {
                return new ApprovalDecisionResponse(
                        approvalId,
                        rec.sessionId(),
                        rec.status(),
                        false,
                        true,
                        "该审批单已由其他请求处理完成（幂等防重拦截），当前状态：" + rec.status(),
                        rec.execResult()
                );
            }

            // 断点续跑：恢复会话状态 WAITING_APPROVAL -> RESUMED -> COMPLETED，写入续跑回复并实时推流通知左侧用户端
            String resumedReply = outcome.execResult().summary();
            String turnId = String.valueOf(rec.checkpointContext().getOrDefault("turnId", "resume_" + approvalId));

            sessionMemoryService.transitionState(rec.sessionId(), SessionState.RESUMED, "ActionAgent", false);
            ChatMessageRecord resumeMsg = new ChatMessageRecord(
                    turnId,
                    "assistant",
                    resumedReply,
                    "ActionAgent(Resumed)",
                    approvalId,
                    Instant.now().toEpochMilli()
            );
            sessionMemoryService.appendMessage(rec.sessionId(), resumeMsg);
            sessionMemoryService.transitionState(rec.sessionId(), SessionState.COMPLETED, "ActionAgent", false);

            long latencyMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            traceService.recordSpan(
                    rec.sessionId(),
                    turnId,
                    null,
                    "APPROVAL",
                    approve ? "HumanApprovalAndResume:" + rec.toolName() : "HumanApprovalRejected:" + rec.toolName(),
                    Map.of(
                            "approvalId", approvalId,
                            "decision", decision,
                            "reviewerId", req.resolvedReviewer(),
                            "toolArgs", rec.toolArgs()
                    ),
                    Map.of(
                            "finalStatus", approve ? "EXECUTED" : "REJECTED",
                            "resumedReply", resumedReply,
                            "execData", outcome.execResult().data()
                    ),
                    latencyMs,
                    null,
                    0,
                    0,
                    "OK"
            );

            // 广播给订阅了该 sessionId 的左侧演示台
            sessionMemoryService.publishSessionEvent(rec.sessionId(), "approval_resolved", Map.of(
                    "approvalId", approvalId,
                    "status", approve ? "EXECUTED" : "REJECTED",
                    "message", resumeMsg
            ));

            return new ApprovalDecisionResponse(
                    approvalId,
                    rec.sessionId(),
                    approve ? "EXECUTED" : "REJECTED",
                    true,
                    false,
                    resumedReply,
                    outcome.execResult().data()
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while deciding approval=" + approvalId, e);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public List<ApprovalSummary> listApprovals(String tenantId, String statusFilter) {
        String tenant = (tenantId == null || tenantId.isBlank()) ? "demo_tenant" : tenantId.trim();
        if (statusFilter != null && !statusFilter.isBlank()) {
            return jdbcClient.sql("""
                            SELECT approval_id, session_id, tenant_id, idempotency_key, tool_name,
                                   tool_args::text AS tool_args_json, risk_reason, status, reviewer_id,
                                   review_comment, exec_result::text AS exec_result_json, created_at, updated_at
                            FROM agent_approval
                            WHERE tenant_id = :tenantId AND status = :status
                            ORDER BY created_at DESC
                            LIMIT 50
                            """)
                    .param("tenantId", tenant)
                    .param("status", statusFilter.trim().toUpperCase())
                    .query(this::mapSummary)
                    .list();
        }
        return jdbcClient.sql("""
                        SELECT approval_id, session_id, tenant_id, idempotency_key, tool_name,
                               tool_args::text AS tool_args_json, risk_reason, status, reviewer_id,
                               review_comment, exec_result::text AS exec_result_json, created_at, updated_at
                        FROM agent_approval
                        WHERE tenant_id = :tenantId
                        ORDER BY created_at DESC
                        LIMIT 50
                        """)
                .param("tenantId", tenant)
                .query(this::mapSummary)
                .list();
    }

    public Optional<ApprovalSummary> getApproval(String approvalId) {
        return jdbcClient.sql("""
                        SELECT approval_id, session_id, tenant_id, idempotency_key, tool_name,
                               tool_args::text AS tool_args_json, risk_reason, status, reviewer_id,
                               review_comment, exec_result::text AS exec_result_json, created_at, updated_at
                        FROM agent_approval
                        WHERE approval_id = :approvalId
                        """)
                .param("approvalId", approvalId)
                .query(this::mapSummary)
                .optional();
    }

    private Optional<ApprovalSummary> findByIdempotencyKey(String key) {
        return jdbcClient.sql("""
                        SELECT approval_id, session_id, tenant_id, idempotency_key, tool_name,
                               tool_args::text AS tool_args_json, risk_reason, status, reviewer_id,
                               review_comment, exec_result::text AS exec_result_json, created_at, updated_at
                        FROM agent_approval
                        WHERE idempotency_key = :key
                        """)
                .param("key", key)
                .query(this::mapSummary)
                .optional();
    }

    private Optional<ApprovalFullRecord> findFullRecord(String approvalId) {
        return jdbcClient.sql("""
                        SELECT approval_id, session_id, tenant_id, idempotency_key, tool_name,
                               tool_args::text AS tool_args_json,
                               checkpoint_context::text AS checkpoint_json,
                               risk_reason, status,
                               exec_result::text AS exec_result_json
                        FROM agent_approval
                        WHERE approval_id = :approvalId
                        """)
                .param("approvalId", approvalId)
                .query((rs, rowNum) -> new ApprovalFullRecord(
                        rs.getString("approval_id"),
                        rs.getString("session_id"),
                        rs.getString("tenant_id"),
                        rs.getString("idempotency_key"),
                        rs.getString("tool_name"),
                        fromJson(rs.getString("tool_args_json")),
                        fromJson(rs.getString("checkpoint_json")),
                        rs.getString("risk_reason"),
                        rs.getString("status"),
                        fromJson(rs.getString("exec_result_json"))
                ))
                .optional();
    }

    private ApprovalSummary mapSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new ApprovalSummary(
                rs.getString("approval_id"),
                rs.getString("session_id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("tool_name"),
                fromJson(rs.getString("tool_args_json")),
                rs.getString("risk_reason"),
                rs.getString("status"),
                rs.getString("reviewer_id"),
                rs.getString("review_comment"),
                fromJson(rs.getString("exec_result_json")),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)
        );
    }

    private String buildRejectedReply(ApprovalFullRecord record, String comment) {
        String note = (comment == null || comment.isBlank()) ? "未通过人工风控复核" : comment;
        return String.format("您好，您针对【%s】提交的高危操作申请已被值班主管驳回，原因：%s。如有疑问可随时联系人工客服进一步沟通。",
                record.toolName(), note);
    }

    public static String buildIdempotencyKey(String tenantId, String sessionId, String toolName, Map<String, Object> args) {
        TreeMap<String, Object> sortedArgs = new TreeMap<>(args == null ? Map.of() : args);
        String raw = tenantId + "|" + sessionId + "|" + toolName + "|" + sortedArgs;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return "idem_" + HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (Exception ex) {
            return "idem_" + Integer.toHexString(raw.hashCode());
        }
    }

    private String toJson(Map<String, Object> map) {
        if (map == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private record ApprovalFullRecord(
            String approvalId,
            String sessionId,
            String tenantId,
            String idempotencyKey,
            String toolName,
            Map<String, Object> toolArgs,
            Map<String, Object> checkpointContext,
            String riskReason,
            String status,
            Map<String, Object> execResult
    ) {
    }

    private record DecisionTxOutcome(
            ApprovalFullRecord record,
            boolean executedNow,
            boolean duplicate,
            ToolExecResult execResult
    ) {
    }
}

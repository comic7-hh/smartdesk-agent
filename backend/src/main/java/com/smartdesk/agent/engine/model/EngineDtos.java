package com.smartdesk.agent.engine.model;

import com.smartdesk.agent.rag.model.VisibilityRole;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 阶段 3 Multi-Agent 编排引擎、状态机、安全护栏、审批断点与 Trace 统一模型
 */
public final class EngineDtos {

    private EngineDtos() {
    }

    public enum SessionState {
        INIT,
        ROUTING,
        EXECUTING,
        WAITING_APPROVAL,
        RESUMED,
        COMPLETED,
        FAILED
    }

    public enum AgentIntent {
        POLICY_QA,         // 政策/规则知识库咨询 -> KnowledgeAgent
        ORDER_QUERY,       // 订单/物流只读查询 -> ActionAgent (READ_ONLY)
        CREATE_TICKET,     // 创建常规售后工单 -> ActionAgent (READ_ONLY)
        APPLY_REFUND,      // 发起退款 -> ActionAgent (HIGH_RISK_WRITE -> HITL审批)
        MODIFY_ADDRESS,    // 修改收货地址 -> ActionAgent (HIGH_RISK_WRITE -> HITL审批)
        GENERAL_CHAT       // 通用兜底问答
    }

    public enum ToolRiskLevel {
        READ_ONLY,
        HIGH_RISK_WRITE
    }

    public record ChatRequest(
            String sessionId,
            String tenantId,
            String userId,
            String userRole,
            @NotBlank(message = "消息内容不能为空") String message
    ) {
        public String resolvedTenantId() {
            return (tenantId == null || tenantId.isBlank()) ? "demo_tenant" : tenantId.trim();
        }

        public String resolvedUserId() {
            return (userId == null || userId.isBlank()) ? "u_1001" : userId.trim();
        }

        public VisibilityRole resolvedUserRole() {
            return VisibilityRole.fromStringOrDefault(userRole, VisibilityRole.CUSTOMER);
        }
    }

    public record ChatMessageRecord(
            String turnId,
            String role,       // user / assistant / system
            String content,
            String agentName,
            String approvalId,
            long timestamp
    ) {
    }

    public record RouteDecision(
            AgentIntent intent,
            String targetAgent,
            String orderNo,
            String newAddress,
            String reason,
            double confidence
    ) {
    }

    public record ToolExecResult(
            String toolName,
            ToolRiskLevel riskLevel,
            boolean success,
            String summary,
            Map<String, Object> data
    ) {
    }

    public record ApprovalSummary(
            String approvalId,
            String sessionId,
            String tenantId,
            String idempotencyKey,
            String toolName,
            Map<String, Object> toolArgs,
            String riskReason,
            String status,
            String reviewerId,
            String reviewComment,
            Map<String, Object> execResult,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record ApprovalDecisionRequest(
            @NotBlank(message = "审批动作不能为空 (APPROVE / REJECT)") String decision,
            String reviewerId,
            String comment
    ) {
        public String resolvedReviewer() {
            return (reviewerId == null || reviewerId.isBlank()) ? "supervisor_01" : reviewerId.trim();
        }

        public String resolvedComment() {
            return comment == null ? "" : comment.trim();
        }
    }

    public record ApprovalDecisionResponse(
            String approvalId,
            String sessionId,
            String status,
            boolean executedNow,
            boolean idempotentDuplicate,
            String resumedReply,
            Map<String, Object> execResult
    ) {
    }

    public record TraceSpanRecord(
            String spanId,
            String sessionId,
            String turnId,
            String parentSpanId,
            String spanType,
            String name,
            Map<String, Object> inputPayload,
            Map<String, Object> outputPayload,
            long latencyMs,
            Long ttftMs,
            int promptTokens,
            int completionTokens,
            String status,
            OffsetDateTime createdAt
    ) {
    }

    public record SessionSnapshot(
            String sessionId,
            String tenantId,
            String userId,
            String userRole,
            String state,
            String currentAgent,
            int turnCount,
            List<ChatMessageRecord> messages
    ) {
    }

    public record OrderView(
            String orderNo,
            String userId,
            String productName,
            BigDecimal amount,
            String status,
            String shippingAddress,
            String logisticsNo,
            OffsetDateTime updatedAt
    ) {
    }

    public record TicketView(
            String ticketNo,
            String sessionId,
            String orderNo,
            String userId,
            String ticketType,
            String priority,
            String status,
            String summary,
            OffsetDateTime createdAt
    ) {
    }
}

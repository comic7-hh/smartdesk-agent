package com.smartdesk.agent.engine.orchestrator;

import com.smartdesk.agent.engine.approval.ApprovalService;
import com.smartdesk.agent.engine.llm.LlmGateway;
import com.smartdesk.agent.engine.llm.LlmGateway.LlmStreamResult;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalSummary;
import com.smartdesk.agent.engine.model.EngineDtos.OrderView;
import com.smartdesk.agent.engine.model.EngineDtos.RouteDecision;
import com.smartdesk.agent.engine.model.EngineDtos.ToolExecResult;
import com.smartdesk.agent.engine.tool.OrderBizToolService;
import com.smartdesk.agent.engine.trace.TraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 业务执行智能体 (ActionAgent)：
 * - READ_ONLY 工具直接执行并通过 LLM 生成自然回复
 * - HIGH_RISK_WRITE 工具触发安全拦截，持久化 Checkpoint 并挂起等待人工审批
 */
@Component
@RequiredArgsConstructor
public class ActionAgent {

    private final OrderBizToolService toolService;
    private final ApprovalService approvalService;
    private final LlmGateway llmGateway;
    private final TraceService traceService;

    public ActionOutcome handle(
            String sessionId,
            String turnId,
            String tenantId,
            String userId,
            String originalQuery,
            String maskedQuery,
            RouteDecision route,
            Consumer<String> onToken,
            Consumer<Map<String, Object>> onTraceEvent,
            Consumer<ApprovalSummary> onApprovalRequired
    ) {
        return switch (route.intent()) {
            case ORDER_QUERY -> handleOrderQuery(sessionId, turnId, tenantId, userId, maskedQuery, route, onToken, onTraceEvent);
            case CREATE_TICKET -> handleCreateTicket(sessionId, turnId, tenantId, userId, originalQuery, maskedQuery, route, onToken, onTraceEvent);
            case APPLY_REFUND -> handleHighRiskRefund(sessionId, turnId, tenantId, userId, originalQuery, route, onToken, onTraceEvent, onApprovalRequired);
            case MODIFY_ADDRESS -> handleHighRiskModifyAddress(sessionId, turnId, tenantId, userId, originalQuery, route, onToken, onTraceEvent, onApprovalRequired);
            default -> throw new IllegalArgumentException("ActionAgent does not support intent: " + route.intent());
        };
    }

    private ActionOutcome handleOrderQuery(
            String sessionId, String turnId, String tenantId, String userId,
            String maskedQuery, RouteDecision route,
            Consumer<String> onToken, Consumer<Map<String, Object>> onTraceEvent
    ) {
        long t0 = System.nanoTime();
        ToolExecResult toolRes = toolService.queryOrder(tenantId, userId, route.orderNo());
        long toolMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

        traceService.recordSpan(
                sessionId, turnId, null, "TOOL", "query_order[READ_ONLY]",
                Map.of("userId", userId, "orderNo", route.orderNo() == null ? "" : route.orderNo()),
                Map.of("success", toolRes.success(), "summary", toolRes.summary()),
                toolMs, null, 0, 0, toolRes.success() ? "OK" : "ERROR"
        );
        onTraceEvent.accept(Map.of("spanType", "TOOL", "name", "query_order[READ_ONLY]", "latencyMs", toolMs, "success", toolRes.success()));

        LlmStreamResult llmRes = llmGateway.streamAnswer(
                "你是智能客服，请根据工具查询到的订单数据简洁准确回复用户：\n" + toolRes.summary(),
                maskedQuery,
                toolRes.summary(),
                onToken
        );
        recordLlmSpan(sessionId, turnId, "ActionAgentStream:query_order", maskedQuery, llmRes, onTraceEvent);
        return new ActionOutcome(llmRes.content(), null, false);
    }

    private ActionOutcome handleCreateTicket(
            String sessionId, String turnId, String tenantId, String userId,
            String originalQuery, String maskedQuery, RouteDecision route,
            Consumer<String> onToken, Consumer<Map<String, Object>> onTraceEvent
    ) {
        long t0 = System.nanoTime();
        ToolExecResult toolRes = toolService.createTicket(
                tenantId, sessionId, userId, route.orderNo(), "GENERAL", "NORMAL", originalQuery
        );
        long toolMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

        traceService.recordSpan(
                sessionId, turnId, null, "TOOL", "create_ticket[READ_ONLY]",
                Map.of("userId", userId, "orderNo", route.orderNo() == null ? "" : route.orderNo()),
                toolRes.data(),
                toolMs, null, 0, 0, "OK"
        );
        onTraceEvent.accept(Map.of("spanType", "TOOL", "name", "create_ticket[READ_ONLY]", "latencyMs", toolMs, "data", toolRes.data()));

        LlmStreamResult llmRes = llmGateway.streamAnswer(
                "请向用户确认已创建售后工单：" + toolRes.summary(),
                maskedQuery,
                toolRes.summary(),
                onToken
        );
        recordLlmSpan(sessionId, turnId, "ActionAgentStream:create_ticket", maskedQuery, llmRes, onTraceEvent);
        return new ActionOutcome(llmRes.content(), null, false);
    }

    private ActionOutcome handleHighRiskRefund(
            String sessionId, String turnId, String tenantId, String userId,
            String originalQuery, RouteDecision route,
            Consumer<String> onToken, Consumer<Map<String, Object>> onTraceEvent,
            Consumer<ApprovalSummary> onApprovalRequired
    ) {
        String orderNo = resolveOrderNoOrFallback(tenantId, userId, route.orderNo());
        if (orderNo == null) {
            String tip = "为您办理退款前需要确认具体订单编号（例如 ORD-20261201-001），请提供您需要退款的订单号。";
            LlmStreamResult llmRes = llmGateway.streamAnswer("提示用户补充订单号", originalQuery, tip, onToken);
            recordLlmSpan(sessionId, turnId, "ActionAgentClarify:refund", originalQuery, llmRes, onTraceEvent);
            return new ActionOutcome(llmRes.content(), null, false);
        }

        OrderView order = toolService.findOrderByNo(tenantId, orderNo).orElse(null);
        if (order == null) {
            String tip = "未查询到订单号 " + orderNo + "，无法发起退款审批，请核对订单号后重试。";
            LlmStreamResult llmRes = llmGateway.streamAnswer("订单不存在", originalQuery, tip, onToken);
            return new ActionOutcome(llmRes.content(), null, false);
        }

        Map<String, Object> toolArgs = new LinkedHashMap<>();
        toolArgs.put("orderNo", order.orderNo());
        toolArgs.put("productName", order.productName());
        toolArgs.put("amount", order.amount());
        toolArgs.put("reason", originalQuery);

        String riskReason = String.format("涉及资金退款写操作（订单 %s，金额 ¥%s），命中高危风控红线，须经值班主管人工审批后方可断点续跑执行",
                order.orderNo(), order.amount());

        long t0 = System.nanoTime();
        ApprovalSummary approval = approvalService.suspendForApproval(
                tenantId, sessionId, turnId, userId,
                OrderBizToolService.TOOL_APPLY_REFUND, toolArgs, riskReason, originalQuery
        );
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

        traceService.recordSpan(
                sessionId, turnId, null, "APPROVAL", "SuspendHighRiskTool:apply_refund",
                toolArgs,
                Map.of("approvalId", approval.approvalId(), "idempotencyKey", approval.idempotencyKey(), "status", approval.status()),
                ms, null, 0, 0, "WAITING"
        );
        onTraceEvent.accept(Map.of(
                "spanType", "APPROVAL",
                "name", "SuspendHighRiskTool:apply_refund",
                "approvalId", approval.approvalId(),
                "status", "WAITING_APPROVAL"
        ));
        onApprovalRequired.accept(approval);

        String waitDraft = String.format(
                "已受理您对订单 %s（%s，¥%s）的退款申请。\n"
                        + "由于该操作属于【高危资金写操作】，系统已触发人机协同安全拦截并保存断点快照（审批单号：%s）。\n"
                        + "请在右侧值班主管审批台点击【批准】或【驳回】，审批完成后我将自动断点续跑并同步最终结果。",
                order.orderNo(), order.productName(), order.amount(), approval.approvalId()
        );
        LlmStreamResult llmRes = llmGateway.streamAnswer("告知用户高危操作已进入审批等待", originalQuery, waitDraft, onToken);
        recordLlmSpan(sessionId, turnId, "ActionAgentSuspendNotice", originalQuery, llmRes, onTraceEvent);
        return new ActionOutcome(llmRes.content(), approval, true);
    }

    private ActionOutcome handleHighRiskModifyAddress(
            String sessionId, String turnId, String tenantId, String userId,
            String originalQuery, RouteDecision route,
            Consumer<String> onToken, Consumer<Map<String, Object>> onTraceEvent,
            Consumer<ApprovalSummary> onApprovalRequired
    ) {
        String orderNo = resolveOrderNoOrFallback(tenantId, userId, route.orderNo());
        String newAddress = route.newAddress();
        if (orderNo == null || newAddress == null || newAddress.isBlank()) {
            String tip = "修改收货地址需要明确【订单号】和【新收货地址】，例如：“把订单 ORD-20261205-002 的收货地址改为湖南省长沙市雨花区韶山中路88号”。";
            LlmStreamResult llmRes = llmGateway.streamAnswer("提示用户补充订单号与新地址", originalQuery, tip, onToken);
            return new ActionOutcome(llmRes.content(), null, false);
        }

        OrderView order = toolService.findOrderByNo(tenantId, orderNo).orElse(null);
        if (order == null) {
            String tip = "未查询到订单号 " + orderNo + "，请核对订单编号。";
            LlmStreamResult llmRes = llmGateway.streamAnswer("订单不存在", originalQuery, tip, onToken);
            return new ActionOutcome(llmRes.content(), null, false);
        }

        Map<String, Object> toolArgs = new LinkedHashMap<>();
        toolArgs.put("orderNo", order.orderNo());
        toolArgs.put("oldAddress", order.shippingAddress());
        toolArgs.put("newAddress", newAddress);

        String riskReason = String.format("涉及订单 %s 核心履约收货地址修改（当前状态：%s），须经人工复核防账号盗刷篡改",
                order.orderNo(), OrderBizToolService.translateOrderStatus(order.status()));

        long t0 = System.nanoTime();
        ApprovalSummary approval = approvalService.suspendForApproval(
                tenantId, sessionId, turnId, userId,
                OrderBizToolService.TOOL_MODIFY_ADDRESS, toolArgs, riskReason, originalQuery
        );
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);

        traceService.recordSpan(
                sessionId, turnId, null, "APPROVAL", "SuspendHighRiskTool:modify_address",
                toolArgs,
                Map.of("approvalId", approval.approvalId(), "idempotencyKey", approval.idempotencyKey(), "status", approval.status()),
                ms, null, 0, 0, "WAITING"
        );
        onTraceEvent.accept(Map.of(
                "spanType", "APPROVAL",
                "name", "SuspendHighRiskTool:modify_address",
                "approvalId", approval.approvalId(),
                "status", "WAITING_APPROVAL"
        ));
        onApprovalRequired.accept(approval);

        String waitDraft = String.format(
                "已受理您修改订单 %s 收货地址为【%s】的请求。\n"
                        + "因涉及履约地址高危变更，系统已自动挂起等待人工审批（审批单号：%s）。\n"
                        + "待右侧审批通过后，系统将自动恢复执行并更新订单地址。",
                order.orderNo(), newAddress, approval.approvalId()
        );
        LlmStreamResult llmRes = llmGateway.streamAnswer("告知用户改址已进入审批等待", originalQuery, waitDraft, onToken);
        recordLlmSpan(sessionId, turnId, "ActionAgentSuspendNotice", originalQuery, llmRes, onTraceEvent);
        return new ActionOutcome(llmRes.content(), approval, true);
    }

    private String resolveOrderNoOrFallback(String tenantId, String userId, String extractedOrderNo) {
        if (extractedOrderNo != null && !extractedOrderNo.isBlank()) {
            return extractedOrderNo;
        }
        List<OrderView> orders = toolService.listOrdersByUser(tenantId, userId);
        if (orders.size() == 1) {
            return orders.get(0).orderNo();
        }
        return null;
    }

    private void recordLlmSpan(
            String sessionId, String turnId, String name, String query,
            LlmStreamResult llmRes, Consumer<Map<String, Object>> onTraceEvent
    ) {
        traceService.recordSpan(
                sessionId, turnId, null, "LLM", name + "(" + llmRes.mode() + ")",
                Map.of("query", query),
                Map.of("replyLength", llmRes.content().length()),
                llmRes.latencyMs(), llmRes.ttftMs(), llmRes.promptTokens(), llmRes.completionTokens(), "OK"
        );
        onTraceEvent.accept(Map.of(
                "spanType", "LLM",
                "name", name,
                "ttftMs", llmRes.ttftMs(),
                "latencyMs", llmRes.latencyMs()
        ));
    }

    public record ActionOutcome(
            String reply,
            ApprovalSummary pendingApproval,
            boolean waitingApproval
    ) {
    }
}

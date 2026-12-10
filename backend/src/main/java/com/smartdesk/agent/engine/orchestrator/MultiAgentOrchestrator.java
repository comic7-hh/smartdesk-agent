package com.smartdesk.agent.engine.orchestrator;

import com.smartdesk.agent.engine.guardrail.PiiGuardrailService;
import com.smartdesk.agent.engine.guardrail.PiiGuardrailService.GuardrailResult;
import com.smartdesk.agent.engine.model.EngineDtos.AgentIntent;
import com.smartdesk.agent.engine.model.EngineDtos.ApprovalSummary;
import com.smartdesk.agent.engine.model.EngineDtos.ChatMessageRecord;
import com.smartdesk.agent.engine.model.EngineDtos.ChatRequest;
import com.smartdesk.agent.engine.model.EngineDtos.RouteDecision;
import com.smartdesk.agent.engine.model.EngineDtos.SessionState;
import com.smartdesk.agent.engine.orchestrator.ActionAgent.ActionOutcome;
import com.smartdesk.agent.engine.session.SessionMemoryService;
import com.smartdesk.agent.engine.trace.TraceService;
import com.smartdesk.agent.rag.model.VisibilityRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Multi-Agent 确定性状态机主编排引擎：
 * 完整串联：SessionState 状态机 -> PII/注入安全护栏 -> RouterAgent -> KnowledgeAgent / ActionAgent -> SSE 推流 & Trace 追踪
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MultiAgentOrchestrator {

    private final SessionMemoryService sessionMemoryService;
    private final PiiGuardrailService guardrailService;
    private final RouterAgent routerAgent;
    private final KnowledgeAgent knowledgeAgent;
    private final ActionAgent actionAgent;
    private final TraceService traceService;

    private final AtomicInteger workerSeq = new AtomicInteger(1);
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "smartdesk-sse-" + workerSeq.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdownExecutor() {
        streamExecutor.shutdownNow();
    }

    public SseEmitter handleChatStream(ChatRequest req) {
        SseEmitter emitter = new SseEmitter(120_000L);
        CompletableFuture.runAsync(() -> executeTurn(req, emitter), streamExecutor);
        return emitter;
    }

    private void executeTurn(ChatRequest req, SseEmitter emitter) {
        String tenantId = req.resolvedTenantId();
        String userId = req.resolvedUserId();
        VisibilityRole userRole = req.resolvedUserRole();
        String sessionId = sessionMemoryService.ensureSession(req.sessionId(), tenantId, userId, userRole.name());
        String turnId = "turn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);

        try {
            sendEvent(emitter, "session", Map.of(
                    "sessionId", sessionId,
                    "turnId", turnId,
                    "userRole", userRole.name()
            ));

            // 1. 进入 ROUTING 状态并记录用户消息（落 Redis 时对敏感隐私做遮罩留痕）
            sessionMemoryService.transitionState(sessionId, SessionState.ROUTING, "RouterAgent", true);
            sessionMemoryService.appendMessage(sessionId, new ChatMessageRecord(
                    turnId, "user", guardrailService.redactForLog(req.message()), null, null, Instant.now().toEpochMilli()
            ));

            // 2. 安全护栏：Prompt 注入检测 + 可逆 PII 隐私脱敏
            long gStart = System.nanoTime();
            GuardrailResult guard = guardrailService.inspectAndMask(req.message());
            long gMs = Math.max(1L, (System.nanoTime() - gStart) / 1_000_000L);

            traceService.recordSpan(
                    sessionId, turnId, null, "GUARDRAIL", "PiiAndInjectionGuardrail",
                    Map.of("redactedInput", guardrailService.redactForLog(req.message())),
                    Map.of(
                            "blocked", guard.blocked(),
                            "piiMaskedCount", guard.placeholders().size(),
                            "maskedPreview", guard.maskedText()
                    ),
                    gMs, null, 0, 0, guard.blocked() ? "ERROR" : "OK"
            );
            sendEvent(emitter, "trace", Map.of(
                    "spanType", "GUARDRAIL",
                    "blocked", guard.blocked(),
                    "piiMaskedCount", guard.placeholders().size(),
                    "maskedPreview", guard.maskedText(),
                    "latencyMs", gMs
            ));

            if (guard.blocked()) {
                String blockReply = "【安全护栏拦截】" + guard.blockReason() + "。请提出正常的业务咨询或售后工单诉求。";
                sendEvent(emitter, "token", Map.of("content", blockReply));
                sessionMemoryService.appendMessage(sessionId, new ChatMessageRecord(
                        turnId, "assistant", blockReply, "Guardrail", null, Instant.now().toEpochMilli()
                ));
                sessionMemoryService.transitionState(sessionId, SessionState.COMPLETED, "Guardrail", false);
                sendEvent(emitter, "done", Map.of("sessionId", sessionId, "turnId", turnId, "state", "COMPLETED", "blocked", true));
                emitter.complete();
                return;
            }

            // 3. RouterAgent 意图路由
            long rStart = System.nanoTime();
            RouteDecision route = routerAgent.route(req.message());
            long rMs = Math.max(1L, (System.nanoTime() - rStart) / 1_000_000L);

            Map<String, Object> routeOut = new LinkedHashMap<>();
            routeOut.put("intent", route.intent().name());
            routeOut.put("targetAgent", route.targetAgent());
            routeOut.put("orderNo", route.orderNo() == null ? "" : route.orderNo());
            routeOut.put("confidence", route.confidence());
            routeOut.put("reason", route.reason());

            traceService.recordSpan(
                    sessionId, turnId, null, "ROUTER", "RouterAgent",
                    Map.of("maskedInput", guard.maskedText()),
                    routeOut, rMs, null, 0, 0, "OK"
            );
            sendEvent(emitter, "trace", Map.of(
                    "spanType", "ROUTER",
                    "intent", route.intent().name(),
                    "targetAgent", route.targetAgent(),
                    "latencyMs", rMs,
                    "reason", route.reason()
            ));

            // 4. 迁移至 EXECUTING 并分发给专业 Agent
            sessionMemoryService.transitionState(sessionId, SessionState.EXECUTING, route.targetAgent(), false);

            String finalReply;
            ApprovalSummary pendingApproval = null;
            SessionState endState = SessionState.COMPLETED;

            if (route.intent() == AgentIntent.POLICY_QA || route.intent() == AgentIntent.GENERAL_CHAT) {
                // 发往外部 LLM 的文本严格使用脱敏后的 maskedText，确保外部模型看不到用户手机号/身份证/地址
                finalReply = knowledgeAgent.answer(
                        sessionId, turnId, tenantId, userRole, guard.maskedText(),
                        token -> sendEvent(emitter, "token", Map.of("content", token)),
                        traceEvt -> sendEvent(emitter, "trace", traceEvt)
                );
                // 若回复包含占位符，按会话映射表安全还原给用户本人
                finalReply = guardrailService.unmask(finalReply, guard.placeholders());
            } else {
                ActionOutcome outcome = actionAgent.handle(
                        sessionId, turnId, tenantId, userId, req.message(), guard.maskedText(), route,
                        token -> sendEvent(emitter, "token", Map.of("content", token)),
                        traceEvt -> sendEvent(emitter, "trace", traceEvt),
                        approval -> sendEvent(emitter, "approval_required", approval)
                );
                finalReply = outcome.reply();
                pendingApproval = outcome.pendingApproval();
                if (outcome.waitingApproval()) {
                    endState = SessionState.WAITING_APPROVAL;
                }
            }

            // 5. 写入助手回复至 Redis 短期记忆并完成状态机收尾
            sessionMemoryService.appendMessage(sessionId, new ChatMessageRecord(
                    turnId,
                    "assistant",
                    finalReply,
                    route.targetAgent(),
                    pendingApproval != null ? pendingApproval.approvalId() : null,
                    Instant.now().toEpochMilli()
            ));
            sessionMemoryService.transitionState(sessionId, endState, route.targetAgent(), false);

            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("sessionId", sessionId);
            donePayload.put("turnId", turnId);
            donePayload.put("state", endState.name());
            donePayload.put("targetAgent", route.targetAgent());
            donePayload.put("piiMaskedCount", guard.placeholders().size());
            if (pendingApproval != null) {
                donePayload.put("approvalId", pendingApproval.approvalId());
            }
            sendEvent(emitter, "done", donePayload);
            emitter.complete();
        } catch (Exception ex) {
            log.error("Orchestration error on sessionId={} turnId={}", sessionId, turnId, ex);
            sessionMemoryService.transitionState(sessionId, SessionState.FAILED, "Orchestrator", false);
            sendEvent(emitter, "error", Map.of("message", ex.getMessage() == null ? "Internal error" : ex.getMessage()));
            emitter.completeWithError(ex);
        }
    }

    private void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException ex) {
            log.debug("SSE client disconnected while sending event={}", name);
        }
    }
}

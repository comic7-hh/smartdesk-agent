package com.smartdesk.agent.engine.controller;

import com.smartdesk.agent.common.ApiResponse;
import com.smartdesk.agent.engine.model.EngineDtos.ChatRequest;
import com.smartdesk.agent.engine.model.EngineDtos.SessionSnapshot;
import com.smartdesk.agent.engine.model.EngineDtos.TraceSpanRecord;
import com.smartdesk.agent.engine.orchestrator.MultiAgentOrchestrator;
import com.smartdesk.agent.engine.session.SessionMemoryService;
import com.smartdesk.agent.engine.trace.TraceService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * Multi-Agent 流式对话、会话状态快照、审批断点续跑推送与 Trace 瀑布查询接口
 */
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final MultiAgentOrchestrator orchestrator;
    private final SessionMemoryService sessionMemoryService;
    private final TraceService traceService;

    /**
     * 核心 SSE 流式对话接口：依次推送 session / trace / token / approval_required / done 事件
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody ChatRequest request) {
        return orchestrator.handleChatStream(request);
    }

    /**
     * 订阅会话级异步事件（用于右侧人工审批完成后，向左侧对话窗实时推送断点续跑恢复消息）
     */
    @GetMapping(value = "/sessions/{sessionId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribeSessionEvents(@PathVariable String sessionId) {
        return sessionMemoryService.subscribeEvents(sessionId);
    }

    @GetMapping("/sessions/{sessionId}")
    public ApiResponse<SessionSnapshot> getSession(@PathVariable String sessionId) {
        SessionSnapshot snapshot = sessionMemoryService.getSnapshot(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("Session not found: " + sessionId));
        return ApiResponse.ok(snapshot);
    }

    @GetMapping("/sessions/{sessionId}/traces")
    public ApiResponse<List<TraceSpanRecord>> getSessionTraces(@PathVariable String sessionId) {
        return ApiResponse.ok(traceService.listBySession(sessionId));
    }
}

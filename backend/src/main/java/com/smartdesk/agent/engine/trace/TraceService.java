package com.smartdesk.agent.engine.trace;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.agent.engine.model.EngineDtos.TraceSpanRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 全链路 Agent Trace 埋点与查询服务：
 * 持久化每次会话各阶段（GUARDRAIL / ROUTER / RAG / TOOL / APPROVAL / LLM）的耗时、TTFT、Token 与输入输出快照
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TraceService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public TraceSpanRecord recordSpan(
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
            String status
    ) {
        String spanId = "sp_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String inJson = toJson(inputPayload);
        String outJson = toJson(outputPayload);

        jdbcClient.sql("""
                        INSERT INTO agent_trace_span (
                            span_id, session_id, turn_id, parent_span_id, span_type, name,
                            input_payload, output_payload, latency_ms, ttft_ms,
                            prompt_tokens, completion_tokens, status
                        ) VALUES (
                            :spanId, :sessionId, :turnId, :parentSpanId, :spanType, :name,
                            CAST(:inputPayload AS jsonb), CAST(:outputPayload AS jsonb),
                            :latencyMs, :ttftMs, :promptTokens, :completionTokens, :status
                        )
                        """)
                .param("spanId", spanId)
                .param("sessionId", sessionId)
                .param("turnId", turnId)
                .param("parentSpanId", parentSpanId)
                .param("spanType", spanType)
                .param("name", name)
                .param("inputPayload", inJson)
                .param("outputPayload", outJson)
                .param("latencyMs", latencyMs)
                .param("ttftMs", ttftMs)
                .param("promptTokens", promptTokens)
                .param("completionTokens", completionTokens)
                .param("status", status)
                .update();

        return new TraceSpanRecord(
                spanId, sessionId, turnId, parentSpanId, spanType, name,
                inputPayload, outputPayload, latencyMs, ttftMs,
                promptTokens, completionTokens, status, OffsetDateTime.now()
        );
    }

    public List<TraceSpanRecord> listBySession(String sessionId) {
        return jdbcClient.sql("""
                        SELECT span_id, session_id, turn_id, parent_span_id, span_type, name,
                               input_payload::text AS input_json, output_payload::text AS output_json,
                               latency_ms, ttft_ms, prompt_tokens, completion_tokens, status, created_at
                        FROM agent_trace_span
                        WHERE session_id = :sessionId
                        ORDER BY created_at ASC
                        """)
                .param("sessionId", sessionId)
                .query((rs, rowNum) -> new TraceSpanRecord(
                        rs.getString("span_id"),
                        rs.getString("session_id"),
                        rs.getString("turn_id"),
                        rs.getString("parent_span_id"),
                        rs.getString("span_type"),
                        rs.getString("name"),
                        fromJson(rs.getString("input_json")),
                        fromJson(rs.getString("output_json")),
                        rs.getLong("latency_ms"),
                        rs.getObject("ttft_ms") != null ? rs.getLong("ttft_ms") : null,
                        rs.getInt("prompt_tokens"),
                        rs.getInt("completion_tokens"),
                        rs.getString("status"),
                        rs.getObject("created_at", OffsetDateTime.class)
                ))
                .list();
    }

    private String toJson(Map<String, Object> payload) {
        if (payload == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            log.warn("Failed to serialize trace payload", ex);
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
            return Map.of("raw", json);
        }
    }
}

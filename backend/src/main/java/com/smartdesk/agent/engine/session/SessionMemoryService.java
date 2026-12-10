package com.smartdesk.agent.engine.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartdesk.agent.engine.model.EngineDtos.ChatMessageRecord;
import com.smartdesk.agent.engine.model.EngineDtos.SessionSnapshot;
import com.smartdesk.agent.engine.model.EngineDtos.SessionState;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 会话状态机持久化（PostgreSQL）+ 短期对话记忆窗口（Redis List）+ 实时审批恢复 SSE 事件订阅
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionMemoryService {

    private static final String REDIS_MEM_PREFIX = "smartdesk:session:mem:";
    private static final int MAX_MEMORY_MESSAGES = 20;
    private static final Duration MEMORY_TTL = Duration.ofHours(24);

    /**
     * 显式确定性状态机合法转移表（防乱跳状态）
     */
    private static final Map<SessionState, Set<SessionState>> ALLOWED_TRANSITIONS = Map.of(
            SessionState.INIT, Set.of(SessionState.ROUTING, SessionState.FAILED),
            SessionState.ROUTING, Set.of(SessionState.EXECUTING, SessionState.COMPLETED, SessionState.FAILED),
            SessionState.EXECUTING, Set.of(SessionState.WAITING_APPROVAL, SessionState.COMPLETED, SessionState.FAILED),
            SessionState.WAITING_APPROVAL, Set.of(SessionState.RESUMED, SessionState.ROUTING, SessionState.FAILED),
            SessionState.RESUMED, Set.of(SessionState.COMPLETED, SessionState.FAILED),
            SessionState.COMPLETED, Set.of(SessionState.ROUTING, SessionState.FAILED),
            SessionState.FAILED, Set.of(SessionState.ROUTING)
    );

    private final JdbcClient jdbcClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    private final Map<String, CopyOnWriteArrayList<SseEmitter>> sessionSubscribers = new ConcurrentHashMap<>();

    public static boolean isTransitionAllowed(SessionState from, SessionState to) {
        if (from == to) {
            return true;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public String ensureSession(String rawSessionId, String tenantId, String userId, String userRole) {
        String sessionId = (rawSessionId == null || rawSessionId.isBlank())
                ? "sess_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : rawSessionId.trim();

        Integer count = jdbcClient.sql("SELECT COUNT(*) FROM agent_session WHERE session_id = :sessionId")
                .param("sessionId", sessionId)
                .query(Integer.class)
                .single();

        if (count == 0) {
            jdbcClient.sql("""
                            INSERT INTO agent_session (session_id, tenant_id, user_id, user_role, state, current_agent, turn_count)
                            VALUES (:sessionId, :tenantId, :userId, :userRole, 'INIT', 'RouterAgent', 0)
                            """)
                    .param("sessionId", sessionId)
                    .param("tenantId", tenantId)
                    .param("userId", userId)
                    .param("userRole", userRole)
                    .update();
        } else {
            // 允许在演示台切换角色实时对比 ACL 效果
            jdbcClient.sql("""
                            UPDATE agent_session
                            SET user_role = :userRole, updated_at = NOW()
                            WHERE session_id = :sessionId
                            """)
                    .param("userRole", userRole)
                    .param("sessionId", sessionId)
                    .update();
        }
        return sessionId;
    }

    public void transitionState(String sessionId, SessionState target, String currentAgent, boolean incrementTurn) {
        String currentRaw = jdbcClient.sql("SELECT state FROM agent_session WHERE session_id = :sessionId")
                .param("sessionId", sessionId)
                .query(String.class)
                .optional()
                .orElse(SessionState.INIT.name());
        SessionState current = SessionState.valueOf(currentRaw);

        if (!isTransitionAllowed(current, target)) {
            log.warn("Non-standard state transition {} -> {} on sessionId={}, forcing recovery", current, target, sessionId);
        }

        if (incrementTurn) {
            jdbcClient.sql("""
                            UPDATE agent_session
                            SET state = :state, current_agent = :agent, turn_count = turn_count + 1, updated_at = NOW()
                            WHERE session_id = :sessionId
                            """)
                    .param("state", target.name())
                    .param("agent", currentAgent)
                    .param("sessionId", sessionId)
                    .update();
        } else {
            jdbcClient.sql("""
                            UPDATE agent_session
                            SET state = :state, current_agent = :agent, updated_at = NOW()
                            WHERE session_id = :sessionId
                            """)
                    .param("state", target.name())
                    .param("agent", currentAgent)
                    .param("sessionId", sessionId)
                    .update();
        }
    }

    public void appendMessage(String sessionId, ChatMessageRecord msg) {
        String key = REDIS_MEM_PREFIX + sessionId;
        try {
            String json = objectMapper.writeValueAsString(msg);
            redisTemplate.opsForList().rightPush(key, json);
            redisTemplate.opsForList().trim(key, -MAX_MEMORY_MESSAGES, -1);
            redisTemplate.expire(key, MEMORY_TTL);
        } catch (Exception ex) {
            log.warn("Failed to append message to Redis memory for sessionId={}", sessionId, ex);
        }
    }

    public List<ChatMessageRecord> getRecentMessages(String sessionId) {
        String key = REDIS_MEM_PREFIX + sessionId;
        List<String> raw = redisTemplate.opsForList().range(key, 0, -1);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ChatMessageRecord> list = new ArrayList<>(raw.size());
        for (String item : raw) {
            try {
                list.add(objectMapper.readValue(item, ChatMessageRecord.class));
            } catch (Exception ex) {
                log.warn("Skip corrupted Redis message in sessionId={}", sessionId);
            }
        }
        return list;
    }

    public Optional<SessionSnapshot> getSnapshot(String sessionId) {
        return jdbcClient.sql("""
                        SELECT session_id, tenant_id, user_id, user_role, state, current_agent, turn_count
                        FROM agent_session
                        WHERE session_id = :sessionId
                        """)
                .param("sessionId", sessionId)
                .query((rs, rowNum) -> new SessionSnapshot(
                        rs.getString("session_id"),
                        rs.getString("tenant_id"),
                        rs.getString("user_id"),
                        rs.getString("user_role"),
                        rs.getString("state"),
                        rs.getString("current_agent"),
                        rs.getInt("turn_count"),
                        getRecentMessages(sessionId)
                ))
                .optional();
    }

    /**
     * 订阅会话级实时事件（如右侧人工审批完成后，向左侧对话端自动推送断点续跑回复）
     */
    public SseEmitter subscribeEvents(String sessionId) {
        SseEmitter emitter = new SseEmitter(0L);
        CopyOnWriteArrayList<SseEmitter> list = sessionSubscribers.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> list.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());
        return emitter;
    }

    public void publishSessionEvent(String sessionId, String eventName, Object payload) {
        CopyOnWriteArrayList<SseEmitter> list = sessionSubscribers.get(sessionId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }
}

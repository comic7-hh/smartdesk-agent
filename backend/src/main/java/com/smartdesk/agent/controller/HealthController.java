package com.smartdesk.agent.controller;

import com.smartdesk.agent.common.ApiResponse;
import com.smartdesk.agent.config.SmartDeskProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 阶段 1 基础设施一键探活端点：校验 PostgreSQL(pgvector)、Redis、RabbitMQ 与当前 LLM 运行模式
 */
@RestController
@RequestMapping("/api/health")
@RequiredArgsConstructor
public class HealthController {

    private final JdbcClient jdbcClient;
    private final StringRedisTemplate redisTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final SmartDeskProperties properties;

    @GetMapping
    public ApiResponse<Map<String, Object>> check() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", "smartdesk-agent");
        result.put("llmMode", properties.getLlm().isMockEnabled() ? "MOCK" : "REAL_OPENAI_COMPAT");

        Map<String, Object> components = new LinkedHashMap<>();
        components.put("postgres", checkPostgres());
        components.put("redis", checkRedis());
        components.put("rabbitmq", checkRabbitMq());
        result.put("components", components);

        boolean allUp = components.values().stream()
                .allMatch(v -> v instanceof Map<?, ?> m && "UP".equals(m.get("status")));
        result.put("overallStatus", allUp ? "UP" : "DEGRADED");

        return ApiResponse.ok(result);
    }

    private Map<String, Object> checkPostgres() {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            String pgvectorVersion = jdbcClient
                    .sql("SELECT extversion FROM pg_extension WHERE extname = 'vector'")
                    .query(String.class)
                    .optional()
                    .orElse("NOT_INSTALLED");
            Integer orderCount = jdbcClient
                    .sql("SELECT COUNT(*) FROM biz_order")
                    .query(Integer.class)
                    .single();
            info.put("status", "UP");
            info.put("pgvectorVersion", pgvectorVersion);
            info.put("seedOrderCount", orderCount);
        } catch (Exception ex) {
            info.put("status", "DOWN");
            info.put("error", ex.getMessage());
        }
        return info;
    }

    private Map<String, Object> checkRedis() {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            String pong = redisTemplate.execute((RedisConnection conn) -> conn.ping());
            info.put("status", "PONG".equalsIgnoreCase(pong) ? "UP" : "DOWN");
            info.put("ping", pong);
        } catch (Exception ex) {
            info.put("status", "DOWN");
            info.put("error", ex.getMessage());
        }
        return info;
    }

    private Map<String, Object> checkRabbitMq() {
        Map<String, Object> info = new LinkedHashMap<>();
        try {
            boolean open = Boolean.TRUE.equals(rabbitTemplate.execute(channel -> channel.isOpen()));
            info.put("status", open ? "UP" : "DOWN");
        } catch (Exception ex) {
            info.put("status", "DOWN");
            info.put("error", ex.getMessage());
        }
        return info;
    }
}

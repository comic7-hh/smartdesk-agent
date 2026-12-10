package com.smartdesk.agent.rag.pipeline;

import com.rabbitmq.client.Channel;
import com.smartdesk.agent.config.RabbitMqConfig;
import com.smartdesk.agent.rag.model.KbDtos.IngestMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * RabbitMQ 文档切片主消费者 & 死信队列 (DLQ) 兜底消费者：
 * - 正常队列采用受控重试（最多 3 次退避），成功手动 ACK
 * - 超过重试次数显式 basicNack(requeue=false) 投递至死信队列，由 DLQ 消费者落库 FAILED 与告警
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentIngestConsumer {

    private static final int MAX_ATTEMPTS = 3;

    private final DocumentIngestService ingestService;

    @RabbitListener(queues = RabbitMqConfig.KB_INGEST_QUEUE)
    public void onIngestMessage(
            IngestMessage msg,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag
    ) throws IOException {
        Exception lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                if (msg.forceFailForTest()) {
                    throw new IllegalStateException("Simulated ingest failure for DLQ verification (attempt " + attempt + ")");
                }
                ingestService.processDocument(msg.docId(), msg.tenantId());
                channel.basicAck(deliveryTag, false);
                return;
            } catch (Exception ex) {
                lastError = ex;
                log.warn("Ingest attempt {}/{} failed for docId={}: {}", attempt, MAX_ATTEMPTS, msg.docId(), ex.getMessage());
                if (attempt < MAX_ATTEMPTS) {
                    sleepQuietly(300L * attempt);
                }
            }
        }

        // 重试耗尽：先记录错误原因，再拒绝且不重新入队 -> 路由至 DLX / DLQ
        String reason = lastError != null ? lastError.getMessage() : "Ingest failed after max retries";
        ingestService.markDocumentFailed(msg.docId(), "Retried " + MAX_ATTEMPTS + " times: " + reason);
        log.error("Routing docId={} to DLQ after {} failed attempts", msg.docId(), MAX_ATTEMPTS);
        channel.basicNack(deliveryTag, false, false);
    }

    @RabbitListener(queues = RabbitMqConfig.KB_DLQ_QUEUE)
    public void onDeadLetterMessage(
            IngestMessage msg,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag
    ) throws IOException {
        try {
            log.error("[DLQ ALERT] Document ingest dead-lettered: docId={} tenantId={} forceFail={}",
                    msg.docId(), msg.tenantId(), msg.forceFailForTest());
            ingestService.markDocumentFailed(
                    msg.docId(),
                    "Dead-lettered in " + RabbitMqConfig.KB_DLQ_QUEUE + " (manual intervention required)"
            );
            channel.basicAck(deliveryTag, false);
        } catch (Exception ex) {
            log.error("Failed to handle DLQ message for docId={}", msg.docId(), ex);
            channel.basicAck(deliveryTag, false);
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

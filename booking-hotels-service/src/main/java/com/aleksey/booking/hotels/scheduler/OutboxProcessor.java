package com.aleksey.booking.hotels.scheduler;

import com.aleksey.booking.hotels.model.OutboxEvent;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import com.aleksey.booking.hotels.repository.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MimeTypeUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxProcessor {

    private static final int CLEANUP_BATCH_SIZE = 1000;
    private static final Duration RETENTION_PERIOD = Duration.ofDays(7);

    private final OutboxEventRepository outboxEventRepository;
    private final StreamBridge streamBridge;

    @Scheduled(fixedRate = 2000)
    @Transactional
    public void processOutboxEvents() {
        List<OutboxEvent> events = outboxEventRepository.findBatchForProcessing(50);
        if (events.isEmpty()) {
            return;
        }

        for (OutboxEvent event : events) {
            try {
                Message<String> message = MessageBuilder.withPayload(event.getPayload())
                        .setHeader(KafkaHeaders.KEY, event.getAggregateId().getBytes(StandardCharsets.UTF_8))
                        .setHeader(MessageHeaders.CONTENT_TYPE, MimeTypeUtils.APPLICATION_JSON_VALUE)
                        .build();

                boolean sent = streamBridge.send(event.getBindingName(), message);
                if (sent) {
                    event.setStatus(OutboxStatus.PROCESSED);
                } else {
                    log.warn("⚠️ StreamBridge вернул false при отправке OutboxEvent {}", event.getId());
                }
            } catch (Exception e) {
                log.error("❌ Ошибка отправки OutboxEvent {} в Kafka. Повторим в следующем цикле.", event.getId(), e);
            }
        }
    }

    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    public void cleanupProcessedEvents() {
        Instant threshold = Instant.now().minus(RETENTION_PERIOD);
        int totalDeleted = 0;
        int deletedInBatch;

        do {
            deletedInBatch = outboxEventRepository.deleteProcessedOlderThan(threshold, CLEANUP_BATCH_SIZE);
            totalDeleted += deletedInBatch;
        } while (deletedInBatch == CLEANUP_BATCH_SIZE);

        if (totalDeleted > 0) {
            log.info("🧹 Очищено {} устаревших записей из outbox_events (старше {})", totalDeleted, threshold);
        }
    }
}

package com.aleksey.booking.hotels.repository;

import com.aleksey.booking.hotels.model.OutboxEvent;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class OutboxEventRepositoryTest extends BaseRepositoryTest {

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Test
    void shouldFindOnlyNewEventsOrderedByCreatedAtAsc() {
        Instant now = Instant.now();

        OutboxEvent secondNew = saveEvent(OutboxStatus.NEW, now.minusSeconds(10));
        OutboxEvent firstNew = saveEvent(OutboxStatus.NEW, now.minusSeconds(30));
        saveEvent(OutboxStatus.PROCESSED, now.minusSeconds(40));

        List<OutboxEvent> batch = outboxEventRepository.findBatchForProcessing(10);

        assertThat(batch).extracting(OutboxEvent::getId)
                .containsExactly(firstNew.getId(), secondNew.getId());
    }

    @Test
    void shouldDeleteOnlyProcessedEventsOlderThanThresholdWithBatchLimit() {
        Instant now = Instant.now();

        saveEvent(OutboxStatus.PROCESSED, now.minus(Duration.ofDays(10)));
        saveEvent(OutboxStatus.PROCESSED, now.minus(Duration.ofDays(9)));
        OutboxEvent freshProcessed = saveEvent(OutboxStatus.PROCESSED, now.minus(Duration.ofDays(2)));
        OutboxEvent oldNew = saveEvent(OutboxStatus.NEW, now.minus(Duration.ofDays(15)));

        int deletedFirstBatch = outboxEventRepository.deleteProcessedOlderThan(now.minus(Duration.ofDays(7)), 1);
        assertThat(deletedFirstBatch).isEqualTo(1);

        int deletedSecondBatch = outboxEventRepository.deleteProcessedOlderThan(now.minus(Duration.ofDays(7)), 10);
        assertThat(deletedSecondBatch).isEqualTo(1);

        assertThat(outboxEventRepository.findAll())
                .extracting(OutboxEvent::getId)
                .containsExactlyInAnyOrder(freshProcessed.getId(), oldNew.getId());
    }

    private OutboxEvent saveEvent(OutboxStatus status, Instant createdAt) {
        OutboxEvent event = OutboxEvent.builder()
                .id(UUID.randomUUID())
                .aggregateType("BOOKING")
                .aggregateId("1")
                .bindingName("producer-out-0")
                .payload("{\"bookingId\":1}")
                .status(status)
                .build();
        OutboxEvent saved = outboxEventRepository.saveAndFlush(event);

        jdbcClient.sql("UPDATE outbox_events SET created_at = :createdAt WHERE id = :id")
                .param("createdAt", Timestamp.from(createdAt))
                .param("id", saved.getId())
                .update();

        return saved;
    }
}

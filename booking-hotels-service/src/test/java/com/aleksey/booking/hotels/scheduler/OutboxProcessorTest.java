package com.aleksey.booking.hotels.scheduler;

import com.aleksey.booking.hotels.model.OutboxEvent;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import com.aleksey.booking.hotels.repository.OutboxEventRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.util.MimeTypeUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxProcessorTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private StreamBridge streamBridge;

    @Captor
    private ArgumentCaptor<Message<String>> messageCaptor;

    @InjectMocks
    private OutboxProcessor outboxProcessor;

    @Test
    void processOutboxEvents_WhenSendSucceeds_ShouldMarkEventAsProcessedWithCorrectHeaders() {
        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID());
        event.setAggregateId("42");
        event.setBindingName("bookingEvents-out-0");
        event.setPayload("{\"bookingId\":42,\"totalCost\":500}");
        event.setStatus(OutboxStatus.NEW);

        when(outboxEventRepository.findBatchForProcessing(50)).thenReturn(List.of(event));
        when(streamBridge.send(eq("bookingEvents-out-0"), any(Message.class))).thenReturn(true);

        outboxProcessor.processOutboxEvents();

        assertThat(event.getStatus()).isEqualTo(OutboxStatus.PROCESSED);

        verify(streamBridge).send(eq("bookingEvents-out-0"), messageCaptor.capture());

        Message<String> sentMessage = messageCaptor.getValue();
        assertThat(sentMessage.getPayload()).isEqualTo("{\"bookingId\":42,\"totalCost\":500}");
        assertThat(sentMessage.getHeaders())
                .containsEntry(KafkaHeaders.KEY, "42".getBytes(StandardCharsets.UTF_8))
                .containsEntry(MessageHeaders.CONTENT_TYPE, MimeTypeUtils.APPLICATION_JSON_VALUE);
    }

    @Test
    void processOutboxEvents_WhenSendReturnsFalse_ShouldKeepStatusAsNew() {
        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID());
        event.setAggregateId("42");
        event.setBindingName("bookingEvents-out-0");
        event.setPayload("{}");
        event.setStatus(OutboxStatus.NEW);

        when(outboxEventRepository.findBatchForProcessing(50)).thenReturn(List.of(event));
        when(streamBridge.send(anyString(), any(Message.class))).thenReturn(false);

        outboxProcessor.processOutboxEvents();

        assertThat(event.getStatus()).isEqualTo(OutboxStatus.NEW);
    }

    @Test
    void processOutboxEvents_WhenStreamBridgeThrowsException_ShouldNotFailAndContinueBatch() {
        OutboxEvent failingEvent = new OutboxEvent();
        failingEvent.setId(UUID.randomUUID());
        failingEvent.setAggregateId("10");
        failingEvent.setBindingName("bookingEvents-out-0");
        failingEvent.setPayload("{}");
        failingEvent.setStatus(OutboxStatus.NEW);

        OutboxEvent succeedingEvent = new OutboxEvent();
        succeedingEvent.setId(UUID.randomUUID());
        succeedingEvent.setAggregateId("20");
        succeedingEvent.setBindingName("bookingEvents-out-0");
        succeedingEvent.setPayload("{}");
        succeedingEvent.setStatus(OutboxStatus.NEW);

        when(outboxEventRepository.findBatchForProcessing(50)).thenReturn(List.of(failingEvent, succeedingEvent));
        when(streamBridge.send(eq("bookingEvents-out-0"), any(Message.class)))
                .thenThrow(new RuntimeException("Kafka broker unavailable"))
                .thenReturn(true);

        outboxProcessor.processOutboxEvents();

        assertThat(failingEvent.getStatus()).isEqualTo(OutboxStatus.NEW);
        assertThat(succeedingEvent.getStatus()).isEqualTo(OutboxStatus.PROCESSED);
    }

    @Test
    void cleanupProcessedEvents_ShouldDeleteInBatchesUntilLessThanBatchSizeReturned() {
        when(outboxEventRepository.deleteProcessedOlderThan(any(Instant.class), eq(1000)))
                .thenReturn(1000)
                .thenReturn(350);

        outboxProcessor.cleanupProcessedEvents();

        verify(outboxEventRepository, times(2)).deleteProcessedOlderThan(any(Instant.class), eq(1000));
    }
}

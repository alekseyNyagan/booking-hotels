package com.aleksey.booking.hotels.scheduler;

import com.aleksey.booking.hotels.model.OutboxEvent;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import com.aleksey.booking.hotels.repository.OutboxEventRepository;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cache.CacheManager;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.liquibase.enabled=true",
        "spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.xml",
        "spring.cloud.stream.bindings.producer-out-0.destination=statistic",
        "spring.cloud.stream.kafka.binder.transactionIdPrefix=statistic-test-",
        "spring.task.scheduling.enabled=false"
})
public class OutboxKafkaIntegrationTest {

    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.6");

    static final KafkaContainer kafka = new KafkaContainer(
            DockerImageName.parse("apache/kafka:4.3.1")
    );

    static {
        postgres.start();
        kafka.start();
    }

    @DynamicPropertySource
    static void registerKafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.stream.kafka.binder.brokers", kafka::getBootstrapServers);
    }

    @MockitoBean
    private CacheManager cacheManager;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxProcessor outboxProcessor;

    @Test
    void shouldPublishOutboxEventToKafkaTopicAndMarkAsProcessed() {
        String expectedPayload = "{\"bookingId\":101,\"hotelId\":5,\"totalCost\":15000}";
        OutboxEvent event = new OutboxEvent();
        event.setId(UUID.randomUUID());
        event.setAggregateType("BOOKING");
        event.setAggregateId("101");
        event.setBindingName("producer-out-0");
        event.setPayload(expectedPayload);
        event.setStatus(OutboxStatus.NEW);
        OutboxEvent savedEvent = outboxEventRepository.saveAndFlush(event);

        outboxProcessor.processOutboxEvents();

        OutboxEvent updatedEvent = outboxEventRepository.findById(savedEvent.getId()).orElseThrow();
        assertThat(updatedEvent.getStatus()).isEqualTo(OutboxStatus.PROCESSED);

        Map<String, Object> consumerProps = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-statistic-group",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed"
        );

        try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<>(
                consumerProps,
                new StringDeserializer(),
                new StringDeserializer()
        ).createConsumer()) {
            consumer.subscribe(List.of("statistic"));

            ConsumerRecord<String, String> consumerRecord = KafkaTestUtils.getSingleRecord(
                    consumer,
                    "statistic",
                    Duration.ofSeconds(10)
            );

            assertThat(consumerRecord.key()).isEqualTo("101");
            assertThat(consumerRecord.value()).isEqualTo(expectedPayload);
        }
    }
}

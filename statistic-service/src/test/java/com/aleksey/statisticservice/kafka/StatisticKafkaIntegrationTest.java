package com.aleksey.statisticservice.kafka;

import com.aleksey.statisticservice.kafka.model.StatisticModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {
        "spring.cloud.function.definition=consumer",
        "spring.cloud.stream.bindings.consumer-in-0.destination=statistic",
        "spring.cloud.stream.bindings.consumer-in-0.group=statistic-group",
        "spring.cloud.stream.bindings.consumer-in-0.consumer.batch-mode=true",
        "spring.cloud.stream.bindings.consumer-in-0.consumer.max-attempts=2",
        "spring.cloud.stream.bindings.consumer-in-0.consumer.back-off-initial-interval=200",
        "spring.cloud.stream.kafka.binder.configuration.fetch.min.bytes=1",
        "spring.cloud.stream.kafka.binder.configuration.fetch.max.wait.ms=500",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.enable-dlq=true",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.dlq-name=statistic.DLQ",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.configuration.value.deserializer=org.springframework.kafka.support.serializer.JsonDeserializer",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.configuration.spring.json.value.default.type=com.aleksey.statisticservice.kafka.model.StatisticModel",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.configuration.spring.json.trusted.packages=com.aleksey.statisticservice.kafka.model",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.dlq-producer-properties.configuration.key.serializer=org.apache.kafka.common.serialization.ByteArraySerializer",
        "spring.cloud.stream.kafka.bindings.consumer-in-0.consumer.dlq-producer-properties.configuration.value.serializer=org.springframework.kafka.support.serializer.JsonSerializer"
})
class StatisticKafkaIntegrationTest {

    static final KafkaContainer kafka = new KafkaContainer(
            DockerImageName.parse("apache/kafka:4.3.1")
    );

    static final ClickHouseContainer clickhouse = new ClickHouseContainer(
            DockerImageName.parse("clickhouse/clickhouse-server:25.9.3.48")
    )
            .withDatabaseName("analytics")
            .withUsername("analytics_user")
            .withPassword("analytics_pass");

    static {
        kafka.start();
        clickhouse.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.stream.kafka.binder.brokers", kafka::getBootstrapServers);
        registry.add("spring.datasource.url", clickhouse::getJdbcUrl);
        registry.add("spring.datasource.username", clickhouse::getUsername);
        registry.add("spring.datasource.password", clickhouse::getPassword);
    }

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void cleanUpClickHouse() {
        jdbcClient.sql("TRUNCATE TABLE booking_statistics").update();
    }

    @Test
    void shouldConsumeBatchFromKafkaAndPersistToClickHouse() throws Exception {
        StatisticModel event1 = createValidModel(101L, "Moscow", BigDecimal.valueOf(12000.50));
        StatisticModel event2 = createValidModel(102L, "Saint Petersburg", BigDecimal.valueOf(8500.00));

        try (Producer<String, String> producer = createProducer()) {
            producer.send(new ProducerRecord<>("statistic", "101", objectMapper.writeValueAsString(event1))).get();
            producer.send(new ProducerRecord<>("statistic", "102", objectMapper.writeValueAsString(event2))).get();
        }

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Integer count = jdbcClient.sql("SELECT count() FROM booking_statistics")
                    .query(Integer.class)
                    .single();
            assertThat(count).isEqualTo(2);
        });

        List<String> cities = jdbcClient.sql("SELECT hotel_city FROM booking_statistics ORDER BY booking_id")
                .query(String.class)
                .list();
        assertThat(cities).containsExactly("Moscow", "Saint Petersburg");
    }

    @Test
    void shouldRouteMalformedOrInvalidMessageToDlq() throws Exception {
        StatisticModel invalidModel = new StatisticModel(
                UUID.randomUUID(),
                UUID.randomUUID(),
                999L,
                50L,
                "Kazan",
                List.of(1L, 2L),
                2,
                LocalDate.of(2026, 12, 20),
                LocalDate.of(2026, 12, 22),
                2,
                BigDecimal.valueOf(5000),
                "INVALID-DATE-FORMAT"
        );

        try (Producer<String, String> producer = createProducer()) {
            producer.send(new ProducerRecord<>("statistic", "999", objectMapper.writeValueAsString(invalidModel))).get();
        }

        Map<String, Object> consumerProps = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-dlq-verifier",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"
        );

        try (Consumer<String, String> dlqConsumer = new DefaultKafkaConsumerFactory<>(
                consumerProps,
                new StringDeserializer(),
                new StringDeserializer()
        ).createConsumer()) {
            dlqConsumer.subscribe(List.of("statistic.DLQ"));

            ConsumerRecord<String, String> dlqRecord = KafkaTestUtils.getSingleRecord(
                    dlqConsumer,
                    "statistic.DLQ",
                    Duration.ofSeconds(25)
            );

            assertThat(dlqRecord.key()).isEqualTo("999");
            assertThat(dlqRecord.value()).contains("\"bookingId\":999");
        }

        Integer clickhouseCount = jdbcClient.sql("SELECT count() FROM booking_statistics")
                .query(Integer.class)
                .single();
        assertThat(clickhouseCount).isZero();
    }

    private Producer<String, String> createProducer() {
        Map<String, Object> props = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class
        );
        return new DefaultKafkaProducerFactory<String, String>(props).createProducer();
    }

    private StatisticModel createValidModel(Long bookingId, String city, BigDecimal cost) {
        return new StatisticModel(
                UUID.randomUUID(),
                UUID.randomUUID(),
                bookingId,
                10L,
                city,
                List.of(1L, 2L),
                2,
                LocalDate.of(2026, 12, 20),
                LocalDate.of(2026, 12, 23),
                3,
                cost,
                "2026-12-16 08:50:00"
        );
    }
}

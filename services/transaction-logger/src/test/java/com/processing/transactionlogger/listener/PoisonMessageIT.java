package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static com.processing.transactionlogger.config.RabbitMQConfig.DLQ_QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.EXCHANGE;
import static com.processing.transactionlogger.config.RabbitMQConfig.QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.ROUTING_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PoisonMessageIT.DeadLetterConfiguration.class)
@Testcontainers
class PoisonMessageIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private RabbitAdmin admin;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TestRestTemplate http;

    @BeforeEach
    void cleanState() {
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        admin.purgeQueue(QUEUE, false);
        admin.purgeQueue(DLQ_QUEUE, false);
    }

    @Test
    void rejectsPoisonMessageAndProcessesTheNextTransaction() {
        String messageId = UUID.randomUUID().toString();
        byte[] invalidJson = "{\"pan\":".getBytes(StandardCharsets.UTF_8);
        Message poison = MessageBuilder.withBody(invalidJson)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId(messageId)
                .build();

        rabbit.send(EXCHANGE, ROUTING_KEY, poison);

        AtomicReference<Message> deadLetter = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            deadLetter.set(rabbit.receive(DLQ_QUEUE));
            assertThat(deadLetter.get()).as("Недесериализуемое сообщение в DLQ").isNotNull();
        });
        Message received = deadLetter.get();
        assertThat(received.getBody()).isEqualTo(invalidJson);
        assertThat(received.getMessageProperties().getMessageId()).isEqualTo(messageId);
        List<Map<String, ?>> deaths = received.getMessageProperties().getXDeathHeader();
        assertThat(deaths).hasSize(1);
        assertThat(deaths.getFirst().get("queue")).isEqualTo(QUEUE);
        assertThat(deaths.getFirst().get("reason")).isEqualTo("rejected");
        assertThat(deaths.getFirst().get("count")).isEqualTo(1L);
        assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions", Long.class)).isZero();

        TransactionRequest valid = transaction();
        rabbit.convertAndSend(EXCHANGE, ROUTING_KEY, valid);

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            List<String> rrns = jdbc.queryForList("SELECT rrn FROM transactions WHERE id = ?",
                    String.class, valid.id());
            assertThat(rrns).containsExactly(valid.rrn());
            assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();
        });
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode().is2xxSuccessful()).isTrue();
    }

    private TransactionRequest transaction() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        Instant now = Instant.now();
        return new TransactionRequest(UUID.randomUUID(), "0100", "%06d".formatted(random.nextInt(1_000_000)),
                "%012d".formatted(random.nextLong(1_000_000_000_000L)),
                "400000%010d".formatted(random.nextLong(10_000_000_000L)), "000000", BigDecimal.valueOf(100),
                "643", "T0000001", "POS", "M00000001", "5411", "ACQ001", "ISS001",
                BigDecimal.valueOf(3), TransactionStatus.APPROVED, null, "TEST01", 1, now, now);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DeadLetterConfiguration {

        @Bean
        DirectExchange testDeadLetterExchange() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue testDeadLetterQueue() {
            return QueueBuilder.durable(DLQ_QUEUE).ttl(60_000).build();
        }

        @Bean
        Binding testDeadLetterBinding(DirectExchange testDeadLetterExchange, Queue testDeadLetterQueue) {
            return BindingBuilder.bind(testDeadLetterQueue)
                    .to(testDeadLetterExchange).with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }

        @Bean
        SimpleMessageConverter transactionMessageConverter() {
            SimpleMessageConverter converter = new SimpleMessageConverter();
            converter.setAllowedListPatterns(List.of(
                    TransactionRequest.class.getName(), TransactionStatus.class.getName(),
                    "java.time.*", "java.math.*", UUID.class.getName(), Enum.class.getName()));
            return converter;
        }
    }
}

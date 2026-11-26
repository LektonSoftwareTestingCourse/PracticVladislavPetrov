package com.processing.integration;

import com.processing.common.dto.authorization.AuthorizationResponse;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionFlowIT {

    private static final int APP_PORT = 8080;
    private static final String DB = "integration";
    private static final String USER = "integration";
    private static final String PASSWORD = "integration";
    private static final BigDecimal AMOUNT = BigDecimal.valueOf(300);
    private static final LocalDate DAY = LocalDate.of(2026, 11, 5);
    private static final Instant TRANSMISSION = Instant.parse("2026-11-05T12:00:00Z");
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName(DB).withUsername(USER).withPassword(PASSWORD)
            .withNetwork(NETWORK).withNetworkAliases("db");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management")
            .withUser(USER, PASSWORD).withPermission("/", USER, ".*", ".*", ".*")
            .withNetwork(NETWORK).withNetworkAliases("broker");

    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>(
            DockerImageName.parse("wiremock/wiremock:3.13.1"))
            .withNetwork(NETWORK).withNetworkAliases("wiremock")
            .withExposedPorts(APP_PORT).waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> CMS = service("card-management").dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> AUTH = service("authorization")
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080")
            .dependsOn(CMS, WIREMOCK);

    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .dependsOn(CMS);

    @Container
    static final GenericContainer<?> SWITCH = service("switch")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080")
            .withEnv("SWITCH_HTTP_AUTH_READ_TIMEOUT_MS", "30000")
            .dependsOn(AUTH, LOGGER);

    private JdbcTemplate jdbc;
    private RestClient wiremock;

    @BeforeEach
    void cleanState() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), USER, PASSWORD));
        jdbc.execute("""
                TRUNCATE reservations, cards, limit_usage, transactions
                RESTART IDENTITY CASCADE
                """);
        try (var connection = brokerConnection(); var channel = connection.createChannel()) {
            channel.queuePurge("transaction-log");
            channel.queuePurge("transaction-log-dlq");
        }

        wiremock = client(WIREMOCK);
        wiremock.post().uri("/__admin/reset").retrieve().toBodilessEntity();
        stub("GET", "/api/bin/400000", Map.of(
                "bin", "400000", "issuerId", "ISS001", "issuerName", "Test issuer"));
        stub("POST", "/api/simulator/merchant/fee", Map.of("acquirerFee", 3));
    }

    @Test
    void approvedPurchaseUpdatesLimitReservesFundsAndReachesLogger() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String pan = "400000%010d".formatted(random.nextLong(10_000_000_000L));
        String stan = "%06d".formatted(random.nextInt(1_000_000));
        saveCard(pan);
        Map<String, Object> request = Map.ofEntries(
                Map.entry("mti", "0100"), Map.entry("pan", pan), Map.entry("stan", stan),
                Map.entry("amount", AMOUNT), Map.entry("currencyCode", "643"),
                Map.entry("processingCode", "000000"), Map.entry("terminalId", "TERM0001"),
                Map.entry("terminalType", "POS"), Map.entry("merchantId", "MERCHANT001"),
                Map.entry("mcc", "5411"), Map.entry("acquirerId", "ACQ001"),
                Map.entry("transmissionDateTime", TRANSMISSION.toString()));

        ResponseEntity<AuthorizationResponse> response = client(SWITCH).post().uri("/api/internal/route")
                .contentType(MediaType.APPLICATION_JSON).body(request).retrieve().toEntity(AuthorizationResponse.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        AuthorizationResponse approval = response.getBody();
        assertThat(approval).isNotNull();
        assertThat(approval.status()).isEqualTo("APPROVED");
        assertThat(approval.responseCode()).isEqualTo("00");
        assertThat(approval.stan()).isEqualTo(stan);
        assertThat(approval.rrn()).matches("[0-9]{12}");
        assertThat(approval.authCode()).isNotBlank();

        String rrn = approval.rrn();
        assertThat(jdbc.queryForList("""
                SELECT daily_amount, monthly_amount FROM limit_usage
                WHERE pan = ? AND usage_date = ?
                """, pan, DAY)).singleElement().satisfies(row -> {
            assertThat((BigDecimal) row.get("daily_amount")).isEqualByComparingTo(AMOUNT);
            assertThat((BigDecimal) row.get("monthly_amount")).isEqualByComparingTo(AMOUNT);
        });
        assertThat(jdbc.queryForList("""
                SELECT status, reservation_amount FROM reservations WHERE pan = ? AND rrn = ?
                """, pan, rrn)).singleElement().satisfies(row -> {
            assertThat(row.get("status")).isEqualTo("RESERVED");
            assertThat((BigDecimal) row.get("reservation_amount")).isEqualByComparingTo(AMOUNT);
        });
        assertThat(jdbc.queryForObject("SELECT available_balance FROM cards WHERE pan = ?",
                BigDecimal.class, pan)).isEqualByComparingTo("9700");

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertThat(jdbc.queryForList("""
                        SELECT status, amount, acquiring_fee, auth_code, issuer_id
                        FROM transactions WHERE rrn = ? AND pan = ? AND stan = ?
                        """, rrn, pan, stan)).singleElement().satisfies(row -> {
                    assertThat(row.get("status")).isEqualTo("APPROVED");
                    assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(AMOUNT);
                    assertThat((BigDecimal) row.get("acquiring_fee")).isEqualByComparingTo("3");
                    assertThat(row.get("auth_code")).isEqualTo(approval.authCode());
                    assertThat(row.get("issuer_id")).isEqualTo("ISS001");
                }));
        assertStubCalled("GET", "/api/bin/400000");
        assertStubCalled("POST", "/api/simulator/merchant/fee");
    }

    private void saveCard(String pan) {
        jdbc.update("""
                INSERT INTO cards (id, pan, bin, cardholder_name, expiry_date, status, currency_code,
                                   daily_limit, monthly_limit, available_balance, issuer_id)
                VALUES (?, ?, '400000', 'TEST HOLDER', '1240', 'ACTIVE', '643', 5000, 20000, 10000, 'ISS001')
                """, UUID.randomUUID(), pan);
    }

    private void stub(String method, String url, Map<String, ?> body) {
        wiremock.post().uri("/__admin/mappings").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("request", Map.of("method", method, "urlPath", url),
                        "response", Map.of("status", 200, "jsonBody", body,
                                "headers", Map.of("Content-Type", "application/json"))))
                .retrieve().toBodilessEntity();
    }

    private void assertStubCalled(String method, String url) {
        WireMockCount calls = wiremock.post().uri("/__admin/requests/count")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("method", method, "urlPath", url))
                .retrieve().body(WireMockCount.class);
        assertThat(calls).isNotNull();
        assertThat(calls.count()).as("%s %s", method, url).isEqualTo(1);
    }

    private static Connection brokerConnection() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(USER);
        factory.setPassword(PASSWORD);
        return factory.newConnection();
    }

    private static RestClient client(GenericContainer<?> container) {
        SimpleClientHttpRequestFactory requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(3));
        requests.setReadTimeout(Duration.ofSeconds(45));
        return RestClient.builder().requestFactory(requests)
                .baseUrl("http://" + container.getHost() + ":" + container.getMappedPort(APP_PORT)).build();
    }

    private static GenericContainer<?> service(String name) {
        Path jar = Path.of("..", name, "target", name + "-1.0.0.jar").toAbsolutePath().normalize();
        return new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre-alpine"))
                .withNetwork(NETWORK).withNetworkAliases(name)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withCommand("java", "-jar", "/app.jar")
                .withEnv("JAVA_TOOL_OPTIONS",
                        "-Xmx192m -XX:MaxMetaspaceSize=160m -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1")
                .withEnv("SERVER_PORT", String.valueOf(APP_PORT))
                .withEnv("POSTGRES_HOST", "db").withEnv("POSTGRES_DB", DB)
                .withEnv("POSTGRES_USER", USER).withEnv("POSTGRES_PASSWORD", PASSWORD)
                .withEnv("SPRING_RABBITMQ_HOST", "broker")
                .withEnv("SPRING_RABBITMQ_USERNAME", USER).withEnv("SPRING_RABBITMQ_PASSWORD", PASSWORD)
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("integration." + name)))
                .withExposedPorts(APP_PORT).waitingFor(Wait.forHttp("/actuator/health"))
                .withStartupTimeout(Duration.ofMinutes(2));
    }

    private record WireMockCount(int count) {
    }
}

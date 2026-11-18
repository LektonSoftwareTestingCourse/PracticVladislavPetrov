package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import com.processing.api.support.Stack;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;

// Основание: TransactionRateLimitFilter, CircuitBreakerFilter, RouteService, GlobalExceptionHandler Logger.
class FailureApiTest extends Api {
    @Test
    void rateLimitReturns429WithRetryAfter() {
        // given, отдельный Gateway с capacity=1 и refill=1, остальные сервисы настоящие.
        var body = Data.authorization(Data.pan());
        body.put("amount", 0);
        await().atMost(Duration.ofSeconds(3)).pollInterval(POLL).untilAsserted(() ->
                api("limited").body(body).post("/api/transactions").then().statusCode(400)
                        .body("serviceName", equalTo("gateway")));
        // when
        Response response = api("limited").body(body).post("/api/transactions");
        // then
        response.then().statusCode(429).header("Retry-After", equalTo("1"))
                .body("error", equalTo("RATE_LIMIT_EXCEEDED"))
                .body("message", equalTo("Too many requests. Try again later.")).body("retryAfterMs", equalTo(1000));
    }

    @Test
    void brokerFailureRollsBackAndDoesNotAppearAfterRecovery() {
        // given
        String pan = (String) createCard().get("pan");
        var body = Data.authorization(pan);
        Stack.compose("stop", "-t", "1", "rabbitmq");
        try {
            // when
            Response response = api("gateway").body(body).post("/api/transactions");
            // then
            declined(response, 200, "96", "System error");
            balance(pan, 10000);
        } finally {
            Stack.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "60", "rabbitmq");
        }
        // Положительный контроль подтверждает, что после восстановления Logger снова принимает сообщения.
        String controlPan = (String) createCard().get("pan");
        var control = Data.authorization(controlPan);
        api("gateway").body(control).post("/api/transactions").then().statusCode(200)
                .body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"));
        stored(controlPan, (String) control.get("stan"));
        // Наблюдаем отсутствие уже после восстановления брокера, а не только во время сбоя.
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(5)).pollInterval(POLL).untilAsserted(() -> {
            api("gateway").queryParam("pan", pan).get("/api/transactions/search").then().statusCode(200)
                    .body("total", equalTo(0)).body("transactions", empty());
            balance(pan, 10000);
        });
    }

    @Test
    void switchOutageOpensGatewayCircuitAndRecovers() {
        // given
        var body = Data.authorization(Data.pan());
        Stack.compose("stop", "-t", "1", "switch");
        try {
            // when
            for (int i = 0; i < 3; i++) {
                api("gateway").body(body).post("/api/transactions").then().statusCode(503)
                        .body("target", equalTo("switch")).body("error", equalTo("upstream unavailable"));
            }
            Response response = api("gateway").body(body).post("/api/transactions");
            // then
            response.then().statusCode(503).header("Retry-After", equalTo("10"))
                    .body("error", equalTo("SERVICE_UNAVAILABLE")).body("serviceName", equalTo("switch"))
                    .body("message", containsString("temporarily unavailable"));
        } finally {
            Stack.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "60", "switch");
        }
        await().atMost(Duration.ofSeconds(15)).pollInterval(POLL).untilAsserted(() ->
                declined(api("gateway").body(body).post("/api/transactions"), 200, "14", "CARD_NOT_FOUND"));
    }

    @Test
    void databaseFailureProducesServiceSpecificHttpErrors() {
        // given, данные готовятся по API до остановки отдельной тестовой БД.
        String pan = (String) createCard().get("pan");
        var transaction = Data.transaction();
        Stack.compose("stop", "-t", "1", "postgres");
        try {
            // when
            Response logged = api("logger").body(transaction).post("/api/internal/log");
            // then
            loggerUnavailable(logged);
            for (String path : List.of("/api/transactions/search", "/api/transactions/export",
                    "/api/dashboard/stats", "/api/dashboard/recent", "/api/dashboard/charts")) {
                loggerUnavailable(api("logger").get(path));
            }
            error(api("cms").get("/api/cards/" + pan), 500, "card-management", "");
            error(api("cms").get("/api/cards"), 500, "card-management", "");
            error(api("cms").body(Data.card(10000, 1000, 10000)).post("/api/cards"),
                    500, "card-management", "");
            error(api("cms").body(Map.of("status", "BLOCKED")).patch("/api/cards/" + pan),
                    500, "card-management", "");
            error(api("cms").delete("/api/cards/" + pan), 500, "card-management", "");
            var reservation = Map.of("pan", pan, "amount", 100, "rrn", Data.digits(12));
            for (String operation : List.of("reserve", "rollback")) {
                error(api("cms").body(reservation).post("/api/cards/" + pan + "/" + operation),
                        500, "card-management", "");
            }
            error(api("cms").body(Map.of("pans", List.of(pan), "status", "ACTIVE"))
                    .post("/api/cards/bulk-update"), 500, "card-management", "");
            // D10: транзакция Authorization не начинается при недоступной БД, до DB_UNAVAILABLE дело не доходит.
            api("auth").body(Data.authorization(pan)).post("/api/internal/authorize").then()
                    .statusCode(500).body("error", equalTo("Internal Server Error"))
                    .body("path", equalTo("/api/internal/authorize"));
        } finally {
            Stack.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "60", "postgres");
        }
        // Ждём восстановления потребителей БД, а не только готовности самого PostgreSQL.
        String absentPan = Data.pan();
        await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            balance(pan, 10000);
            api("merchant").get("/health").then().statusCode(200).body("status", equalTo("ok"));
            api("logger").get("/health").then().statusCode(200).body("status", equalTo("ok"));
            declined(api("auth").body(Data.authorization(absentPan)).post("/api/internal/authorize"),
                    404, "14", "CARD_NOT_FOUND");
        });
    }
    private static void loggerUnavailable(Response response) {
        // D11: при исчерпанном пуле возможны и DataAccessException, и CannotCreateTransactionException.
        response.then().statusCode(oneOf(500, 503));
        if (response.statusCode() == 503) {
            error(response, 503, "transaction-logger", "database is unavailable");
            response.then().body("error", equalTo("Database operation failed"))
                    .body("retryAfterMs", equalTo("1000"));
        } else {
            error(response, 500, "transaction-logger", "Unexpected transaction logger error");
            response.then().body("error", equalTo("Internal server error")).body("retryAfterMs", equalTo("0"));
        }
    }

    @Test
    void terminalReports503WhenCardDependencyCannotBeReached() {
        // given, обрыв ответа не меняет адрес зависимости и не затрагивает DNS-кэш JVM.
        createCard();
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards\\?.*",
                        "disconnect", true)).post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        var body = Map.of("count", 1, "scenario", "normal", "tps", 10);
        // when
        Response response = api("gateway").body(body).post("/api/simulator/terminal/run");
        // then
        error(response, 503, "terminal-simulator", "I/O error");
    }

}

package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

// Основание: InternalTransactionController, TransactionRequest, TransactionService.store и TransactionMapper.matches.
class LoggerApiTest extends Api {
    @Test
    void repeatedLogReturnsExistingTransaction() {
        // given
        var body = Data.transaction();
        store(body);
        // when
        Response response = api("logger").body(body).post("/api/internal/log");
        // then
        response.then().statusCode(200).body("id", equalTo(body.get("id")))
                .body("pan", equalTo(body.get("pan"))).body("stan", equalTo(body.get("stan")))
                .body("amount", equalTo(100)).body("status", equalTo("APPROVED"));
        api("gateway").queryParam("pan", body.get("pan")).get("/api/transactions/search").then().statusCode(200)
                .body("total", equalTo(1)).body("transactions.id", contains(body.get("id")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"amount", "stan", "pan", "status", "authCode", "declineReason", "rrn", "issuerId"})
    void sameIdWithChangedPayloadConflicts(String field) {
        // given
        var body = Data.transaction();
        store(body);
        body.put(field, switch (field) {
            case "amount" -> 101;
            case "stan" -> Data.digits(6);
            case "pan" -> Data.pan();
            case "status" -> "DECLINED";
            case "authCode" -> "ZZZ999";
            case "rrn" -> Data.digits(12);
            case "issuerId" -> "ISS999";
            default -> "changed reason";
        });
        // when
        Response response = api("logger").body(body).post("/api/internal/log");
        // then
        error(response, 409, "transaction-logger", "already exists with different data");
        response.then().body("message", containsString((String) body.get("id")));
    }

    @Test
    void createdAtDifferenceIsNotAConflict() {
        // given
        var body = Data.transaction();
        store(body);
        String original = (String) body.get("createdAt");
        body.put("createdAt", Instant.parse(original).plusSeconds(60).toString());
        // when
        Response response = api("logger").body(body).post("/api/internal/log");
        // then
        response.then().statusCode(200).body("id", equalTo(body.get("id")))
                .body("createdAt", equalTo(original));
    }

    @Test
    void knownConcurrentDuplicateMayReturnSeveral201() throws Exception {
        // given
        var body = Data.transaction();
        List<Callable<Response>> tasks = Stream.generate(() -> (Callable<Response>) () ->
                api("logger").body(body).post("/api/internal/log")).limit(4).toList();
        // when
        List<Response> responses = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(4)) {
            for (var result : executor.invokeAll(tasks)) {
                responses.add(result.get());
            }
        }
        // then
        for (Response response : responses) {
            response.then().statusCode(oneOf(200, 201)).body("id", equalTo(body.get("id")));
        }
        // D09: JPA merge допускает несколько 201 при гонке, хотя строка остаётся одна.
        assertThat(responses.stream().filter(r -> r.statusCode() == 201).count(), allOf(greaterThan(0L), lessThanOrEqualTo(4L)));
        api("gateway").queryParam("pan", body.get("pan")).get("/api/transactions/search").then().statusCode(200)
                .body("total", equalTo(1)).body("transactions", hasSize(1));
    }

    static Stream<Arguments> invalidLog() {
        List<Arguments> rows = new ArrayList<>();
        for (String field : List.of("id", "mti", "stan", "pan", "processingCode", "amount", "currencyCode",
                "terminalId", "merchantId", "mcc", "acquirerId", "status", "transmissionDateTime", "createdAt")) {
            rows.add(Arguments.of(field, null, field));
        }
        for (String field : List.of("mti", "stan", "pan", "processingCode", "currencyCode",
                "terminalId", "merchantId", "mcc", "acquirerId")) {
            rows.add(Arguments.of(field, " ", field));
        }
        Map<String, Integer> exact = Map.of("stan", 6, "pan", 16, "processingCode", 6, "currencyCode", 3, "mcc", 4);
        exact.forEach((field, length) -> {
            rows.add(Arguments.of(field, "1".repeat(length - 1), field));
            rows.add(Arguments.of(field, "1".repeat(length + 1), field));
            rows.add(Arguments.of(field, "A".repeat(length), field));
        });
        Map<String, Integer> maximums = Map.of("mti", 4, "rrn", 12, "terminalId", 8, "terminalType", 10,
                "merchantId", 15, "acquirerId", 10, "issuerId", 10, "declineReason", 100, "authCode", 6);
        maximums.forEach((field, length) -> rows.add(Arguments.of(field, "X".repeat(length + 1), field)));
        rows.add(Arguments.of("amount", 0, "amount"));
        rows.add(Arguments.of("amount", -1, "amount"));
        rows.add(Arguments.of("acquiringFee", -1, "acquiringFee"));
        rows.add(Arguments.of("processingTimeMs", -1, "processingTimeMs"));
        rows.add(Arguments.of("status", "UNKNOWN", "unsupported values"));
        rows.add(Arguments.of("id", "not-uuid", "unsupported values"));
        rows.add(Arguments.of("createdAt", "not-date", "unsupported values"));
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidLog")
    void invalidLogIdentifiesField(String field, Object value, String message) {
        // given
        var body = Data.transaction();
        body.put(field, value);
        // when
        Response response = api("logger").body(body).post("/api/internal/log");
        // then
        error(response, 400, "transaction-logger", message);
        response.then().body("retryAfterMs", equalTo("0"));
    }

    @Test
    void optionalFieldsMayBeNull() {
        // given
        var body = Data.transaction();
        for (String field : List.of("rrn", "authCode", "terminalType", "issuerId", "acquiringFee",
                "declineReason", "processingTimeMs")) {
            body.put(field, null);
        }
        store(body);
        // when
        Response response = api("logger").body(body).post("/api/internal/log");
        // then
        response.then().statusCode(200).body("id", equalTo(body.get("id")))
                .body("rrn", nullValue()).body("authCode", nullValue()).body("issuerId", nullValue());
    }

    @Test
    void wrongMethodHasStructuredError() {
        // given
        var request = api("logger");
        // when
        Response response = request.get("/api/internal/log");
        // then
        error(response, 405, "transaction-logger", "GET");
        response.then().body("error", equalTo("Method not allowed"));
    }
}

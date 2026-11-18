package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

// Основание: TerminalSimulatorController, TerminalRunRequest, SimulationController и SimulatorRequest.
class SimulatorApiTest extends Api {
    private void prepareCards() {
        createCard(100000000, 100000000, 1000000000, "ACTIVE");
        createCard(10000, 10000, 100000, "BLOCKED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"normal", "mixed", "high_value", "night_time", "declines_test"})
    void terminalRunsEveryScenario(String scenario) {
        // given
        prepareCards();
        var body = Map.of("count", 1, "scenario", scenario, "tps", 10);
        // when
        Response response = api("gateway").body(body).post("/api/simulator/terminal/run");
        // then
        simulationResult(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"grocery", "electronics", "restaurant", "travel"})
    void merchantRunsEveryScenario(String scenario) {
        // given
        prepareCards();
        var body = Map.of("count", 1, "scenario", scenario, "tps", 10);
        // when
        Response response = api("gateway").body(body).post("/api/simulator/merchant/run");
        // then
        simulationResult(response);
    }

    private static void simulationResult(Response response) {
        response.then().log().ifValidationFails().statusCode(200)
                .body("totalSubmitted", equalTo(1)).body("transactions", hasSize(1))
                .body("elapsedMs", greaterThanOrEqualTo(0)).body("approved", oneOf(0, 1)).body("declined", oneOf(0, 1))
                .body("transactions[0].status", oneOf("APPROVED", "DECLINED"));
        assertThat(response.<Integer>path("approved") + response.<Integer>path("declined"), equalTo(1));
    }

    static Stream<Arguments> invalidSimulator() {
        List<Arguments> rows = new ArrayList<>();
        for (String simulator : List.of("terminal", "merchant")) {
            rows.add(Arguments.of(simulator, "count", 0, "count"));
            rows.add(Arguments.of(simulator, "count", -1, "count"));
            rows.add(Arguments.of(simulator, "tps", 0, "tps"));
            rows.add(Arguments.of(simulator, "tps", -1, "tps"));
            rows.add(Arguments.of(simulator, "scenario", null, simulator.equals("terminal") ? "scenario" : "Scenario"));
            rows.add(Arguments.of(simulator, "scenario", "unknown", "unknown"));
        }
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} {1} = {2}")
    @MethodSource("invalidSimulator")
    void simulatorRejectsOneInvalidField(String simulator, String field, Object value, String message) {
        // given
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("count", 1);
        body.put("scenario", simulator.equals("terminal") ? "normal" : "grocery");
        body.put("tps", 10);
        body.put(field, value);
        // when
        Response response = api("gateway").body(body).post("/api/simulator/" + simulator + "/run");
        // then
        error(response, 400, simulator.equals("terminal") ? "terminal-simulator" : "Merchant acquirer simulator", message);
    }

    @Test
    void continuousRunCanBeStartedAndStopped() {
        // given
        prepareCards();
        var body = Map.of("tps", 1, "transactionType", "NORMAL");
        try {
            // when
            Response started = api("gateway").body(body).post("/api/simulator/terminal/start-continuous");
            Response repeated = api("gateway").body(body).post("/api/simulator/terminal/start-continuous");
            // then
            started.then().statusCode(200).body(isEmptyString());
            error(repeated, 422, "terminal-simulator", "already running");
        } finally {
            api("gateway").post("/api/simulator/terminal/stop").then().statusCode(200).body(isEmptyString());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void continuousRunRejectsInvalidTps(int tps) {
        // given
        var body = Map.of("tps", tps, "transactionType", "NORMAL");
        // when
        Response response = api("gateway").body(body).post("/api/simulator/terminal/start-continuous");
        // then
        error(response, 400, "terminal-simulator", "tps");
    }

    @Test
    void merchantReportsUnknownMcc() {
        // given
        prepareCards();
        var body = Map.of("count", 1, "scenario", "grocery", "mccCodes", List.of("9999"));
        // when
        Response response = api("gateway").body(body).post("/api/simulator/merchant/run");
        // then
        error(response, 404, "Merchant acquirer simulator", "9999");
    }

    @Test
    void unknownFeeReturns404() {
        // given
        var transaction = Data.authorization(Data.pan());
        // when
        Response response = api("gateway").body(transaction).post("/api/simulator/merchant/fee");
        // then
        error(response, 404, "Merchant acquirer simulator", (String) transaction.get("stan"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pan", "stan", "terminalId", "transmissionDateTime"})
    void feeValidatesRequiredFields(String field) {
        // given
        var transaction = Data.authorization(Data.pan());
        transaction.put(field, null);
        // when
        Response response = api("gateway").body(transaction).post("/api/simulator/merchant/fee");
        // then
        error(response, 400, "Merchant acquirer simulator", field);
    }
    @Test
    void feeForSimulatedTransactionCanBeRetrieved() {
        // given, из настоящего CMS берём только карту этого теста, чтобы не зависеть от случайного выбора.
        var card = createCard(100000000, 100000000, 1000000000, "ACTIVE");
        String pan = (String) card.get("pan");
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards\\?.*",
                        "overrides", Map.of("total", 1, "cards", List.of(card))))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        var body = Map.of("count", 1, "scenario", "grocery", "mccCodes", List.of("5411"), "tps", 10);
        // when
        Response response = api("gateway").body(body).post("/api/simulator/merchant/run");
        // then
        simulationResult(response);
        String stan = response.path("transactions[0].stan");
        var found = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        org.awaitility.Awaitility.await().atMost(ASYNC_TIMEOUT).pollInterval(POLL).untilAsserted(() -> {
            Response recent = api("gateway").queryParam("pan", pan).get("/api/transactions/search");
            recent.then().statusCode(200).body("transactions.findAll { it.stan == '" + stan + "' }", hasSize(1));
            found.set(recent.jsonPath().getMap("transactions.find { it.stan == '" + stan + "' }"));
        });
        Response fee = api("gateway").body(found.get()).post("/api/simulator/merchant/fee");
        fee.then().statusCode(200).body("acquirerFee", notNullValue());
        assertThat(new java.math.BigDecimal(fee.path("acquirerFee").toString()),
                greaterThanOrEqualTo(java.math.BigDecimal.ZERO));
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminal", "merchant"})
    void unavailableCardListProduces502(String simulator) {
        // given
        createCard();
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards\\?.*",
                        "status", 503, "body", Map.of("error", "Database operation failed",
                                "message", "Card Management service unavailable", "serviceName", "card-management",
                                "timestamp", java.time.Instant.now().toString(), "retryAfterMs", "1000")))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        var body = Map.of("count", 1, "scenario", simulator.equals("terminal") ? "normal" : "grocery", "tps", 10);
        // when
        Response response = api(simulator).body(body).post("/api/simulator/" + simulator + "/run");
        // then
        error(response, 502, simulator.equals("terminal") ? "terminal-simulator" : "card-management",
                simulator.equals("terminal") ? "503" : "service unavailable");
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminal", "merchant"})
    void emptyCardListHasDomainError(String simulator) {
        // given
        createCard();
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards\\?.*",
                        "status", 200, "body", Map.of("total", 0, "cards", List.of())))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        var body = Map.of("count", 1, "scenario", simulator.equals("terminal") ? "normal" : "grocery", "tps", 10);
        // when
        Response response = api(simulator).body(body).post("/api/simulator/" + simulator + "/run");
        // then
        error(response, simulator.equals("terminal") ? 422 : 404,
                simulator.equals("terminal") ? "terminal-simulator" : "Merchant acquirer simulator",
                simulator.equals("terminal") ? "No ACTIVE cards" : "Cards not found");
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminal", "merchant"})
    void malformedCardListHas500WithServiceIdentity(String simulator) {
        // given
        createCard();
        var malformed = new java.util.HashMap<String, Object>();
        malformed.put("total", 1);
        malformed.put("cards", null);
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards\\?.*",
                        "status", 200, "body", malformed))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        var body = Map.of("count", 1, "scenario", simulator.equals("terminal") ? "normal" : "grocery", "tps", 10);
        // when
        Response response = api(simulator).body(body).post("/api/simulator/" + simulator + "/run");
        // then
        error(response, 500, simulator.equals("terminal") ? "terminal-simulator" : "Merchant acquirer simulator",
                simulator.equals("terminal") ? "cards()" : "Unexpected error");
    }

}

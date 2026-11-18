package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.Arguments;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.module.jsv.JsonSchemaValidator.matchesJsonSchemaInClasspath;
import static org.hamcrest.Matchers.*;

// Основание: docs/api-spec.md, TransactionRequestValidator, gateway/application.yml.
class GatewayApiTest extends Api {
    @Test
    void healthShowsAllDependencies() {
        // given
        var request = api("gateway");
        // when
        Response response = request.get("/health");
        // then
        response.then().statusCode(200).body("status", equalTo("ok"))
                .body("service", equalTo("gateway")).body("version", not(isEmptyOrNullString()))
                .body("services.values()", everyItem(equalTo("ok")));
    }

    @Test
    void approvedTransactionReachesSearch() {
        // given
        String pan = (String) createCard().get("pan");
        var body = Data.authorization(pan);
        body.remove("issuerId");
        // when
        Response response = api("gateway").body(body).post("/api/transactions");
        // then
        response.then().statusCode(200).contentType("application/json")
                .body(matchesJsonSchemaInClasspath("schemas/authorization.json"))
                .body("stan", equalTo(body.get("stan"))).body("rrn", matchesPattern("\\d{12}"))
                .body("authCode", matchesPattern("[A-Z0-9]{6}"))
                .body("declineReason", nullValue()).body("processingTimeMs", greaterThanOrEqualTo(0));
        balance(pan, 9900);
        stored(pan, (String) body.get("stan"));
        api("gateway").queryParam("pan", pan).get("/api/transactions/search").then().statusCode(200)
                .body("transactions", hasSize(1)).body("transactions[0].amount", equalTo(100))
                .body("transactions[0].issuerId", equalTo("ISS001"))
                .body("transactions[0].authCode", equalTo(response.path("authCode")));
    }

    static Stream<Arguments> invalidFields() {
        List<Arguments> rows = new ArrayList<>();
        for (String field : List.of("mti", "stan", "pan", "processingCode", "currencyCode", "terminalId",
                "merchantId", "mcc", "acquirerId")) {
            rows.add(Arguments.of(field, null, "Field '" + field + "' is required"));
            rows.add(Arguments.of(field, " ", "Field '" + field + "' is required"));
        }
        rows.add(Arguments.of("transmissionDateTime", null, "Field 'transmissionDateTime' is required"));
        rows.add(Arguments.of("amount", null, "Field 'amount' is required"));
        for (Object amount : List.of(-1, 0)) {
            rows.add(Arguments.of("amount", amount, "Field 'amount' must be > 0"));
        }
        for (String pan : List.of("4".repeat(15), "4".repeat(17), "A".repeat(16))) {
            rows.add(Arguments.of("pan", pan, "Field 'pan' must be exactly 16 digits"));
        }
        for (String mti : List.of("010", "01000", "0400")) {
            rows.add(Arguments.of("mti", mti, "Field 'mti' must be '0100'"));
        }
        for (String currency : List.of("64", "6430")) {
            rows.add(Arguments.of("currencyCode", currency, "Field 'currencyCode' must be exactly 3 characters"));
        }
        for (String mcc : List.of("541", "54110", "ABCD")) {
            rows.add(Arguments.of("mcc", mcc, "Field 'mcc' must be exactly 4 digits"));
        }
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidFields")
    void rejectsOneInvalidField(String field, Object value, String message) {
        // given
        var body = Data.authorization(Data.pan());
        body.put(field, value);
        // when
        Response response = api("gateway").body(body).post("/api/transactions");
        // then
        error(response, 400, "gateway", message);
        response.then().body("error", equalTo("VALIDATION_ERROR"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[]", "null"})
    void rejectsInvalidJson(String body) {
        // given
        var request = api("gateway").body(body);
        // when
        Response response = request.post("/api/transactions");
        // then
        error(response, 400, "gateway", body.equals("null") ? "Request body is required" : "valid JSON");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/switch-docs", "/logger-docs", "/cards-docs", "/merchant-docs", "/terminal-docs"})
    void routedOpenApiDocumentsAreAvailable(String path) {
        // given
        var request = api("gateway");
        // when
        Response response = request.get(path);
        // then
        response.then().statusCode(200).body("openapi", startsWith("3."))
                .body("paths.size()", greaterThan(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/bins", "/api/simulator/merchants", "/api/internal/authorize"})
    void unroutedControllerPathsReturnGateway404(String path) {
        // given
        var request = api("gateway");
        // when
        Response response = request.get(path);
        // then
        response.then().statusCode(404).body("status", equalTo(404)).body("path", equalTo(path));
    }

    @Test
    void healthDegradesWhenDependencyIsUnavailable() {
        // given
        fault("auth", "GET", "/health", 503);
        // when
        Response response = api("gateway").get("/health");
        // then
        response.then().statusCode(503).body("status", equalTo("degraded"))
                .body("services.authorization", equalTo("unavailable"));
    }

    @Test
    void knownResponseMtiEchoes0100() {
        // given, расхождение D01: AuthorizationResponse.approved возвращает MTI запроса.
        var body = Data.authorization((String) createCard().get("pan"));
        // when
        Response response = api("gateway").body(body).post("/api/transactions");
        // then
        response.then().statusCode(200).body("mti", equalTo("0100"))
                .body("responseCode", equalTo("00")).body("status", equalTo("APPROVED"));
    }
    @Test
    void invalidUpstreamOpenApiReturns502() {
        // given
        api("proxy").body(Map.of("target", "switch", "method", "GET", "path", "/v3/api-docs",
                        "status", 200, "body", "broken"))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
        // when
        Response response = api("gateway").get("/switch-docs");
        // then
        error(response, 502, "gateway", "Error reading OpenApi json response");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]"})
    void switchRejectsMalformedJson(String body) {
        // given
        var request = api("switch").body(body);
        // when
        Response response = request.post("/api/internal/route");
        // then
        response.then().statusCode(400).body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/internal/route"));
    }

    @Test
    void invalidAuthorizationResponseIsReportedAsUnavailableBySwitch() {
        // given
        String pan = (String) createCard().get("pan");
        fault("auth", "POST", "/api/internal/authorize", 500);
        // when
        Response response = api("switch").body(Data.authorization(pan)).post("/api/internal/route");
        // then
        declined(response, 200, "05", "Authorization service unavailable");
        balance(pan, 10000);
    }

}

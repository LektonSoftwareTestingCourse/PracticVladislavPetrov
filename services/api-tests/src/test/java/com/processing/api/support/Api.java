package com.processing.api.support;

import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.time.Duration;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.*;

public abstract class Api {
    protected static final Duration ASYNC_TIMEOUT = Duration.ofSeconds(10);
    protected static final Duration POLL = Duration.ofMillis(200);
    private static final Map<String, RequestSpecification> SPECS = Map.ofEntries(
            Map.entry("gateway", spec(18080)), Map.entry("cms", spec(18081)),
            Map.entry("switch", spec(18082)), Map.entry("auth", spec(18083)),
            Map.entry("merchant", spec(18084)), Map.entry("terminal", spec(18085)),
            Map.entry("logger", spec(18088)), Map.entry("proxy", spec(18089)),
            Map.entry("notification", spec(18097)), Map.entry("limited", spec(18090)),
            Map.entry("bin", spec(18096)));

    private static RequestSpecification spec(int port) {
        return new RequestSpecBuilder().setBaseUri(System.getProperty("api.host", "http://localhost"))
                .setPort(port).setContentType(ContentType.JSON).setAccept(ContentType.JSON)
                .setConfig(io.restassured.config.RestAssuredConfig.config().httpClient(
                        io.restassured.config.HttpClientConfig.httpClientConfig()
                                .setParam("http.connection.timeout", 5000)
                                .setParam("http.socket.timeout", 20000))).build();
    }

    protected static RequestSpecification api(String service) {
        return given().spec(SPECS.get(service)).log().ifValidationFails();
    }

    @BeforeEach
    @AfterEach
    void clearFaults() {
        api("proxy").delete("/__rules").then().statusCode(200).body("status", equalTo("ok"));
    }

    protected static void fault(String target, String method, String path, int status) {
        api("proxy").body(Map.of("target", target, "method", method, "path", path, "status", status))
                .post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
    }

    protected static void overrideCard(String pan, Map<String, Object> values) {
        api("proxy").body(Map.of("target", "cms", "method", "GET", "path", "/api/cards/" + pan,
                        "overrides", values)).post("/__rules").then().statusCode(200).body("status", equalTo("ok"));
    }

    protected static Map<String, Object> createCard() {
        return createCard(10000, 10000, 100000, "ACTIVE");
    }

    protected static Map<String, Object> createCard(int balance, int daily, int monthly, String status) {
        Map<String, Object> card = api("gateway").body(Data.card(balance, daily, monthly))
                .post("/api/cards").then().statusCode(201).body("pan", matchesPattern("400000\\d{10}"))
                .body("status", equalTo("ACTIVE")).extract().jsonPath().getMap("$");
        if (!status.equals("ACTIVE")) {
            api("gateway").body(Map.of("status", status)).patch("/api/cards/" + card.get("pan"))
                    .then().statusCode(200).body("status", equalTo(status));
        }
        return card;
    }

    protected static void error(Response response, int status, String service, String message) {
        String expected = message.matches("\\d{16}")
                ? message.substring(0, 4) + "********" + message.substring(12) : message;
        response.then().log().ifValidationFails().statusCode(status).contentType(ContentType.JSON)
                .body("serviceName", equalTo(service)).body("error", not(isEmptyOrNullString()))
                .body("message", containsString(expected)).body("timestamp", notNullValue());
    }

    protected static void declined(Response response, int status, String code, String reason) {
        response.then().log().ifValidationFails().statusCode(status)
                .body("status", equalTo("DECLINED")).body("responseCode", equalTo(code))
                .body("declineReason", equalTo(reason)).body("authCode", nullValue());
    }

    protected static void balance(String pan, int expected) {
        api("cms").get("/api/cards/" + pan).then().statusCode(200)
                .body("pan", equalTo(pan)).body("availableBalance", equalTo(expected));
    }

    protected static void stored(String pan, String stan) {
        await().atMost(ASYNC_TIMEOUT).pollInterval(POLL).untilAsserted(() ->
                api("gateway").queryParam("pan", pan).get("/api/transactions/search").then().statusCode(200)
                        .body("transactions.findAll { it.stan == '" + stan + "' }", hasSize(1)));
    }

    protected static void store(Map<String, Object> transaction) {
        api("logger").body(transaction).post("/api/internal/log").then().statusCode(201)
                .body("id", equalTo(transaction.get("id"))).body("status", equalTo("stored"));
    }
}

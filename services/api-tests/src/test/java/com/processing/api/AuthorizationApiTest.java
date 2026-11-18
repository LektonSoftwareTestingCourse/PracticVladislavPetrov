package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.*;

// Основание: AuthControllerImpl, AuthServiceImpl, DeclineOutcome, AuthorizationRequest.
class AuthorizationApiTest extends Api {
    @ParameterizedTest
    @CsvSource({"auth,BLOCKED,10000,10000,100000,100,403,05,CARD_BLOCKED",
            "auth,INACTIVE,10000,10000,100000,100,403,05,CARD_INACTIVE",
            "auth,EXPIRED,10000,10000,100000,100,403,54,CARD_EXPIRED",
            "auth,ACTIVE,0,10000,100000,100,422,51,INSUFFICIENT_FUNDS",
            "auth,ACTIVE,10000,10000,100000,10001,422,51,INSUFFICIENT_FUNDS",
            "auth,ACTIVE,10000,99,100000,100,400,61,EXCEEDS_AMOUNT_LIMIT",
            "auth,ACTIVE,10000,10000,99,100,400,61,EXCEEDS_AMOUNT_LIMIT",
            "gateway,BLOCKED,10000,10000,100000,100,200,05,CARD_BLOCKED",
            "gateway,INACTIVE,10000,10000,100000,100,200,05,CARD_INACTIVE",
            "gateway,EXPIRED,10000,10000,100000,100,200,54,CARD_EXPIRED",
            "gateway,ACTIVE,0,10000,100000,100,200,51,INSUFFICIENT_FUNDS",
            "gateway,ACTIVE,10000,10000,100000,10001,200,51,INSUFFICIENT_FUNDS",
            "gateway,ACTIVE,10000,99,100000,100,200,61,EXCEEDS_AMOUNT_LIMIT",
            "gateway,ACTIVE,10000,10000,99,100,200,61,EXCEEDS_AMOUNT_LIMIT"})
    void declinesHaveSpecificCodeAndReason(String service, String state, int balance, int daily, int monthly,
                                          int amount, int http, String code, String reason) {
        // given
        String pan = (String) createCard(balance, daily, monthly, state).get("pan");
        var body = Data.authorization(pan);
        body.put("amount", amount);
        // when
        Response response = api(service).body(body)
                .post(service.equals("gateway") ? "/api/transactions" : "/api/internal/authorize");
        // then
        declined(response, http, code, reason);
        response.then().body("stan", equalTo(body.get("stan"))).body("rrn", nullValue());
        balance(pan, balance);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gateway", "switch", "auth"})
    void missingCardWithKnownBin(String service) {
        // given
        var body = Data.authorization(Data.pan());
        String path = service.equals("gateway") ? "/api/transactions"
                : service.equals("switch") ? "/api/internal/route" : "/api/internal/authorize";
        // when
        Response response = api(service).body(body).post(path);
        // then
        declined(response, service.equals("auth") ? 404 : 200, "14", "CARD_NOT_FOUND");
    }

    @Test
    void unknownBinIsDeclinedBySwitch() {
        // given
        var body = Data.authorization("999999" + Data.digits(10));
        // when
        Response response = api("gateway").body(body).post("/api/transactions");
        // then
        declined(response, 200, "14", "CARD_NOT_FOUND");
        response.then().body("mti", equalTo("0110"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void expiryEndOfMonthBoundary(int daysAfter) {
        // given
        var card = createCard();
        var expiry = YearMonth.parse((String) card.get("expiryDate")).atEndOfMonth();
        var body = Data.authorization((String) card.get("pan"));
        body.put("transmissionDateTime", expiry.plusDays(daysAfter).atStartOfDay().toInstant(ZoneOffset.UTC).toString());
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        if (daysAfter == 0) {
            response.then().statusCode(200).body("status", equalTo("APPROVED"))
                    .body("responseCode", equalTo("00")).body("declineReason", nullValue());
            balance((String) card.get("pan"), 9900);
        } else {
            declined(response, 403, "54", "CARD_EXPIRED");
            balance((String) card.get("pan"), 10000);
        }
    }

    @ParameterizedTest
    @CsvSource({"100,100,100", "100,1000,100", "100,100,1000", "1,1,1"})
    void exactBalanceAndLimitBoundariesAreApproved(int balance, int daily, int monthly) {
        // given
        String pan = (String) createCard(balance, daily, monthly, "ACTIVE").get("pan");
        var body = Data.authorization(pan);
        body.put("amount", balance);
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        response.then().statusCode(200).body("responseCode", equalTo("00"))
                .body("rrn", matchesPattern("\\d{12}")).body("authCode", matchesPattern("[A-Z0-9]{6}"));
        balance(pan, 0);
    }

    static Stream<Arguments> invalidAuthorization() {
        List<Arguments> rows = new ArrayList<>();
        Map<String, Integer> sizes = Map.of("mti", 4, "stan", 6, "pan", 16, "processingCode", 6,
                "currencyCode", 3, "terminalId", 8, "merchantId", 15, "mcc", 4);
        sizes.forEach((field, size) -> {
            rows.add(Arguments.of(field, null));
            rows.add(Arguments.of(field, ""));
            rows.add(Arguments.of(field, "X".repeat(size - 1)));
            rows.add(Arguments.of(field, "X".repeat(size + 1)));
        });
        for (String field : List.of("acquirerId", "issuerId")) {
            rows.add(Arguments.of(field, null));
            rows.add(Arguments.of(field, " "));
        }
        rows.add(Arguments.of("amount", null));
        rows.add(Arguments.of("amount", -1));
        rows.add(Arguments.of("transmissionDateTime", null));
        rows.add(Arguments.of("transmissionDateTime", "not-a-date"));
        return rows.stream();
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidAuthorization")
    void invalidAuthorizationReturns400WithoutFieldDetails(String field, Object value) {
        // given, D04: стандартный обработчик Authorization скрывает поле и правило.
        var body = Data.authorization(Data.pan());
        body.put(field, value);
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        response.then().statusCode(400).body("status", equalTo(400)).body("error", equalTo("Bad Request"))
                .body("path", equalTo("/api/internal/authorize"));
    }

    @ParameterizedTest
    @CsvSource({"GET,402,403,05,CARD_BLOCKED", "GET,403,503,96,SERVICE_UNAVAILABLE",
            "GET,500,503,96,SERVICE_UNAVAILABLE", "POST,400,404,14,CARD_NOT_FOUND",
            "POST,404,404,14,CARD_NOT_FOUND", "POST,402,422,51,INSUFFICIENT_FUNDS",
            "POST,409,503,96,RESERVATION_FAILED", "POST,503,503,96,SERVICE_UNAVAILABLE"})
    void dependencyErrorsMapToDomainOutcome(String method, int upstream, int http, String code, String reason) {
        // given, сбой только для PAN этого теста, остальное обрабатывает настоящий CMS.
        String pan = (String) createCard().get("pan");
        fault("cms", method, "/api/cards/" + pan + (method.equals("POST") ? "/reserve" : ""), upstream);
        var body = Data.authorization(pan);
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        declined(response, http, code, reason);
        balance(pan, 10000);
    }

    @Test
    void nullCardStatusMapsToUnknownReason() {
        // given
        String pan = (String) createCard().get("pan");
        var overrides = new HashMap<String, Object>();
        overrides.put("status", null);
        overrideCard(pan, overrides);
        // when
        Response response = api("auth").body(Data.authorization(pan)).post("/api/internal/authorize");
        // then
        declined(response, 400, "05", "UNKNOWN_REASON");
        balance(pan, 10000);
    }

    @Test
    void repeatedAuthorizationCreatesAnotherReservation() {
        // given, D05: STAN не является ключом идемпотентности авторизации.
        String pan = (String) createCard().get("pan");
        var body = Data.authorization(pan);
        Response first = api("auth").body(body).post("/api/internal/authorize");
        first.then().statusCode(200).body("status", equalTo("APPROVED"));
        // when
        Response second = api("auth").body(body).post("/api/internal/authorize");
        // then
        second.then().statusCode(200).body("responseCode", equalTo("00"))
                .body("rrn", allOf(matchesPattern("\\d{12}"), not(equalTo(first.path("rrn")))));
        balance(pan, 9800);
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void spentLimitsIncludePreviousOperations(boolean acrossDays) {
        // given, проверяем накопление за день и отдельно сумму нескольких дней одного месяца.
        String pan = (String) createCard(10000, acrossDays ? 100 : 200,
                acrossDays ? 200 : 1000, "ACTIVE").get("pan");
        var day = java.time.LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        for (int step = 0; step < 2; step++) {
            var initial = Data.authorization(pan);
            initial.put("transmissionDateTime", day.plusDays(acrossDays ? step : 0)
                    .atStartOfDay().toInstant(ZoneOffset.UTC).toString());
            api("auth").body(initial).post("/api/internal/authorize").then().statusCode(200)
                    .body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"));
        }
        var body = Data.authorization(pan);
        body.put("amount", 1);
        body.put("transmissionDateTime", day.plusDays(acrossDays ? 2 : 0)
                .atStartOfDay().toInstant(ZoneOffset.UTC).toString());
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        declined(response, 400, "61", "EXCEEDS_AMOUNT_LIMIT");
        balance(pan, 9800);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void limitsResetForNextPeriod(boolean nextMonth) {
        // given
        String pan = (String) createCard(10000, 100, nextMonth ? 100 : 1000, "ACTIVE").get("pan");
        var day = java.time.LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        var first = Data.authorization(pan);
        first.put("transmissionDateTime", day.atStartOfDay().toInstant(ZoneOffset.UTC).toString());
        api("auth").body(first).post("/api/internal/authorize").then().statusCode(200)
                .body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"));
        var body = Data.authorization(pan);
        body.put("transmissionDateTime", (nextMonth ? day.plusMonths(1) : day.plusDays(1))
                .atStartOfDay().toInstant(ZoneOffset.UTC).toString());
        // when
        Response response = api("auth").body(body).post("/api/internal/authorize");
        // then
        response.then().statusCode(200).body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"));
        balance(pan, 9800);
    }

}
